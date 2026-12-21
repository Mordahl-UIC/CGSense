package cgsense.staticanalysis;

import cgsense.exec.CommandResult;
import cgsense.exec.CommandRunner;
import cgsense.tester.driver.FileUtil;
import cgsense.tester.driver.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class FathomSootAnalyzer implements StaticAnalyzer {
  private final String image;
  private final Function<List<String>, CommandResult> docker;

  FathomSootAnalyzer(String image, Function<List<String>, CommandResult> docker) {
    this.image = image;
    this.docker = docker;
  }

  FathomSootAnalyzer(String image) {
    this(image, args -> CommandRunner.run(args, null));
  }

  @Override
  public void analyze(
      Path before, Path after, Path output, String mainClass, int targetJava, int timeout)
      throws IOException {
    Path scratch = Files.createTempDirectory("cgsense-soot-");
    try {
      Files.createDirectory(scratch.resolve("cfa0"));
      try (var script = FathomSootAnalyzer.class.getResourceAsStream("run-fathom-pair.py")) {
        if (script == null) {
          throw new IOException("Missing bundled Fathom pair runner.");
        }
        Files.copy(script, scratch.resolve("run-fathom-pair.py"));
      }
      CommandResult result =
          docker.apply(
              List.of(
                  "docker",
                  "run",
                  "--rm",
                  "--entrypoint",
                  "python3",
                  "--volume",
                  FileUtil.abs(before) + ":/input/before:ro",
                  "--volume",
                  FileUtil.abs(after) + ":/input/after:ro",
                  "--volume",
                  scratch + ":/output",
                  image,
                  "/output/run-fathom-pair.py",
                  mainClass,
                  Integer.toString(targetJava),
                  Integer.toString(timeout)));
      Files.writeString(output.resolve("soot.log"), result.output() + "\n");
      List<String> failures = new ArrayList<>();
      for (String side : List.of("before", "after")) {
        Path raw = scratch.resolve("cfa0").resolve(side + ".json");
        if (!Files.isRegularFile(raw) || !Files.exists(scratch.resolve(side + ".complete"))) {
          failures.add(side + " graph missing or incomplete");
          continue;
        }
        Path sideOutput = Files.createDirectories(output.resolve(side));
        Files.copy(raw, sideOutput.resolve("soot.raw.json"), StandardCopyOption.REPLACE_EXISTING);
        try {
          Json.writePretty(
              sideOutput.resolve("static-callgraph.json"),
              Map.of(
                  "analyzer",
                  "fathom-soot",
                  "image",
                  image,
                  "config",
                  "cfa0",
                  "target_java",
                  targetJava,
                  "main_class",
                  mainClass,
                  "edges",
                  FathomGraph.read(raw)));
        } catch (IOException error) {
          failures.add(side + " graph: " + error.getMessage());
        }
      }
      if (!result.ok() || !failures.isEmpty()) {
        throw new IOException(
            "Fathom Soot failed (exit "
                + result.exitCode()
                + "): "
                + String.join(", ", failures)
                + ". See "
                + output.resolve("soot.log"));
      }
    } finally {
      FileUtil.deleteRecursively(scratch);
    }
  }
}
