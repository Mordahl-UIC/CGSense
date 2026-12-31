# dynamic-callgraph (dyncg)

`dyncg` generates a dynamic call graph for an already checked-out Java project by running its tests under an ASM-based Java agent. A separate tool, `dyncg-diff`, compares two generated graphs and reports added and removed runtime call edges.

Repository discovery, cloning, commit selection, and checkout creation are intentionally outside this module. The input to `dyncg version` may be a normal Git checkout, a Git worktree, a copied directory, or an extracted archive.

```text
checked-out project
  → Maven or Gradle tests with -javaagent
  → agent dumps + test reports
  → callgraph.json

before/callgraph.json + after/callgraph.json
  → dyncg-diff
  → diff.json
```

## Layout

Part of the CGSense build (root `pom.xml`); there is no separate build.

| Path | Content |
| --- | --- |
| `agent/` | Java agent, built as `agent/target/dyncg-agent.jar` |
| `driver/` | Version runner, graph builder, and diff implementation, built as `driver/target/dyncg.jar` |
| `bin/dyncg` | Runs the version-analysis CLI |
| `bin/dyncg-diff` | Compares two `callgraph.json` files |
| `examples/version-pair/` | Git-free before/after Maven projects used by the end-to-end test |

## Requirements

- Java 21 or newer to build and run the dyncg driver.
- Maven for Maven projects.
- Gradle, or a project-provided `gradlew`, for Gradle projects.
- A JDK compatible with the project being analyzed, selected with `--java-home`.

The driver and the analyzed project may use different JDKs. For example, dyncg can run on Java 21 while testing a project on Java 17.

If the default `java` is older than 21, set `JAVA_HOME` or `DYNCG_JAVA`:

```bash
JAVA_HOME=/path/to/jdk-21 mvn -B package
DYNCG_JAVA=/path/to/jdk-21/bin/java bin/dyncg --help
```

## Build and test

```bash
mvn -B package
```

This builds the agent and driver, runs the unit tests, and runs `VersionEndToEndTest`. The end-to-end test analyzes both projects in `examples/version-pair/` and verifies their resulting edge diff.

Build without running tests:

```bash
mvn -B package -DskipTests
```

Run only the end-to-end test:

```bash
mvn -B -pl driver -am \
  -Dtest=VersionEndToEndTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  test
```

`dyncg version` runs the analyzed project offline, using dependencies already present in the local Maven or Gradle cache. A clean environment needs a network-enabled build outside dyncg to populate that cache first.

`callgraph-pair` runs tests online inside the repo's container. Its build step only compiles (`test-compile`/`testClasses`), so surefire and test-runtime dependencies are downloaded on the first test run into the shared cache volumes.

## Generate one call graph

```bash
bin/dyncg version \
  --project-dir /path/to/checkout \
  --out outputs/example/before \
  --label before \
  --commit <commit-sha> \
  --include com/example/ \
  --repeats 2 \
  --java-home /path/to/project-jdk
```

`--project-dir` is the source input. The command does not invoke Git, create worktrees, or verify that `--commit` matches the directory. The commit value is output metadata and may be omitted.

Run `bin/dyncg version --help` for the complete option list.

### Main options

| Option | Meaning |
| --- | --- |
| `--project-dir DIR` | Existing Maven or Gradle project directory; required |
| `--out DIR` | Output directory; required |
| `--label NAME` | Graph label, such as `before` or `after`; default `version` |
| `--commit SHA` | Commit identifier recorded as metadata |
| `--build-tool auto\|maven\|gradle` | Build tool; default is automatic detection |
| `--repeats N` | Number of test runs; default `2` |
| `--java-home DIR` | JDK used by the analyzed project's build and tests |

When comparing two versions, use the same `--include`, `--exclude`, `--tests`, `--repeats`, and project JDK settings. Explicit `--include` values are recommended because automatic package detection runs independently for each directory.

## Generate and compare a before/after pair

