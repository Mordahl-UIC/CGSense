package cgsense.tester.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GraphBuilderTest {
  @Test
  void formatsJvmMethodSignatures() {
    assertEquals(
        "demo.Calculator#calculate(I)I",
        GraphBuilder.signature("demo/Calculator", "calculate", "(I)I"));
  }

  @Test
  void jvmRoles() {
    assertEquals(
        "test-jvm",
        GraphBuilder.jvmRole("/x/target/surefire/surefirebooter123.jar /x/target/surefire 2026"));
    assertEquals(
        "maven", GraphBuilder.jvmRole("org.codehaus.plexus.classworlds.launcher.Launcher -B test"));
    assertEquals(
        "test-jvm",
        GraphBuilder.jvmRole(
            "worker.org.gradle.process.internal.worker.GradleWorkerMain 'Gradle Test Executor 1'"));
    assertEquals(
        "gradle", GraphBuilder.jvmRole("org.gradle.launcher.daemon.bootstrap.GradleDaemon 8.10"));
    assertEquals("other", GraphBuilder.jvmRole("com.example.Server"));
  }

  @Test
  void marksUnreadableDumpAsUnused(@TempDir Path dir) throws Exception {
    Path broken = dir.resolve("broken.json");
    Files.writeString(broken, "{");

    GraphBuilder.RunGraph graph = GraphBuilder.loadRun(run(0, dir, List.of(broken), null));

    assertEquals(1, graph.dumps.size());
    assertEquals(false, graph.dumps.get(0).get("used"));
    assertTrue(graph.dumps.get(0).get("reason").toString().startsWith("unreadable:"));
    assertTrue(graph.edges.isEmpty());
  }

  @Test
  void ignoresBuildJvmWhenTestJvmDumpExists(@TempDir Path dir) throws Exception {
    Path buildDump =
        writeDump(
            dir.resolve("build.json"),
            "org.codehaus.plexus.classworlds.launcher.Launcher",
            1,
            2,
            "demo/Build",
            "caller",
            "buildOnly");
    Path testDump =
        writeDump(
            dir.resolve("test.json"),
            "org.apache.maven.surefire.booter.ForkedBooter",
            1,
            2,
            "demo/Tested",
            "caller",
            "testOnly");

    GraphBuilder.RunGraph graph =
        GraphBuilder.loadRun(run(0, dir, List.of(buildDump, testDump), null));

    assertEquals(false, graph.dumps.get(0).get("used"));
    assertEquals(true, graph.dumps.get(1).get("used"));
    assertEquals(1, graph.edges.size());
    GraphBuilder.EdgeKey edge = graph.edges.keySet().iterator().next();
    assertEquals("demo.Tested#testOnly()V", edge.callee);
  }

  @Test
  void mergesLocalMethodIdsBySignature(@TempDir Path dir) throws Exception {
    Path first =
        writeDump(
            dir.resolve("first.json"),
            "example.First",
            1,
            2,
            "demo/Calculator",
            "calculate",
            "normalize",
            2);
    Path second =
        writeDump(
            dir.resolve("second.json"),
            "example.Second",
            8,
            9,
            "demo/Calculator",
            "calculate",
            "normalize",
            3);

    GraphBuilder.RunGraph graph = GraphBuilder.loadRun(run(0, dir, List.of(first, second), null));

    assertEquals(1, graph.edges.size());
    assertEquals(5L, graph.edges.values().iterator().next());
    GraphBuilder.EdgeKey edge = graph.edges.keySet().iterator().next();
    assertEquals("demo.Calculator#calculate()V", edge.caller);
    assertEquals("demo.Calculator#normalize()V", edge.callee);
  }

  @Test
  void marksTestAsFlaky(@TempDir Path dir) throws Exception {
    Path passed = dir.resolve("passed.jsonl");
    Path failed = dir.resolve("failed.jsonl");
    Files.writeString(
        passed,
        "{\"class\":\"demo.CalculatorTest\",\"method\":\"calculates()\","
            + "\"name\":\"calculates()\",\"status\":\"passed\",\"failure\":null}\n");
    Files.writeString(
        failed,
        "{\"class\":\"demo.CalculatorTest\",\"method\":\"calculates()\","
            + "\"name\":\"calculates()\",\"status\":\"failed\",\"failure\":null}\n");

    VersionGraph graph =
        GraphBuilder.build(
            "before",
            "abc",
            dir,
            List.of("demo/"),
            List.of(run(0, dir, List.of(), passed), run(1, dir, List.of(), failed)),
            new ProjectSources());

    Map<String, Object> test =
        graph.contexts.stream()
            .filter(c -> "demo.CalculatorTest#calculates".equals(c.get("name")))
            .findFirst()
            .orElseThrow();
    assertEquals("flaky", test.get("status"));
    assertEquals(List.of("passed", "failed"), test.get("run_statuses"));
  }

  @Test
  void excludesIncompleteDumpAndRecognizesCompletedCheckpoint(@TempDir Path dir) throws Exception {
    Path incompleteDir = Files.createDirectory(dir.resolve("incomplete"));
    Path partial =
        writeDump(
            incompleteDir.resolve("fork.json"),
            "ForkedBooter",
            1,
            2,
            "demo/Calculator",
            "calculate",
            "partialOnly");
    Files.writeString(
        partial, Files.readString(partial).replace("\"complete\":true", "\"complete\":false"));
    GraphBuilder.RunGraph missing = GraphBuilder.loadRun(run(0, dir, List.of(partial), null));
    assertEquals(1, missing.incompleteDumps);
    assertTrue(missing.edges.isEmpty());
    Path complete =
        writeDump(
            dir.resolve("fork.json"),
            "ForkedBooter",
            1,
            2,
            "demo/Calculator",
            "calculate",
            "finished");
    GraphBuilder.RunGraph recovered =
        GraphBuilder.loadRun(run(0, dir, List.of(partial, complete), null));
    assertEquals(0, recovered.incompleteDumps);
    assertEquals(1, recovered.completeDumps);
    assertEquals(1, recovered.edges.size());
    assertEquals("demo.Calculator#finished()V", recovered.edges.keySet().iterator().next().callee);
  }

  private static RunResult run(int index, Path dir, List<Path> dumps, Path testLog) {
    return new RunResult(index, dir, List.of("test"), 0, false, 0.1, dumps, List.of(), testLog);
  }

  private static Path writeDump(
      Path path,
      String command,
      int callerId,
      int calleeId,
      String owner,
      String caller,
      String callee)
      throws IOException {
    return writeDump(path, command, callerId, calleeId, owner, caller, callee, 1);
  }

  private static Path writeDump(
      Path path,
      String command,
      int callerId,
      int calleeId,
      String owner,
      String caller,
      String callee,
      long count)
      throws IOException {
    String json =
        "{\"complete\":true,\"command\":\""
            + command
            + "\",\"methods\":[[0,\"<root>\",\"<root>\",\"\",0],["
            + callerId
            + ",\""
            + owner
            + "\",\""
            + caller
            + "\",\"()V\",0],["
            + calleeId
            + ",\""
            + owner
            + "\",\""
            + callee
            + "\",\"()V\",0]],\"contexts\":[[0,\"\",\"\",0]],\"edges\":[[0,"
            + callerId
            + ","
            + calleeId
            + ","
            + count
            + "]]}";
    Files.writeString(path, json);
    return path;
  }
}
