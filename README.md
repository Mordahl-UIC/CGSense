# CGSense

Mines commit pairs from GitHub Java projects and generates a dynamic call graph for each version
by running its tests under an agent, then diffs the two graphs.

## Requirements

- JDK 21 and Maven
- Docker, for `callgraph-pair`
- A `GITHUB_TOKEN` in `.env` or the environment, for `discover` (it works without one, but
  GitHub rate-limits unauthenticated requests)

## Make targets

Every target that builds or runs the project formats the sources first, so the CI formatting check
passes.

| Target       | Does                                                                    |
| ------------ | ----------------------------------------------------------------------- |
| `make fmt`   | `mvn spotless:apply`                                                    |
| `make build` | `fmt`, then `mvn clean package` (jar and unit tests)                    |
| `make run`   | `build`, then runs the jar with `ARGS`                                  |
| `make test`  | `fmt`, then `mvn verify` (unit tests, end-to-end tests, spotless check) |
| `make image` | builds the `cgsense-build` Docker image                                 |
| `make clean` | `mvn clean`                                                             |

Pick the command with `ARGS`; the Makefile defines one per pipeline step:

```sh
make run ARGS="discover --limit 3"
make run ARGS=mine-pairs
make run ARGS="callgraph-pair --output output/"
```

## Pipeline

The steps run in order and share the fixed `data/` directory.

| Command          | Reads              | Writes                              | Needs                |
| ---------------- | ------------------ | ----------------------------------- | -------------------- |
| `discover`       | GitHub search      | `data/repos.jsonl`                  | `GITHUB_TOKEN`       |
| `mine-pairs`     | `data/repos.jsonl` | `data/pairs.jsonl`, `data/clones`   | git                  |
| `callgraph-pair` | `data/pairs.jsonl` | call graphs and diffs in `--output` | Docker, `make image` |

- `discover --limit <n> [--criteria <file>]`: finds repositories matching the criteria (default:
  the bundled `default-repo-criteria.json`; see `config/` for an example).
- `mine-pairs`: finds parent/child commit pairs in those repositories.
- `callgraph-pair --output <dir>`: builds and tests both commits of each pair in a container and
  writes their call graphs and the diff.

`version` runs a single project that is already checked out on this machine, without the pipeline:

```sh
java -jar target/cgsense-0.1.0-SNAPSHOT-jar-with-dependencies.jar version \
  --project-dir <dir> --out <dir> --build-tool maven
```

Run any command with `--help` for all of its options. Set `CGSENSE_LOG` (for example `FINE`) to
change the log level.

## Tests

`mvn test` runs the unit tests only. The `*EndToEndTest` classes need the agent jar, which is
built during `package`, so they run under `mvn verify` (or `make test`).