Run `version` separately on the two directories supplied by the checkout or mining stage:

```bash
bin/dyncg version \
  --project-dir /path/to/parent-checkout \
  --out outputs/example/before \
  --label before \
  --commit <parent-sha> \
  --include com/example/ \
  --repeats 2 \
  --java-home /path/to/project-jdk

bin/dyncg version \
  --project-dir /path/to/child-checkout \
  --out outputs/example/after \
  --label after \
  --commit <child-sha> \
  --include com/example/ \
  --repeats 2 \
  --java-home /path/to/project-jdk
```

Compare the resulting graphs:

```bash
bin/dyncg-diff \
  outputs/example/before/callgraph.json \
  outputs/example/after/callgraph.json \
  --out outputs/example/diff.json
```

The diff compares aggregate caller-to-callee edges by method signature, not by numeric node ID. Node IDs are local to each graph and are not stable across versions.

An edge is:

- **added** when it exists in the after graph but not the before graph;
- **removed** when it exists in the before graph but not the after graph;
- **unchanged** when it exists in both graphs.

The aggregate diff is structural. It compares the union of all runtime edges across contexts.
The additional `test_context_diff` section compares edges separately for each test context by
context name, caller signature, and callee signature, so an edge can disappear from one test while
remaining present in the aggregate graph. Both comparisons use edge presence across the recorded
runs. Invocation-count changes alone do not produce added or removed edges.

## Build-tool behavior

The driver detects `pom.xml` or Gradle build/settings files in the checkout.

- Maven runs the selected tests under the call-graph agent.
- Gradle prefers the checkout's `gradlew`; otherwise it uses `gradle` or the executable supplied by `--gradle`.
- Gradle runs without the daemon, build cache, or configuration cache so repeated executions actually run the tests.

Buildability filtering is expected to happen upstream. dyncg still invokes the build tool because dynamic calls can only be collected while instrumented tests execute. Build failures and timeouts are recorded in the run output.

## How the agent works

The driver passes the agent through `JAVA_TOOL_OPTIONS`, allowing it to reach Maven Surefire/Failsafe JVMs and Gradle test workers without overwriting a project's own JVM arguments.

The agent:

- registers a `ClassFileTransformer` from `premain`;
- instruments only classes matching the configured include prefixes;
- inserts recorder calls at method entry and exit;
- maintains a shadow call stack per thread;
- records `(test context, caller, callee)` counts;
- attributes annotated JUnit, TestNG, and JUnit 3 test methods to test contexts;
- records fixture contexts separately;
- inherits the current context into newly created threads;
- writes periodic and final `dyncg-*.json` snapshots for each instrumented JVM.

Calls originating outside instrumented code use `<root>` as their caller. Because an edge is recorded inside the called method, virtual and interface calls resolve to the implementation that actually ran.

JDK and runtime-generated classes are excluded. A class that cannot be transformed is loaded unchanged and counted in `stats.transform_failures`.

## Version output

One `version` invocation writes:

```text
<out>/
  callgraph.json
  summary.json
  runs/
    0/
      build.log
      dumps/
      surefire-reports/
      gradle-tests.jsonl          # Gradle only
    1/
      ...                         # when --repeats is greater than 1
```

`callgraph.json` uses schema version 1:

- `nodes`: method metadata. Node `0` is `<root>`. A signature resembles `org.jsoup.nodes.Element#text()Ljava/lang/String;`.
- `contexts`: tests, fixtures, and context `0` (`<unattributed>`).
- `edges`: `[context, caller, callee, runs_seen, mean_count, counts_per_run]`.
- `aggregate_edges`: `[caller, callee, runs_seen, mean_count, contexts]`, combined across contexts.
- `runs`: commands, exit status, duration, dump details, and test-report counts.
- `stats`: node, edge, test, instrumentation, and stability summaries.
- `transform_failures`: a bounded sample of classes the agent could not transform.

An aggregate edge is stable when `runs_seen` equals the number of requested runs.

