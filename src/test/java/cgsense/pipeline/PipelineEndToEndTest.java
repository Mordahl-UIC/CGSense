package cgsense.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import cgsense.app.DataDir;
import cgsense.exec.Container;
import cgsense.exec.Containers;
import cgsense.io.JsonlReader;
import cgsense.io.JsonlWriter;
import cgsense.mining.CommitMiner;
import cgsense.model.CommitPair;
import cgsense.repo.Checkout;
import cgsense.repo.ContainerRepo;
import cgsense.repo.Repo;
import cgsense.staticanalysis.StaticAnalysisOptions;
import cgsense.staticanalysis.StaticAnalysisStage;
import cgsense.tester.driver.PairCallGraphRunner;
import cgsense.tester.driver.RunOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.Options;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises filtering, Docker builds, and dynamic and static graphs on one local Git history. */
@Tag("docker")
final class PipelineEndToEndTest {
  private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
  private static final int ANALYSIS_JAVA = 17;
  private static final String BUILD_IMAGE = "cgsense-build";
  private static final String SOOT_IMAGE = "cgsense-soot:4.7.1-java17";
  private static final String CALCULATOR = "src/main/java/demo/Calculator.java";
  private static final String MAIN = "src/main/java/demo/Main.java";
  private static final String TEST = "src/test/java/demo/CalculatorTest.java";
  private static final String POM = "pom.xml";

  private static final Edge TEST_TO_CALCULATE =
      new Edge("demo.CalculatorTest#calculates()V", "demo.Calculator#calculate()I");
  private static final Edge MAIN_TO_CALCULATE =
      new Edge("demo.Main#main([Ljava/lang/String;)V", "demo.Calculator#calculate()I");
  private static final Edge CALCULATE_TO_AFTER =
      new Edge("demo.Calculator#calculate()I", "demo.Calculator#afterCalculation()I");
  private static final Edge CALCULATE_TO_BEFORE =
      new Edge("demo.Calculator#calculate()I", "demo.Calculator#beforeCalculation()I");
  private static final Edge AFTER_TO_NORMALIZE =
      new Edge("demo.Calculator#afterCalculation()I", "demo.Calculator#normalize(I)I");

  private static final class Edge {
    final String caller;
    final String callee;

    Edge(String caller, String callee) {
      this.caller = caller;
      this.callee = callee;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Edge edge && caller.equals(edge.caller) && callee.equals(edge.callee);
    }

    @Override
    public int hashCode() {
      return Objects.hash(caller, callee);
    }

    @Override
    public String toString() {
      return caller + " -> " + callee;
    }
  }

  private static final class History {
    final RevCommit c0;
    final RevCommit c1;
    final RevCommit c2;
    final RevCommit c3;
    final RevCommit c4;
    final RevCommit c5;
    final RevCommit c6;
    final RevCommit c7;

    History(
        RevCommit c0,
        RevCommit c1,
        RevCommit c2,
        RevCommit c3,
        RevCommit c4,
        RevCommit c5,
        RevCommit c6,
        RevCommit c7) {
      this.c0 = c0;
      this.c1 = c1;
      this.c2 = c2;
      this.c3 = c3;
      this.c4 = c4;
      this.c5 = c5;
      this.c6 = c6;
      this.c7 = c7;
    }
  }

