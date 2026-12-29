package cgsense.staticanalysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cgsense.tester.driver.UsageException;
import java.util.Map;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.Options;
import org.apache.commons.cli.ParseException;
import org.junit.jupiter.api.Test;

class StaticAnalysisOptionsTest {
  @Test
  void enablesIndependentTestEntryPoints() throws ParseException {
    assertEquals(
        StaticAnalysisOptions.TEST_ENTRY_POINTS, parse("--static-test-entrypoints").mainClass());
    assertThrows(
        UsageException.class,
        () -> parse("--static-test-entrypoints", "--static-main-class", "demo.Main"));
  }

  @Test
  void loadsVerifiedImagesWithoutRunnerFlags() throws ParseException {
    var options = parse("--static-main-class", "demo.Main");
    assertEquals(
        Map.of(
            8, "fathom-soot",
            11, "cgsense-soot:4.7.1-java11",
            17, "cgsense-soot:4.7.1-java17",
            21, "cgsense-soot:4.7.1-java21",
            25, "cgsense-soot:4.7.1-java25",
            26, "cgsense-soot:4.7.1-java26"),
        options.images());
  }

  @Test
  void explicitRunnerOverridesOnlyItsCatalogEntry() throws ParseException {
    var options =
        parse(
            "--static-main-class",
            "demo.Main",
            "--soot-runner",
            "17=my-test-image",
            "--soot-runner",
            "22=my-other-image");
    assertEquals("my-test-image", options.images().get(17));
    assertEquals("my-other-image", options.images().get(22));
    assertEquals("fathom-soot", options.images().get(8));
  }

  @Test
  void rejectsConflictingRunnerFlagsForOneVersion() {
    assertThrows(
        UsageException.class,
        () ->
            parse(
                "--static-main-class",
                "demo.Main",
                "--soot-runner",
                "17=first",
                "--soot-runner",
                "17=second"));
  }

  private static StaticAnalysisOptions parse(String... args) throws ParseException {
    return StaticAnalysisOptions.from(
        new DefaultParser().parse(StaticAnalysisOptions.addTo(new Options()), args));
  }
}