## Diff output

`dyncg-diff` writes:

```json
{
  "schema_version": 1,
  "before": {
    "file": ".../before/callgraph.json",
    "label": "before",
    "commit": "<parent-sha>"
  },
  "after": {
    "file": ".../after/callgraph.json",
    "label": "after",
    "commit": "<child-sha>"
  },
  "stats": {
    "before_edges": 5,
    "after_edges": 6,
    "added_edges": 2,
    "removed_edges": 1,
    "unchanged_edges": 4
  },
  "added_edges": [
    {
      "caller": "demo.Calculator#calculate()I",
      "callee": "demo.Calculator#afterCalculation()I"
    }
  ],
  "removed_edges": [
    {
      "caller": "demo.Calculator#calculate()I",
      "callee": "demo.Calculator#beforeCalculation()I"
    }
  ],
  "test_context_diff": {
    "available": true,
    "stats": {
      "before_contexts": 2,
      "after_contexts": 2,
      "added_contexts": 0,
      "removed_contexts": 0,
      "shared_contexts": 2,
      "changed_shared_contexts": 1,
      "unchanged_shared_contexts": 1,
      "before_edges": 8,
      "after_edges": 7,
      "added_edges": 0,
      "removed_edges": 1,
      "unchanged_edges": 7
    },
    "contexts": [
      {
        "context": "demo.CalculatorTest#emptyInput",
        "context_status": "shared",
        "before_status": "passed",
        "after_status": "passed",
        "stats": {
          "before_edges": 4,
          "after_edges": 3,
          "added_edges": 0,
          "removed_edges": 1,
          "unchanged_edges": 3
        },
        "added_edges": [],
        "removed_edges": [
          {
            "caller": "demo.Calculator#calculate()I",
            "callee": "demo.Calculator#normalize()I",
            "runs_seen": 2,
            "counts_per_run": [1, 1],
            "stable": true
          }
        ]
      }
    ]
  }
}
```

The top-level aggregate fields and schema version 1 are unchanged.
The nested `test_context_diff.stats` counts test-specific edge
occurrences, so the same caller/callee pair can count once per test. The `contexts` list contains
shared tests with edge changes and tests present in only one revision (`added` or `removed`), even
when they have no recorded edges. Unchanged shared tests are counted in the summary. A missing
test status is represented by `null`; test statuses are copied from the input graphs. Test contexts
with incomplete or unstable execution should be interpreted using those statuses and the edge
observations. If a changed edge has run counts, they describe the revision where it was observed,
and `stable` indicates that it appeared in every recorded run. Fixtures and unattributed edges
remain included in the aggregate diff; they are excluded from the test-context diff. When a legacy
graph lacks context data, `test_context_diff.available` is `false` and a reason is reported.

## Build static graphs with Fathom Soot

For Java 8, build the Fathom image from its `static_interface/soot` directory with
`docker build -t fathom-soot .`. If you already built the Fathom image under a different tag,
tag it as `fathom-soot` or pass its name with `--soot-runner 8=image-name`. For newer Java versions,
the CGSense runner template builds a pinned revision of Fathom's `SootInterface` with classic Soot
4.7.1. The runner uses `jrt:/` for JDK libraries in classpath analyses.

```bash
git clone --branch dev git@github.com:UTD-FAST-Lab/SootInterface.git /path/to/SootInterface
bash static-analysis/soot/build-runners.sh /path/to/SootInterface 11 17 21 25 26
```

CGSense looks up the pair's JDK in its bundled runner catalog and checks the actual JDK inside the
container. The build script uses the image names in the catalog. You can override a catalog entry
with `--soot-runner 17=image-name`. Compatible custom images provide `/SootInterface/run_soot.py`
with the Fathom arguments and JSON format. The current exporter supplies a classpath, so named-module
analysis needs a separate module-path integration. CGSense rejects preview bytecode.
On Java 25 and 26 the runner models two internal method-handle classes as placeholders when the
JDK generates them at runtime. Soot still requires the application dependencies on its classpath.

