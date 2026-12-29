package cgsense.staticanalysis;

import cgsense.app.cmd.CliCommand;
import cgsense.tester.driver.RunOptions;
import cgsense.tester.driver.UsageException;
import java.io.IOException;
import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.Options;

/** Runs the static stage on two prebuilt exports for standalone use. */
public final class StaticCallGraphPairCommand implements CliCommand {
  @Override
  public String name() {
    return "static-callgraph-pair";
  }

  @Override
  public Options options() {
    return StaticAnalysisOptions.addTo(
        new Options()
            .addOption(RunOptions.required("before", "dir", "before export containing app.jar"))
            .addOption(RunOptions.required("after", "dir", "after export containing app.jar"))
            .addOption(
                RunOptions.required("target-java", "version", "JDK whose libraries Soot analyzes"))
            .addOption(RunOptions.required("output", "dir", "static call graph output directory")));
  }

  @Override
  public int run(CommandLine command) {
    var options = StaticAnalysisOptions.from(command);
    if (options == null) {
      throw new UsageException("--static-main-class or --static-test-entrypoints is required.");
    }
    int jdk = RunOptions.intValue(command, "target-java", 0);
    if (jdk < 8) {
      throw new UsageException("--target-java must be at least 8.");
    }
    try {
      new StaticAnalysisStage(options)
          .analyze(
              RunOptions.path(command, "before"),
              RunOptions.path(command, "after"),
              RunOptions.path(command, "output"),
              jdk);
      return 0;
    } catch (IOException error) {
      System.err.println(error.getMessage());
      return 1;
    }
  }
}
