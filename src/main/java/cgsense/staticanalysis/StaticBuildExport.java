package cgsense.staticanalysis;

import cgsense.exec.Container;
import cgsense.exec.Containers;
import cgsense.model.BuildTool;
import java.io.IOException;
import java.nio.file.Path;

/** Exports bytecode and its runtime classpath while the container checkout is still open. */
public final class StaticBuildExport {
  private StaticBuildExport() {}

  public static void copyFrom(Container box, String checkout, BuildTool tool, int jdk, Path host)
      throws IOException {
    var temporary = box.exec("mktemp", "-d", "/tmp/cgsense-static.XXXXXX");
    String staging = temporary.output().strip();
    if (!temporary.ok() || !staging.matches("/tmp/cgsense-static\\.[a-zA-Z0-9]+")) {
      throw new IOException("Could not create static export directory: " + temporary.output());
    }
    try {
      copyResource(box, staging, "export-static-input.sh");
      if (tool == BuildTool.GRADLE) {
        copyResource(box, staging, "static-classpath.gradle");
      }
      var result =
          box.exec(
              "bash",
              staging + "/export-static-input.sh",
              checkout,
              tool.name(),
              Containers.jdkHome(jdk),
              staging);
      if (!result.ok()) {
        throw new IOException(
            "Static build export failed for " + checkout + ": " + result.output());
      }
      box.copyOut(staging + "/bundle", host);
    } finally {
      box.exec("rm", "-rf", "--", staging);
    }
  }

  private static void copyResource(Container box, String staging, String name) throws IOException {
    try (var resource = StaticBuildExport.class.getResourceAsStream(name)) {
      if (resource == null) {
        throw new IOException("Missing bundled static build exporter: " + name);
      }
      box.write(staging + "/" + name, resource.readAllBytes());
    }
  }
}
