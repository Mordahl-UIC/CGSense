package cgsense.app.cmd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import cgsense.app.DataDir;
import cgsense.app.Main;
import cgsense.io.JsonlWriter;
import cgsense.model.CommitPair;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The checks {@code callgraph-pair} makes before it starts any container. */
class CallGraphPairCommandTest {
  @Test
  void failsWhenPairsFileIsMissing(@TempDir Path dir) {
    DataDir data = new DataDir(dir.resolve("data"));
    assertEquals(
        1, Main.execute(new CallGraphPairCommand(data), "--output", dir.resolve("out").toString()));
  }

  /** A repo with no clone is skipped, its pairs count as failed, and no container is started. */
  @Test
  void pairsWithoutACloneFail(@TempDir Path dir) throws Exception {
    DataDir data = new DataDir(Files.createDirectories(dir.resolve("data")));
    try (JsonlWriter writer = JsonlWriter.open(data.pairs())) {
      writer.write(new CommitPair("o/r", "a".repeat(40), "b".repeat(40), 17, "maven", List.of()));
    }
    Path agent = Files.createFile(dir.resolve("agent.jar"));
    Path out = dir.resolve("out");

    assertEquals(
        1,
        Main.execute(
            new CallGraphPairCommand(data),
            "--output",
            out.toString(),
            "--agent-jar",
            agent.toString()));
    assertFalse(Files.exists(out.resolve("o_r")));
  }

  @Test
  void missingAgentJarIsUsageError(@TempDir Path dir) throws Exception {
    DataDir data = new DataDir(Files.createDirectories(dir.resolve("data")));
    Files.writeString(data.pairs(), "");
    assertEquals(
        2,
        Main.execute(
            new CallGraphPairCommand(data),
            "--output",
            dir.resolve("out").toString(),
            "--agent-jar",
            dir.resolve("no-such.jar").toString()));
  }
}
