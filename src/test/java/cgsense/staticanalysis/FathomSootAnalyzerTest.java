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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    assertTrue(Files.readString(output.resolve("soot.log")).contains("after timed out"));
  }

  private static void stubRun(List<String> command, boolean afterComplete) {
    String mount =
        command.stream().filter(arg -> arg.endsWith(":/output")).findFirst().orElseThrow();
    Path scratch = Path.of(mount.substring(0, mount.length() - ":/output".length()));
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
}
