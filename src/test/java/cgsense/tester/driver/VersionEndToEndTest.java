package cgsense.tester.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cgsense.app.Main;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

// to validate the pipelines mechanics
/// End-to-end test for the `dyncg version` command, which generates a dynamic call graph for an
/// already checked-out project version.

final class VersionEndToEndTest {

  private static final String BEFORE_SHA = "1111111111111111111111111111111111111111";

  private static final String AFTER_SHA = "2222222222222222222222222222222222222222";

  @Test
  void generatesAndDiffsVersionCallGraphs(@TempDir Path tempDir) throws Exception {
    Path fixture = Paths.get("src/test/fixture/version-pair").toAbsolutePath().normalize();

    Path agentJar = TestRunOptions.defaultAgentJar();

    Path beforeProject = fixture.resolve("before");

    Path afterProject = fixture.resolve("after");

    Path beforeOutput = tempDir.resolve("before");
    Path afterOutput = tempDir.resolve("after");
    Path diffOutput = tempDir.resolve("diff.json");

    assertTrue(Files.isRegularFile(agentJar), "Agent JAR does not exist: " + agentJar);

    assertTrue(
        Files.isRegularFile(beforeProject.resolve("pom.xml")),
        "Before dummy project does not exist");

    assertTrue(
        Files.isRegularFile(afterProject.resolve("pom.xml")), "After dummy project does not exist");

    int beforeExit =
        Main.execute(
            "version",
            "--project-dir",
            beforeProject.toString(),
            "--out",
            beforeOutput.toString(),
            "--label",
            "before",
            "--commit",
            BEFORE_SHA,
            "--include",
            "demo/",
            "--repeats",
            "1",
            "--java-home",
            System.getProperty("java.home"),
            "--build-tool",
            "maven",
            "--agent-jar",
            agentJar.toString());

    assertEquals(0, beforeExit, "Before-version analysis failed");

    int afterExit =
        Main.execute(
            "version",
            "--project-dir",
            afterProject.toString(),
            "--out",
            afterOutput.toString(),
            "--label",
            "after",
            "--commit",
            AFTER_SHA,
            "--include",
            "demo/",
            "--repeats",
            "1",
            "--java-home",
            System.getProperty("java.home"),
            "--build-tool",
            "maven",
            "--agent-jar",
            agentJar.toString());

    assertEquals(0, afterExit, "After-version analysis failed");

    Path beforeGraph = beforeOutput.resolve("callgraph.json");

    Path afterGraph = afterOutput.resolve("callgraph.json");

    assertTrue(Files.isRegularFile(beforeGraph));
    assertTrue(Files.isRegularFile(afterGraph));

    JsonNode beforeJson = Json.MAPPER.readTree(beforeGraph.toFile());

    JsonNode afterJson = Json.MAPPER.readTree(afterGraph.toFile());

    assertEquals("before", beforeJson.path("version_label").asText());

    assertEquals(BEFORE_SHA, beforeJson.path("commit").asText());

    assertEquals("after", afterJson.path("version_label").asText());

    assertEquals(AFTER_SHA, afterJson.path("commit").asText());

    assertEquals(1, beforeJson.path("stats").path("tests").asInt());

    assertEquals(1, afterJson.path("stats").path("tests").asInt());

    assertEquals(0, beforeJson.path("stats").path("runs_without_tests").asInt());

    assertEquals(0, afterJson.path("stats").path("runs_without_tests").asInt());

    Map<String, Object> diff = CallGraphDiffMain.buildDiff(beforeGraph, afterGraph);

    Json.writePretty(diffOutput, diff);

    assertTrue(Files.isRegularFile(diffOutput));

    JsonNode diffJson = Json.MAPPER.valueToTree(diff);

    assertEquals(2, diffJson.path("stats").path("added_edges").asInt());

    assertEquals(1, diffJson.path("stats").path("removed_edges").asInt());

    assertTrue(
        containsEdge(
            diffJson.path("added_edges"),
            "demo.Calculator#calculate()I",
            "demo.Calculator#afterCalculation()I"));

    assertTrue(
        containsEdge(
            diffJson.path("added_edges"),
            "demo.Calculator#afterCalculation()I",
            "demo.Calculator#normalize(I)I"));

    assertTrue(
        containsEdge(
            diffJson.path("removed_edges"),
            "demo.Calculator#calculate()I",
            "demo.Calculator#beforeCalculation()I"));
  }

  /** Without --include or --commit, the packages come from the sources and no commit is set. */
  @Test
  void detectsIncludesWhenNoneAreGiven(@TempDir Path tempDir) throws Exception {
    // A copy, so the build's target/ is not left in the fixture.
    Path project = tempDir.resolve("project");
    FileUtil.copyTree(Paths.get("src/test/fixture/version-pair/before"), project);
    Path out = tempDir.resolve("out");

    int exit =
        Main.execute(
            "version",
            "--project-dir",
            project.toString(),
            "--out",
            out.toString(),
            "--repeats",
            "1",
            "--java-home",
            System.getProperty("java.home"),
            "--build-tool",
            "maven",
            "--agent-jar",
            TestRunOptions.defaultAgentJar().toString());

    assertEquals(0, exit);
    JsonNode graph = Json.MAPPER.readTree(out.resolve("callgraph.json").toFile());
    assertEquals("version", graph.path("version_label").asText());
    assertTrue(graph.path("commit").isNull(), graph.path("commit").toString());
    assertEquals("demo/", graph.path("include_prefixes").path(0).asText());
    assertEquals(1, graph.path("stats").path("tests").asInt());
    assertTrue(graph.path("stats").path("nodes").asInt() > 0, graph.path("stats").toString());
  }

  private static boolean containsEdge(JsonNode edges, String caller, String callee) {
    for (JsonNode edge : edges) {
      if (caller.equals(edge.path("caller").asText())
          && callee.equals(edge.path("callee").asText())) {
        return true;
      }
    }

    return false;
  }
}
