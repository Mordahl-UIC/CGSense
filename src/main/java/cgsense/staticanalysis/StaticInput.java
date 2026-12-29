package cgsense.staticanalysis;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

final class StaticInput {
  private StaticInput() {}

  static void validate(Path directory, String mainClass, int javaVersion) throws IOException {
    Path app = directory.resolve("app.jar");
    if (!Files.isRegularFile(app)) {
      throw new IOException("Missing application JAR: " + app);
    }
    List<Path> classpath = new ArrayList<>();
    classpath.add(app);
    boolean testRoots = StaticAnalysisOptions.TEST_ENTRY_POINTS.equals(mainClass);
    Path testDependencies = directory.resolve("test-dependencies");
    if (testRoots) {
      Path tests = directory.resolve("tests.jar");
      if (!Files.isRegularFile(tests)) {
        throw new IOException("Missing compiled tests JAR: " + tests);
      }
      classpath.add(tests);
    }
    Path dependencies =
        testRoots && Files.isDirectory(testDependencies)
            ? testDependencies
            : directory.resolve("dependencies");
    if (Files.isDirectory(dependencies)) {
      try (var files = Files.list(dependencies)) {
        files
            .filter(path -> path.getFileName().toString().endsWith(".jar"))
            .sorted()
            .forEach(classpath::add);
      }
    }
    try (var jar =
        new JarFile(
            app.toFile(), false, ZipFile.OPEN_READ, Runtime.Version.parse("" + javaVersion))) {
      if (!testRoots && jar.getJarEntry(mainClass.replace('.', '/') + ".class") == null) {
        throw new IOException("Entry-point class " + mainClass + " is missing from " + app);
      }
    }
    for (Path path : classpath) {
      checkClasses(path, javaVersion);
    }
  }

  static void checkClasses(Path path, int javaVersion) throws IOException {
    try (var jar =
        new JarFile(
            path.toFile(), false, ZipFile.OPEN_READ, Runtime.Version.parse("" + javaVersion))) {
      for (var entry : jar.versionedStream().filter(e -> e.getName().endsWith(".class")).toList()) {
        try (var input = new DataInputStream(jar.getInputStream(entry))) {
          if (input.readInt() != 0xCAFEBABE) {
            throw new IOException("Invalid class file: " + path + "!" + entry.getName());
          }
          int minor = input.readUnsignedShort();
          int major = input.readUnsignedShort();
          if (major > javaVersion + 44 || minor == 65535) {
            throw new UnsupportedInput(
                "Java "
                    + javaVersion
                    + " runner cannot analyze class version "
                    + major
                    + "."
                    + minor
                    + " in "
                    + path
                    + "!"
                    + entry.getName());
          }
        }
      }
    }
  }

  static final class UnsupportedInput extends IOException {
    UnsupportedInput(String message) {
      super(message);
    }
  }
}
