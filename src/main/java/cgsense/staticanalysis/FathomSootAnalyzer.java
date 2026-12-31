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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;

final class FathomSootAnalyzer implements StaticAnalyzer {
  private final String image;
  private final Function<List<String>, CommandResult> docker;
  private final SupplementalDependencies supplemental;

  FathomSootAnalyzer(String image, Function<List<String>, CommandResult> docker) {
    this(image, docker, SupplementalDependencies.shared());
  }

  FathomSootAnalyzer(
      String image,
      Function<List<String>, CommandResult> docker,
      SupplementalDependencies supplemental) {
    this.image = image;
    this.docker = docker;
    this.supplemental = supplemental;
  }

  FathomSootAnalyzer(String image) {
    this(image, args -> CommandRunner.run(args, null));
  }

  @Override
  public void analyze(
      Path before, Path after, Path output, String mainClass, int targetJava, int timeout)
      throws IOException {
    Files.deleteIfExists(output.resolve("diff.json"));
    Path scratch = Files.createTempDirectory("cgsense-soot-");
    try {
      Files.createDirectory(scratch.resolve("cfa0"));
      if (StaticAnalysisOptions.TEST_ENTRY_POINTS.equals(mainClass)) {
        var selection = TestEntryPoints.select(before, after);
        for (String side : List.of("before", "after")) {
          boolean isBefore = side.equals("before");
          var discovered = isBefore ? selection.beforeTests() : selection.afterTests();
          var fixtures = isBefore ? selection.beforeFixtures() : selection.afterFixtures();
          var excludedTests = new TreeSet<>(discovered);
          excludedTests.removeAll(selection.sharedTests());
          var excludedFixtures = new TreeSet<>(fixtures);
          excludedFixtures.removeAll(selection.sharedFixtures());
          Path sideOutput = Files.createDirectories(output.resolve(side));
          Json.writePretty(
              sideOutput.resolve("entrypoints.json"),
              Map.of(
                  "entries",
                  selection.entries(),
                  "discovered",
                  discovered,
                  "test_roots",
                  selection.sharedTests().size(),
                  "shared_tests",
                  selection.sharedTests(),
                  "shared_fixtures",
                  selection.sharedFixtures(),
                  "discovered_fixtures",
                  fixtures,
                  "excluded_tests",
                  excludedTests,
                  "excluded_fixtures",
                  excludedFixtures));
          Files.write(scratch.resolve(side + ".entries"), selection.entries());
        }
        if (selection.sharedTests().isEmpty()) {
          throw new IOException("No shared test methods available in both revisions");
        }
        try (var runner = FathomSootAnalyzer.class.getResourceAsStream("TestRootRunner.java")) {
          if (runner == null) {
            throw new IOException("Missing bundled Soot test-root runner.");
          }
          Files.copy(runner, scratch.resolve("TestRootRunner.java"));
        }
      }
      try (var script = FathomSootAnalyzer.class.getResourceAsStream("run-fathom-pair.py")) {
        if (script == null) {
          throw new IOException("Missing bundled Fathom pair runner.");
        }
        Files.copy(script, scratch.resolve("run-fathom-pair.py"));
      }
      boolean testRoots = StaticAnalysisOptions.TEST_ENTRY_POINTS.equals(mainClass);
      var sessions = new java.util.LinkedHashMap<String, SupplementalDependencies.Session>();
      for (String side : List.of("before", "after")) {
        sessions.put(
            side,
            supplemental.session(
                side.equals("before") ? before : after,
                scratch.resolve("supplemental").resolve(side),
                testRoots,
                targetJava));
      }
      List<String> command =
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
              Integer.toString(timeout));
      CommandResult result = docker.apply(command);
      StringBuilder log = new StringBuilder(result.output()).append('\n');
      // Every retry must resolve a new missing class; completed sides are skipped by the runner.
      for (int retry = 0; retry < 4 && !result.ok(); retry++) {
        boolean progress = false;
        for (var entry : sessions.entrySet()) {
          Path missing = scratch.resolve(entry.getKey() + ".missing");
          if (!Files.isRegularFile(missing)
              || Files.exists(scratch.resolve(entry.getKey() + ".complete"))) continue;
          for (String name : Files.readAllLines(missing)) {
            try {
              if (entry.getValue().resolve(name)) {
                progress = true;
                log.append("Resolved missing class ")
                    .append(name)
                    .append(" for ")
                    .append(entry.getKey())
                    .append('\n');
              } else {
                log.append("Unresolved missing class ").append(name).append('\n');
              }
            } catch (IOException | RuntimeException error) {
              log.append("Supplemental resolution failed for ")
                  .append(name)
                  .append(": ")
                  .append(error.getMessage())
                  .append('\n');
            }
          }
        }
        if (!progress) break;
        result = docker.apply(command);
        log.append("Retry ").append(retry + 1).append('\n').append(result.output()).append('\n');
      }
      Files.writeString(output.resolve("soot.log"), log.toString());
      for (var entry : sessions.entrySet()) {
        Path sideOutput = Files.createDirectories(output.resolve(entry.getKey()));
        entry.getValue().report(sideOutput.resolve("supplemental-dependencies.json"));
      }
      List<String> failures = new ArrayList<>();
      Map<String, List<FathomGraph.Edge>> graphs = new LinkedHashMap<>();
      for (String side : List.of("before", "after")) {
        Path raw = scratch.resolve("cfa0").resolve(side + ".json");
        if (!Files.isRegularFile(raw) || !Files.exists(scratch.resolve(side + ".complete"))) {
          failures.add(side + " graph missing or incomplete");
          continue;
        }
        Path sideOutput = Files.createDirectories(output.resolve(side));
        Files.copy(raw, sideOutput.resolve("soot.raw.json"), StandardCopyOption.REPLACE_EXISTING);
        try {
          List<FathomGraph.Edge> edges = FathomGraph.read(raw);
          Json.writePretty(
              sideOutput.resolve("static-callgraph.json"),
              Map.of(
                  "analyzer",
                  "fathom-soot",
                  "image",
                  image,
                  "config",
                  StaticAnalysisOptions.TEST_ENTRY_POINTS.equals(mainClass) ? "cha" : "cfa0",
                  "target_java",
                  targetJava,
                  "main_class",
                  mainClass,
                  "edges",
                  edges));
          graphs.put(side, edges);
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
      StaticCallGraphDiff.write(output, graphs.get("before"), graphs.get("after"));
    } finally {
      FileUtil.deleteRecursively(scratch);
    }
  }
}
