package cgsense.staticanalysis;

import java.io.IOException;
import java.nio.file.Path;

/**
 * A backend for an already compiled pair. Each input directory contains app.jar and dependencies/.
 */
public interface StaticAnalyzer {
  void analyze(Path before, Path after, Path output, String mainClass, int targetJava, int timeout)
      throws IOException;
}
