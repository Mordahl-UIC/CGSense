package cgsense.staticanalysis;

import cgsense.repo.Checkout;
import cgsense.staticanalysis.StaticInput.UnsupportedInput;
import cgsense.tester.driver.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Runs static analysis for the pipeline or two previously exported inputs. */
public final class StaticAnalysisStage {
  public enum Outcome {
    SUCCESS,
    UNSUPPORTED,
    FAILED
  }

  private final StaticAnalysisOptions options;
  private final Function<String, StaticAnalyzer> analyzerFactory;

  public StaticAnalysisStage(StaticAnalysisOptions options) {
    this(options, FathomSootAnalyzer::new);
  }

  public StaticAnalysisStage(
      StaticAnalysisOptions options, Function<String, StaticAnalyzer> analyzerFactory) {
    this.options = options;
    this.analyzerFactory = analyzerFactory;
  }

  /** Only called with checkouts from an accepted pair, after both builds have been requested. */
  public Outcome run(Checkout before, Checkout after, Path work, Path output, int jdk) {
    return execute(
        output,
        jdk,
        image -> {
          Path beforeInput = work.resolve("before");
          Path afterInput = work.resolve("after");
          before.exportStaticInput(beforeInput);
          after.exportStaticInput(afterInput);
          runAnalyzer(image, beforeInput, afterInput, output, jdk);
        });
  }

  public void analyze(Path before, Path after, Path output, int jdk) throws IOException {
    if (execute(output, jdk, image -> runAnalyzer(image, before, after, output, jdk))
        != Outcome.SUCCESS) {
      throw new IOException("Static pair analysis did not complete. See " + output);
    }
  }

  private void runAnalyzer(String image, Path before, Path after, Path output, int jdk)
      throws IOException {
    StaticInput.validate(before, options.mainClass(), jdk);
    StaticInput.validate(after, options.mainClass(), jdk);
    StaticAnalyzer analyzer = analyzerFactory.apply(image);
    analyzer.analyze(before, after, output, options.mainClass(), jdk, options.timeout());
  }

  @FunctionalInterface
  private interface Analysis {
    void run(String image) throws IOException;
  }

  private Outcome execute(Path output, int jdk, Analysis analysis) {
    String image = options.images().get(jdk);
    try {
      Files.createDirectories(output);
      for (String side : List.of("before", "after")) {
        Files.deleteIfExists(output.resolve(side).resolve("soot.raw.json"));
        Files.deleteIfExists(output.resolve(side).resolve("static-callgraph.json"));
        Files.deleteIfExists(output.resolve(side).resolve("entrypoints.json"));
        Files.deleteIfExists(output.resolve(side).resolve("supplemental-dependencies.json"));
      }
      Files.deleteIfExists(output.resolve("soot.log"));
      Files.deleteIfExists(output.resolve("diff.json"));
      writeStatus(output, jdk, "running", "");
      if (image == null) {
        throw new UnsupportedInput("No configured Fathom Soot runner for Java " + jdk);
      }
      analysis.run(image);
      writeStatus(output, jdk, "success", "");
      return Outcome.SUCCESS;
    } catch (IOException | RuntimeException error) {
      boolean unsupported = error instanceof UnsupportedInput;
      String status = unsupported ? "unsupported" : "failed";
      String reason = error.getMessage() == null ? error.toString() : error.getMessage();
      try {
        writeStatus(output, jdk, status, reason);
      } catch (IOException writeError) {
        System.err.println("Could not write static analysis status: " + writeError.getMessage());
      }
      System.err.println("Static analysis " + status + " for " + output + ": " + reason);
      return unsupported ? Outcome.UNSUPPORTED : Outcome.FAILED;
    }
  }

  private void writeStatus(Path output, int jdk, String status, String reason) throws IOException {
    Json.writePretty(
        output.resolve("analysis.json"),
        Map.of(
            "status",
            status,
            "reason",
            reason,
            "target_java",
            jdk,
            "image",
            options.images().getOrDefault(jdk, ""),
            "main_class",
            options.mainClass(),
            "config",
            StaticAnalysisOptions.TEST_ENTRY_POINTS.equals(options.mainClass()) ? "cha" : "cfa0"));
  }
}