For the pipeline, add `--static-main-class com.example.Main` to `callgraph-pair`. The static stage
runs after building an accepted pair and before the instrumented tests. It exports application
classes and the resolved runtime classpath from the live checkouts. The chosen main class must be
in both revisions. For a library, provide a main harness in both inputs. Maven export uses the
standard `target/classes` layout. The integrated stage uses the JDK recorded for the pair. Static results
are saved under `static/` in the pair output directory.

### Analyze from shared test methods

For an accepted commit pair, use `--static-test-entrypoints` in place of `--static-main-class`:

```bash
java -jar target/cgsense-0.1.0-SNAPSHOT-jar-with-dependencies.jar callgraph-pair \
  --output outputs --static-test-entrypoints
```

Use commit pairs with unchanged tests and build files.
CGSense identifies test methods from each revision's compiled test classes and intersects their
full method signatures. It also selects shared test lifecycle methods, constructors and static
initializers relevant to the selected tests. Both revisions receive the same root signatures.
This preserves an unchanged test even when a production change affects its compiled call targets.

Soot analyzes each revision with its own application classes, test classes and test classpath.
The test bodies and their helpers participate in reachability, so Soot's CHA call graph algorithm
resolves production dispatch. The exported graphs in test-root mode contain edges whose caller and
callee classes both belong to `app.jar`. The main-class analysis keeps its existing behavior.

Each revision's `entrypoints.json` records the actual `entries`, the `shared_tests` and
`shared_fixtures`, the discovered roots, and the roots excluded because they are absent on the other
side. If no common test methods are discovered, the static stage reports failure with these files
available for inspection. Test-root analysis requires a modern CGSense Soot image (Java 11+).

The default dynamic invocation runs the full suite. Static roots represent recognized compiled tests,
including tests that may be skipped or fail at runtime. A dynamic `--tests` pattern restricts dynamic
execution only; use the full suite for this static test-root mode when preparing comparable graphs.
Runtime test discovery and framework-specific lifecycle behavior may also differ from static discovery.

For a standalone test-root analysis, supply `app.jar` and `tests.jar` in both input directories and
the resolved test classpath as JARs under `test-dependencies/` (falling back to `dependencies/` for
older bundles). The inputs must come from revisions with unchanged tests. Compiled method signatures
alone do not establish source-code equality. Invoke `static-callgraph-pair` with
`--static-test-entrypoints`, `--before`, `--after`, `--target-java` (11 or newer), and `--output`.

### Java 8 main-class demo

To run the Java 8 demo separately from mining and dynamic analysis, run these commands from the
CGSense root:

```bash
mvn -B package
bash static-analysis/demo/prepare.sh
java -jar target/cgsense-0.1.0-SNAPSHOT-jar-with-dependencies.jar static-callgraph-pair \
  --before target/static-analysis-demo/before \
  --after target/static-analysis-demo/after \
  --target-java 8 --static-main-class demo.Main \
  --output target/static-analysis-demo/results
```

The demo's after revision adds `demo.Main#checkout()V → demo.Main#ship()V`. The command writes
`before/soot.raw.json`, `after/soot.raw.json`, one normalized `static-callgraph.json` per revision,
and `analysis.json` with the run status. To supply another prebuilt pair, put `app.jar` at the root
of each input directory and any runtime dependency JARs under `dependencies/`. Run the standalone unit
tests without Docker with `mvn -Dtest=FathomSootAnalyzerTest,StaticInputTest,StaticAnalysisOptionsTest test`.

To verify the default runner for a version, use `bash static-analysis/soot/verify-runner.sh 17`
after packaging CGSense. Pass an image as the optional second argument to verify an override.
The script uses Docker and `jq`. It compiles the demo and its dependency with the selected JDK,
checks that both graphs resolve the dependency and JDK calls, and checks that `checkout → ship`
appears only in the after graph.