  @Test
  void filtersHistoryAndGeneratesExpectedDynamicAndStaticGraphs(@TempDir Path root)
      throws Exception {
    assumeTrue(dockerImageExists(BUILD_IMAGE), "Docker build image is unavailable: " + BUILD_IMAGE);
    assumeTrue(dockerImageExists(SOOT_IMAGE), "Soot runner image is unavailable: " + SOOT_IMAGE);

    Path agentJar = Path.of(System.getProperty("cgsense.agent.jar", "target/cgsense-agent.jar"));
    assumeTrue(Files.isRegularFile(agentJar), "Agent JAR is unavailable: " + agentJar);

    Path origin = root.resolve("origin");
    History history = createHistory(origin);
    DataDir data = new DataDir(root.resolve("data"));
    Files.createDirectories(data.root());
    String repoName = "e2e/pipeline-" + UUID.randomUUID().toString().substring(0, 8);

    int accepted;
    try (JsonlWriter writer =
        JsonlWriter.open(
            data.pairs(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
      accepted = new CommitMiner(data, writer).mine(repoName, origin.toUri().toString());
    }
    assertEquals(2, accepted, "The synthetic history must yield exactly two accepted pairs");

    List<CommitPair> pairs;
    try (var stream = JsonlReader.read(data.pairs(), CommitPair.class)) {
      pairs = stream.toList();
    }
    Set<String> actualPairs = new HashSet<>();
    for (CommitPair pair : pairs) {
      actualPairs.add(pair.parentSha() + ".." + pair.childSha());
    }
    assertEquals(
        Set.of(pairId(history.c1, history.c2), pairId(history.c4, history.c5)),
        actualPairs,
        "Only the two real, small production changes should survive mining");

    CommitPair mined =
        pairs.stream()
            .filter(pair -> pair.childSha().equals(history.c5.name()))
            .findFirst()
            .orElseThrow();
    assertEquals(List.of(CALCULATOR), mined.files().stream().map(f -> f.filePath()).toList());

    // Pin the analysis to Java 17 so the test has one explicit build and Soot runner contract.
    CommitPair selected =
        new CommitPair(
            mined.fullName(),
            mined.parentSha(),
            mined.childSha(),
            ANALYSIS_JAVA,
            mined.buildTool(),
            mined.files());
    Path pairOutput = root.resolve("output").resolve(selected.ID());
    Path sources = root.resolve("sources");
    Path staticInput = root.resolve("static-input");

    Container.Builder setup = Containers.repo(DataDir.slug(repoName), data.clone(repoName));
    try (Container box = ContainerRepo.withTools(setup, agentJar).start()) {
      Repo repo = new ContainerRepo(box);
      try (Checkout before = repo.checkout(selected.parent());
          Checkout after = repo.checkout(selected.child())) {
        before.copyTo(sources.resolve("before"));
        after.copyTo(sources.resolve("after"));
        assertTrue(before.build(ANALYSIS_JAVA), "C4 must build on Java 17");
        assertTrue(after.build(ANALYSIS_JAVA), "C5 must build on Java 17");

        before.exportStaticInput(staticInput.resolve("before"));
        after.exportStaticInput(staticInput.resolve("after"));

        PairCallGraphRunner.run(selected, before, after, pairOutput, runOptions(agentJar));
      }
    }

    Path staticOutput = pairOutput.resolve("static");
    var staticStage =
        new StaticAnalysisStage(
            new StaticAnalysisOptions("demo.Main", Map.of(ANALYSIS_JAVA, SOOT_IMAGE), 300));
    staticStage.analyze(
        staticInput.resolve("before"), staticInput.resolve("after"), staticOutput, ANALYSIS_JAVA);

    assertDynamicOutput(pairOutput, selected);
    assertStaticOutput(staticOutput);
    Path testRootOutput = pairOutput.resolve("static-test-roots");
    new StaticAnalysisStage(
            new StaticAnalysisOptions(
                StaticAnalysisOptions.TEST_ENTRY_POINTS, Map.of(ANALYSIS_JAVA, SOOT_IMAGE), 300))
        .analyze(
            staticInput.resolve("before"),
            staticInput.resolve("after"),
            testRootOutput,
            ANALYSIS_JAVA);
    assertStaticTestRoots(testRootOutput);
    assertFalse(
        Files.exists(pairOutput.resolve("edge-ast-matches.json")),
        "AST mapping is intentionally outside this end-to-end test");
  }

  private static History createHistory(Path origin) throws Exception {
    Files.createDirectories(origin);
    try (Git git = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
      RevCommit c0 =
          commit(
              git,
              origin,
              "C0 baseline",
              files(
                  POM,
                  pom(false),
                  MAIN,
                  mainSource(),
                  "src/main/java/demo/Calculation.java",
                  "package demo; public interface Calculation { int calculate(); }\n",
                  CALCULATOR,
                  calculatorDirect(1),
                  TEST,
                  calculatorTest(1),
                  "README.md",
                  "# Pipeline fixture\n"));
      RevCommit c1 =
          commit(
              git,
              origin,
              "C1 comment only",
              files(CALCULATOR, "package demo;\n\n// Performs the calculation.\n" + classBody(1)));
      RevCommit c2 =
          commit(
              git,
              origin,
              "C2 valid production change",
              files(CALCULATOR, calculatorBeforeMethod(1)));
      RevCommit c3 =
          commit(git, origin, "C3 documentation only", files("README.md", "# Updated docs\n"));
      RevCommit c4 =
          commit(
              git,
              origin,
              "C4 production and test change",
              files(CALCULATOR, calculatorBeforeMethod(2), TEST, calculatorTest(2)));
      RevCommit c5 =
          commit(
              git,
              origin,
              "C5 valid call graph change",
              files(CALCULATOR, calculatorCallChain(false, 0)));
      RevCommit c6 =
          commit(
              git,
              origin,
              "C6 build and production change",
              files(CALCULATOR, calculatorCallChain(true, 0), POM, pom(true)));
      RevCommit c7 =
          commit(
              git,
              origin,
              "C7 exactly twenty Java lines",
              files(CALCULATOR, calculatorCallChain(true, 20)));
      return new History(c0, c1, c2, c3, c4, c5, c6, c7);
    }
  }

  private static RevCommit commit(
      Git git, Path repository, String message, Map<String, String> changes) throws Exception {
    for (var change : changes.entrySet()) {
      Path path = repository.resolve(change.getKey());
      Files.createDirectories(path.getParent());
      Files.writeString(path, change.getValue());
    }
    git.add().addFilepattern(".").call();
    PersonIdent author = new PersonIdent("CGSense test", "test@cgsense.local");
    return git.commit().setMessage(message).setAuthor(author).setCommitter(author).call();
  }

  private static Map<String, String> files(String... pathsAndContents) {
    Map<String, String> result = new LinkedHashMap<>();
    for (int i = 0; i < pathsAndContents.length; i += 2) {
      result.put(pathsAndContents[i], pathsAndContents[i + 1]);
    }
    return result;
  }

  private static String pairId(RevCommit parent, RevCommit child) {
    return parent.name() + ".." + child.name();
  }

  private static String pom(boolean changed) {
    return """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>demo</groupId>
          <artifactId>pipeline-fixture</artifactId>
          <version>1.0-SNAPSHOT</version>
        %s
          <properties>
            <maven.compiler.release>17</maven.compiler.release>
            <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
          </properties>
          <dependencies>
            <dependency>
              <groupId>org.junit.jupiter</groupId>
              <artifactId>junit-jupiter</artifactId>
              <version>6.1.2</version>
              <scope>test</scope>
            </dependency>
          </dependencies>
          <build>
            <plugins>
              <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-surefire-plugin</artifactId>
                <version>3.2.5</version>
              </plugin>
            </plugins>
          </build>
        </project>
        """
        .formatted(changed ? "  <description>Changed build metadata</description>" : "");
  }

  private static String mainSource() {
    return """
        package demo;

        public final class Main {
          private Main() {}

          public static void main(String[] args) {
            new Calculator().calculate();
          }
        }
        """;
  }

  private static String calculatorTest(int expected) {
    return """
        package demo;

        import static org.junit.jupiter.api.Assertions.assertEquals;
        import org.junit.jupiter.api.Test;

        class CalculatorTest {
          @Test
          void calculates() {
            Calculation calculation = new Calculator();
            assertEquals(%d, calculation.calculate());
          }
        }
        """
        .formatted(expected);
  }

  private static String calculatorDirect(int value) {
    return "package demo;\n\n" + classBody(value);
  }

  private static String classBody(int value) {
    return """
        public class Calculator implements Calculation {
          public int calculate() {
            return %d;
          }
        }
        """
        .formatted(value);
  }

  private static String calculatorBeforeMethod(int value) {
    return """
        package demo;

        public class Calculator implements Calculation {
          public int calculate() {
            return beforeCalculation();
          }

          int beforeCalculation() {
            return %d;
          }
        }
        """
        .formatted(value);
  }

  private static String calculatorCallChain(boolean useMathAbs, int extraLines) {
    StringBuilder statements = new StringBuilder();
    for (int i = 0; i < extraLines; i++) {
      statements.append("    int value").append(i).append(" = ").append(i).append(";\n");
    }
    return "package demo;\n\npublic class Calculator implements Calculation {\n"
        + "  public int calculate() {\n"
        + statements
        + "    return afterCalculation();\n"
        + "  }\n\n"
        + "  int afterCalculation() {\n"
        + "    return normalize(2);\n"
        + "  }\n\n"
        + "  int normalize(int value) {\n"
        + (useMathAbs ? "    return Math.abs(value);\n" : "    return value;\n")
        + "  }\n"
        + "}\n";
  }

  private static RunOptions runOptions(Path agentJar) throws Exception {
    Options options = RunOptions.addTo(new Options());
    var command =
        new DefaultParser()
            .parse(
                options,
                new String[] {
                  "--agent-jar",
                  agentJar.toString(),
                  "--include",
                  "demo/",
                  "--repeats",
                  "1",
                  "--flush",
                  "0"
                });
    return RunOptions.from(command);
  }

  private static void assertDynamicOutput(Path output, CommitPair pair) throws IOException {
    JsonNode before = JSON.readTree(output.resolve("before/callgraph.json").toFile());
    JsonNode after = JSON.readTree(output.resolve("after/callgraph.json").toFile());
    assertEquals(pair.parentSha(), before.path("commit").asText());
    assertEquals(pair.childSha(), after.path("commit").asText());
    assertEquals(1, before.path("stats").path("tests").asInt());
    assertEquals(1, after.path("stats").path("tests").asInt());
    assertEquals(0, before.path("stats").path("runs_without_tests").asInt());
    assertEquals(0, after.path("stats").path("runs_without_tests").asInt());

    Set<Edge> beforeEdges = dynamicEdges(before);
    Set<Edge> afterEdges = dynamicEdges(after);
    assertTrue(beforeEdges.contains(TEST_TO_CALCULATE));
    assertTrue(afterEdges.contains(TEST_TO_CALCULATE));
    assertFalse(beforeEdges.contains(CALCULATE_TO_AFTER));
    assertFalse(beforeEdges.contains(AFTER_TO_NORMALIZE));
    assertTrue(afterEdges.contains(CALCULATE_TO_AFTER));
    assertTrue(afterEdges.contains(AFTER_TO_NORMALIZE));
    assertTrue(beforeEdges.contains(CALCULATE_TO_BEFORE));
    assertFalse(afterEdges.contains(CALCULATE_TO_BEFORE));

    JsonNode diff = JSON.readTree(output.resolve("diff.json").toFile());
    assertEquals(
        Set.of(CALCULATE_TO_AFTER, AFTER_TO_NORMALIZE), objectEdges(diff.path("added_edges")));
    assertEquals(Set.of(CALCULATE_TO_BEFORE), objectEdges(diff.path("removed_edges")));
  }

  private static void assertStaticOutput(Path output) throws IOException {
    JsonNode analysis = JSON.readTree(output.resolve("analysis.json").toFile());
    assertEquals("success", analysis.path("status").asText(), analysis.toString());
    JsonNode before = JSON.readTree(output.resolve("before/static-callgraph.json").toFile());
    JsonNode after = JSON.readTree(output.resolve("after/static-callgraph.json").toFile());
    Set<Edge> beforeEdges = objectEdges(before.path("edges"));
    Set<Edge> afterEdges = objectEdges(after.path("edges"));
    assertTrue(beforeEdges.contains(MAIN_TO_CALCULATE));
    assertTrue(afterEdges.contains(MAIN_TO_CALCULATE));
    assertFalse(beforeEdges.contains(CALCULATE_TO_AFTER));
    assertFalse(beforeEdges.contains(AFTER_TO_NORMALIZE));
    assertTrue(afterEdges.contains(CALCULATE_TO_AFTER));
    assertTrue(afterEdges.contains(AFTER_TO_NORMALIZE));
    assertTrue(beforeEdges.contains(CALCULATE_TO_BEFORE));
    assertFalse(afterEdges.contains(CALCULATE_TO_BEFORE));
    assertEquals(
        Set.of(CALCULATE_TO_AFTER, AFTER_TO_NORMALIZE),
        difference(applicationEdges(afterEdges), applicationEdges(beforeEdges)));
    assertEquals(
        Set.of(CALCULATE_TO_BEFORE),
        difference(applicationEdges(beforeEdges), applicationEdges(afterEdges)));
  }

  private static void assertStaticTestRoots(Path output) throws IOException {
    for (String side : List.of("before", "after")) {
      JsonNode roots = JSON.readTree(output.resolve(side + "/entrypoints.json").toFile());
      Set<String> entries = new HashSet<>();
      roots.path("entries").forEach(entry -> entries.add(entry.asText()));
      assertEquals(
          Set.of(
              "<demo.CalculatorTest: void <init>()>", "<demo.CalculatorTest: void calculates()>"),
          entries);
      assertEquals(1, roots.path("test_roots").asInt());
      assertEquals(
          "<demo.CalculatorTest: void calculates()>", roots.path("shared_tests").get(0).asText());
    }
    Set<Edge> before =
        objectEdges(
            JSON.readTree(output.resolve("before/static-callgraph.json").toFile()).path("edges"));
    Set<Edge> after =
        objectEdges(
            JSON.readTree(output.resolve("after/static-callgraph.json").toFile()).path("edges"));
    for (Set<Edge> edges : List.of(before, after)) {
      assertTrue(
          edges.stream()
              .allMatch(
                  edge ->
                      edge.caller.startsWith("demo.Calculator#")
                          && edge.callee.startsWith("demo.Calculator#")),
          "Expected production edges only: " + edges);
    }
    assertEquals(Set.of(CALCULATE_TO_AFTER, AFTER_TO_NORMALIZE), difference(after, before));
    assertEquals(Set.of(CALCULATE_TO_BEFORE), difference(before, after));
    assertFalse(before.contains(MAIN_TO_CALCULATE));
    assertFalse(after.contains(MAIN_TO_CALCULATE));
  }

  private static Set<Edge> dynamicEdges(JsonNode graph) {
    Map<Integer, String> nodes = new LinkedHashMap<>();
    for (JsonNode node : graph.path("nodes")) {
      nodes.put(node.path("id").asInt(), node.path("signature").asText());
    }
    Set<Edge> result = new HashSet<>();
    for (JsonNode row : graph.path("aggregate_edges")) {
      result.add(new Edge(nodes.get(row.get(0).asInt()), nodes.get(row.get(1).asInt())));
    }
    return result;
  }

  private static Set<Edge> objectEdges(JsonNode edges) {
    Set<Edge> result = new HashSet<>();
    for (JsonNode edge : edges) {
      result.add(new Edge(edge.path("caller").asText(), edge.path("callee").asText()));
    }
    return result;
  }

  private static Set<Edge> difference(Set<Edge> left, Set<Edge> right) {
    Set<Edge> result = new HashSet<>(left);
    result.removeAll(right);
    return result;
  }

  private static Set<Edge> applicationEdges(Set<Edge> edges) {
    Set<Edge> result = new HashSet<>();
    for (Edge edge : edges) {
      if (edge.caller.startsWith("demo.") && edge.callee.startsWith("demo.")) {
        result.add(edge);
      }
    }
    return result;
  }

  private static boolean dockerImageExists(String image) {
    try {
      Process process =
          new ProcessBuilder("docker", "image", "inspect", image)
              .redirectErrorStream(true)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start();
      if (!process.waitFor(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        return false;
      }
      return process.exitValue() == 0;
    } catch (IOException error) {
      return false;
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
