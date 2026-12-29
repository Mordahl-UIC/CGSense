package cgsense.staticanalysis;

import cgsense.tester.driver.RunOptions;
import cgsense.tester.driver.UsageException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.Options;

/** Entry point and configured Fathom runner images, keyed by analysis JDK. */
public record StaticAnalysisOptions(String mainClass, Map<Integer, String> images, int timeout) {
  public static final String TEST_ENTRY_POINTS = "@test-entrypoints";
  private static final Map<Integer, String> DEFAULT_IMAGES = readRunnerCatalog();

  public static Options addTo(Options options) {
    return options
        .addOption(RunOptions.value("static-main-class", "class", "entry point for static graphs"))
        .addOption(
            new org.apache.commons.cli.Option(
                null,
                "static-test-entrypoints",
                false,
                "analyze from shared compiled test methods and fixtures"))
        .addOption(
            RunOptions.value("soot-runner", "java=image", "verified runner image (repeatable)"))
        .addOption(
            RunOptions.value(
                "soot-timeout", "seconds", "timeout for each Soot run (default 7200)"));
  }

  public static StaticAnalysisOptions from(CommandLine command) {
    String main = command.getOptionValue("static-main-class");
    if (command.hasOption("static-test-entrypoints")) {
      if (main != null) {
        throw new UsageException("Choose either --static-main-class or --static-test-entrypoints.");
      }
      main = TEST_ENTRY_POINTS;
    }
    if (main == null) {
      if (command.hasOption("soot-runner") || command.hasOption("soot-timeout")) {
        throw new UsageException(
            "Soot options require --static-main-class or --static-test-entrypoints.");
      }
      return null;
    }
    if (main.isBlank() || main.startsWith("-") || main.contains("/") || main.contains("\\")) {
      throw new UsageException("--static-main-class must be a Java binary class name.");
    }
    int timeout = RunOptions.intValue(command, "soot-timeout", 7200);
    if (timeout <= 0) {
      throw new UsageException("--soot-timeout must be positive.");
    }
    Map<Integer, String> images = new HashMap<>();
    for (String value : RunOptions.values(command, "soot-runner")) {
      String[] parts = value.split("=", 2);
      int javaVersion;
      try {
        javaVersion = Integer.parseInt(parts[0]);
      } catch (NumberFormatException error) {
        throw new UsageException("Expected --soot-runner java=image: " + value);
      }
      if (javaVersion < 8 || parts.length != 2 || parts[1].isBlank() || parts[1].startsWith("-")) {
        throw new UsageException("Expected --soot-runner java=image: " + value);
      }
      if (images.putIfAbsent(javaVersion, parts[1]) != null) {
        throw new UsageException("More than one Soot runner for Java " + javaVersion);
      }
    }
    DEFAULT_IMAGES.forEach(images::putIfAbsent);
    return new StaticAnalysisOptions(main, Map.copyOf(images), timeout);
  }

  private static Map<Integer, String> readRunnerCatalog() {
    var catalog = new Properties();
    try (var input = StaticAnalysisOptions.class.getResourceAsStream("soot-runners.properties")) {
      if (input == null) {
        throw new IllegalStateException("Missing bundled Soot runner catalog.");
      }
      catalog.load(input);
    } catch (IOException error) {
      throw new IllegalStateException("Could not read the Soot runner catalog.", error);
    }
    Map<Integer, String> images = new HashMap<>();
    for (String version : catalog.stringPropertyNames()) {
      images.put(Integer.parseInt(version), catalog.getProperty(version));
    }
    return Map.copyOf(images);
  }
}
