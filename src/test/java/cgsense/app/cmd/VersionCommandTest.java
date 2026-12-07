package cgsense.app.cmd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import cgsense.app.Main;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Errors that stop {@code version} before any build runs. */
class VersionCommandTest {
  /** An unknown build tool fails before the project is scanned or anything is written. */
  @Test
  void unknownBuildToolFailsFirst(@TempDir Path dir) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project"));
    Path out = dir.resolve("out");
    assertEquals(
        1,
        Main.execute(
            "version",
            "--project-dir",
            project.toString(),
            "--out",
            out.toString(),
            "--build-tool",
            "ant",
            "--include",
            "demo/"));
    assertFalse(Files.exists(out));
  }

  @Test
  void projectWithoutPackagesNeedsInclude(@TempDir Path dir) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project"));
    Path out = dir.resolve("out");
    assertEquals(
        2,
        Main.execute(
            "version",
            "--project-dir",
            project.toString(),
            "--out",
            out.toString(),
            "--build-tool",
            "maven"));
    assertFalse(Files.exists(out));
  }
}
