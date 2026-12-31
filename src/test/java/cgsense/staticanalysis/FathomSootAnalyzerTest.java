package cgsense.staticanalysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cgsense.exec.CommandResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class FathomSootAnalyzerTest {
  @TempDir Path root;

  @Test
  void usesOneContainerAndWritesBothRawAndNormalizedGraphs() throws IOException {
    Path before = Files.createDirectory(root.resolve("before"));
    Path after = Files.createDirectory(root.resolve("after"));
    Path output = Files.createDirectory(root.resolve("output"));
    List<List<String>> commands = new ArrayList<>();
    var analyzer =
        new FathomSootAnalyzer(
            "fathom-soot",
            command -> {
              commands.add(command);
              stubRun(command, true);
              return new CommandResult(command, 0, 0, "both graphs completed");
            });

    analyzer.analyze(before, after, output, "demo.Main", 8, 60);

    assertEquals(1, commands.size());
    assertEquals(List.of("docker", "run", "--rm"), commands.getFirst().subList(0, 3));
    assertTrue(commands.getFirst().contains(before + ":/input/before:ro"));
    assertTrue(commands.getFirst().contains(after + ":/input/after:ro"));
    for (String side : List.of("before", "after")) {
      assertTrue(Files.isRegularFile(output.resolve(side).resolve("soot.raw.json")));
    }
    var edges =
        new ObjectMapper()
            .readTree(output.resolve("after/static-callgraph.json").toFile())
            .path("edges");
    assertEquals("demo.Main#checkout()V", edges.get(0).path("caller").asText());
    assertEquals("demo.Main#ship([Ljava/lang/String;)V", edges.get(0).path("callee").asText());
    assertEquals(5, edges.get(0).path("line").asInt());
    assertTrue(edges.get(0).path("bytecodeOffset").isNull());
    var diff = new ObjectMapper().readTree(output.resolve("diff.json").toFile());
    assertEquals(1, diff.path("stats").path("added_edges").asInt());
    assertEquals(
        "demo.Main#ship([Ljava/lang/String;)V",
        diff.path("added_edges").get(0).path("callee").asText());
  }

  @Test
  void preservesCompletedSideWhenOtherSideFails() throws IOException {
    Path output = Files.createDirectory(root.resolve("output"));
    var analyzer =
        new FathomSootAnalyzer(
            "fathom-soot",
            command -> {
              stubRun(command, false);
              return new CommandResult(command, 1, 0, "after timed out");
            });
    var error =
        assertThrows(
            IOException.class, () -> analyzer.analyze(root, root, output, "demo.Main", 8, 60));
    assertTrue(error.getMessage().contains("after graph missing or incomplete"));
    assertTrue(Files.isRegularFile(output.resolve("before/static-callgraph.json")));
    assertFalse(Files.exists(output.resolve("after/static-callgraph.json")));
    assertFalse(Files.exists(output.resolve("diff.json")));
    assertTrue(Files.readString(output.resolve("soot.log")).contains("after timed out"));
  }

  @Test
  void failsWhenBeforeCompletionMarkerMissing() throws IOException {
    Path output = Files.createDirectory(root.resolve("output"));
    var analyzer =
        new FathomSootAnalyzer(
            "fathom-soot",
            command -> {
              Path scratch = scratch(command);
              try {
                Files.writeString(scratch.resolve("cfa0/before.json"), "{}");
                Files.writeString(scratch.resolve("cfa0/after.json"), "{}");
                Files.createFile(scratch.resolve("after.complete"));
              } catch (IOException error) {
                throw new UncheckedIOException(error);
              }
              return new CommandResult(command, 0, 0, "runner exited cleanly");
            });

    IOException error =
        assertThrows(
            IOException.class, () -> analyzer.analyze(root, root, output, "demo.Main", 8, 60));

    assertTrue(error.getMessage().contains("before graph missing or incomplete"));
    assertFalse(Files.exists(output.resolve("before/static-callgraph.json")));
    assertTrue(Files.exists(output.resolve("after/static-callgraph.json")));
  }

  @Test
  void comparesUniqueEdgesIgnoringCallSitePositions() throws IOException {
    var before =
        List.of(
            new FathomGraph.Edge("demo.Main#run()V", "demo.Main#old()V", 10, 2),
            new FathomGraph.Edge("demo.Main#run()V", "demo.Main#shared()V", 11, 4),
            new FathomGraph.Edge("demo.Main#run()V", "demo.Main#shared()V", 12, 6));
    var after =
        List.of(
            new FathomGraph.Edge("demo.Main#run()V", "demo.Main#shared()V", 20, 8),
            new FathomGraph.Edge("demo.Main#run()V", "demo.Main#newMethod()V", 21, 10));
    StaticCallGraphDiff.write(root, before, after);

    var diff = new ObjectMapper().readTree(root.resolve("diff.json").toFile());
    var stats = diff.path("stats");
    assertEquals(2, stats.path("before_edges").asInt());
    assertEquals(2, stats.path("after_edges").asInt());
    assertEquals(1, stats.path("added_edges").asInt());
    assertEquals(1, stats.path("removed_edges").asInt());
    assertEquals(1, stats.path("unchanged_edges").asInt());
    assertEquals("demo.Main#old()V", diff.path("removed_edges").get(0).path("callee").asText());
    assertEquals("demo.Main#newMethod()V", diff.path("added_edges").get(0).path("callee").asText());
  }

  @Test
  void rejectsInvalidSootGraphShapes() throws IOException {
    Path graph = root.resolve("invalid.json");
    Files.writeString(graph, "{\"<demo.Main: void run()>\": {\"targetMethod\": \"bad\"}}");

    IOException error = assertThrows(IOException.class, () -> FathomGraph.read(graph));

    assertTrue(error.getMessage().contains("Expected edge array"));
  }

  @Test
  void suppliesIdenticalSharedTestRootsToBothAnalyses() throws IOException {
    Path before = Files.createDirectory(root.resolve("before"));
    Path after = Files.createDirectory(root.resolve("after"));
    Path output = Files.createDirectory(root.resolve("output"));
    writeTests(before, "oldTarget", "removedTest");
    writeTests(after, "newTarget", "addedTest");
    var analyzer =
        new FathomSootAnalyzer(
            "soot",
            command -> {
              try {
                Path scratch = scratch(command);
                var expected = List.of("<demo.SharedTest: void shared()>");
                assertEquals(expected, Files.readAllLines(scratch.resolve("before.entries")));
                assertEquals(expected, Files.readAllLines(scratch.resolve("after.entries")));
              } catch (IOException error) {
                throw new UncheckedIOException(error);
              }
              stubRun(command, true);
              return new CommandResult(command, 0, 0, "completed");
            });

    analyzer.analyze(before, after, output, StaticAnalysisOptions.TEST_ENTRY_POINTS, 17, 60);

    var mapper = new ObjectMapper();
    var left = mapper.readTree(output.resolve("before/entrypoints.json").toFile());
    var right = mapper.readTree(output.resolve("after/entrypoints.json").toFile());
    assertEquals(left.path("entries"), right.path("entries"));
    assertEquals(1, left.path("test_roots").asInt());
    assertEquals(
        "<demo.SharedTest: void removedTest()>", left.path("excluded_tests").get(0).asText());
    assertEquals(
        "<demo.SharedTest: void addedTest()>", right.path("excluded_tests").get(0).asText());
  }

  @Test
  void reportsBothSidesWithoutStartingSootWhenThereAreNoSharedTests() throws IOException {
    Path before = Files.createDirectory(root.resolve("before"));
    Path after = Files.createDirectory(root.resolve("after"));
    Path output = Files.createDirectory(root.resolve("output"));
    writeTests(before, "target", "onlyBefore", false);
    writeTests(after, "target", "onlyAfter", false);
    var analyzer =
        new FathomSootAnalyzer(
            "soot",
            command -> {
              throw new AssertionError("Should not start Soot without shared tests");
            });
    var error =
        assertThrows(
            IOException.class,
            () ->
                analyzer.analyze(
                    before, after, output, StaticAnalysisOptions.TEST_ENTRY_POINTS, 17, 60));
    assertTrue(error.getMessage().contains("No shared test methods"));
    assertTrue(Files.isRegularFile(output.resolve("before/entrypoints.json")));
    assertTrue(Files.isRegularFile(output.resolve("after/entrypoints.json")));
  }

  private static void writeTests(Path bundle, String target, String additionalTest)
      throws IOException {
    writeTests(bundle, target, additionalTest, true);
  }

  private static void writeTests(Path bundle, String target, String additionalTest, boolean shared)
      throws IOException {
    var writer = new ClassWriter(0);
    writer.visit(
        Opcodes.V17, Opcodes.ACC_PUBLIC, "demo/SharedTest", null, "java/lang/Object", null);
    for (String name : shared ? List.of("shared", additionalTest) : List.of(additionalTest)) {
      var method =
          writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, "()V", null, null);
      method.visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd();
      method.visitCode();
      method.visitMethodInsn(Opcodes.INVOKESTATIC, "demo/Production", target, "()V", false);
      method.visitInsn(Opcodes.RETURN);
      method.visitMaxs(0, 0);
      method.visitEnd();
    }
    writer.visitEnd();
    try (var jar = new JarOutputStream(Files.newOutputStream(bundle.resolve("tests.jar")))) {
      jar.putNextEntry(new JarEntry("demo/SharedTest.class"));
      jar.write(writer.toByteArray());
      jar.closeEntry();
    }
  }

  private static void stubRun(List<String> command, boolean afterComplete) {
    Path scratch = scratch(command);
    try {
      Files.writeString(scratch.resolve("cfa0/before.json"), "{}");
      Files.createFile(scratch.resolve("before.complete"));
      if (afterComplete) {
        Files.writeString(
            scratch.resolve("cfa0/after.json"),
            """
            {"<demo.Main: void checkout()>": [{"targetMethod": "<demo.Main: void ship(java.lang.String[])>",
                "lineNumber": 5, "bytecodeOffset": -1}]}
            """);
        Files.createFile(scratch.resolve("after.complete"));
      }
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  private static Path scratch(List<String> command) {
    String mount =
        command.stream().filter(arg -> arg.endsWith(":/output")).findFirst().orElseThrow();
    return Path.of(mount.substring(0, mount.length() - ":/output".length()));
  }
}
