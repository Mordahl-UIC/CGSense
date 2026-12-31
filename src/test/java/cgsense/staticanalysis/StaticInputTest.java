package cgsense.staticanalysis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class StaticInputTest {
  @TempDir Path root;

  @Test
  void rejectsMissingMainClass() throws IOException {
    writeJar(root.resolve("app.jar"), "demo/Other", Opcodes.V1_8);

    IOException error =
        assertThrows(IOException.class, () -> StaticInput.validate(root, "demo.Main", 8));

    assertTrue(error.getMessage().contains("Entry-point class demo.Main is missing"));
  }

  @Test
  void checksApplicationAndDependencyBytecodeBeforeStartingDocker() throws IOException {
    writeJar(root.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    assertDoesNotThrow(() -> StaticInput.validate(root, "demo.Main", 8));

    Path dependency = Files.createDirectory(root.resolve("dependencies")).resolve("library.jar");
    writeJar(dependency, "demo/Library", Opcodes.V17);
    var error =
        assertThrows(
            StaticInput.UnsupportedInput.class, () -> StaticInput.validate(root, "demo.Main", 8));
    assertTrue(error.getMessage().contains("library.jar!demo/Library.class"));
    assertDoesNotThrow(() -> StaticInput.validate(root, "demo.Main", 17));
  }

  @Test
  void validatesTheCompiledTestsAndTheirOwnDependencyClasspath() throws IOException {
    writeJar(root.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    var error =
        assertThrows(
            IOException.class,
            () -> StaticInput.validate(root, StaticAnalysisOptions.TEST_ENTRY_POINTS, 17));
    assertTrue(error.getMessage().contains("Missing compiled tests JAR"));

    writeJar(root.resolve("tests.jar"), "demo/MainTest", Opcodes.V17);
    var testVersionError =
        assertThrows(
            StaticInput.UnsupportedInput.class,
            () -> StaticInput.validate(root, StaticAnalysisOptions.TEST_ENTRY_POINTS, 11));
    assertTrue(testVersionError.getMessage().contains("tests.jar!demo/MainTest.class"));

    Path runtime = Files.createDirectory(root.resolve("dependencies"));
    writeJar(runtime.resolve("runtime.jar"), "demo/Runtime", Opcodes.V21);
    Path test = Files.createDirectory(root.resolve("test-dependencies"));
    writeJar(test.resolve("test.jar"), "demo/TestLibrary", Opcodes.V17);
    assertDoesNotThrow(
        () -> StaticInput.validate(root, StaticAnalysisOptions.TEST_ENTRY_POINTS, 17));
    assertThrows(
        StaticInput.UnsupportedInput.class, () -> StaticInput.validate(root, "demo.Main", 17));
    writeJar(test.resolve("test.jar"), "demo/TestLibrary", Opcodes.V21);
    assertThrows(
        StaticInput.UnsupportedInput.class,
        () -> StaticInput.validate(root, StaticAnalysisOptions.TEST_ENTRY_POINTS, 17));
  }

  @Test
  void reportsAnUnsupportedRunnerWithoutRequiringAnyDockerInputs() throws IOException {
    var stage =
        new StaticAnalysisStage(new StaticAnalysisOptions("demo.Main", Map.of(8, "soot"), 60));
    assertThrows(IOException.class, () -> stage.analyze(root, root, root.resolve("output"), 17));
    String status = Files.readString(root.resolve("output/analysis.json"));
    assertTrue(status.contains("unsupported"));
    assertTrue(status.contains("Java 17"));
  }

  @Test
  void sendsBothVerifiedInputsToTheSelectedBackend() throws IOException {
    Path before = Files.createDirectory(root.resolve("before"));
    Path after = Files.createDirectory(root.resolve("after"));
    Path output = root.resolve("output");
    writeJar(before.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    writeJar(after.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    List<String> selectedImages = new ArrayList<>();
    var stage =
        new StaticAnalysisStage(
            new StaticAnalysisOptions("demo.Main", Map.of(8, "verified-soot"), 60),
            image -> {
              selectedImages.add(image);
              return (left, right, destination, entry, jdk, timeout) -> {
                assertEquals(before, left);
                assertEquals(after, right);
                assertEquals(output, destination);
                assertEquals("demo.Main", entry);
                assertEquals(8, jdk);
                assertEquals(60, timeout);
              };
            });

    stage.analyze(before, after, output, 8);

    assertEquals(List.of("verified-soot"), selectedImages);
    assertTrue(Files.readString(output.resolve("analysis.json")).contains("success"));
  }

  @Test
  void writesFailedStatusWhenAnalyzerThrows() throws IOException {
    Path before = Files.createDirectory(root.resolve("before"));
    Path after = Files.createDirectory(root.resolve("after"));
    Path output = root.resolve("output");
    writeJar(before.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    writeJar(after.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    var stage =
        new StaticAnalysisStage(
            new StaticAnalysisOptions("demo.Main", Map.of(8, "soot"), 60),
            ignored ->
                (left, right, destination, entry, jdk, timeout) -> {
                  throw new IOException("analyzer exploded");
                });

    assertThrows(IOException.class, () -> stage.analyze(before, after, output, 8));

    String status = Files.readString(output.resolve("analysis.json"));
    assertTrue(status.contains("\"status\" : \"failed\""));
    assertTrue(status.contains("analyzer exploded"));
  }

  @Test
  void removesStaleOutputsBeforeAnalysis() throws IOException {
    Path before = Files.createDirectory(root.resolve("before"));
    Path after = Files.createDirectory(root.resolve("after"));
    Path output = Files.createDirectory(root.resolve("output"));
    writeJar(before.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    writeJar(after.resolve("app.jar"), "demo/Main", Opcodes.V1_8);
    for (String side : List.of("before", "after")) {
      Path sideOutput = Files.createDirectory(output.resolve(side));
      Files.writeString(sideOutput.resolve("soot.raw.json"), "stale");
      Files.writeString(sideOutput.resolve("static-callgraph.json"), "stale");
    }
    Files.writeString(output.resolve("soot.log"), "stale");
    var stage =
        new StaticAnalysisStage(
            new StaticAnalysisOptions("demo.Main", Map.of(8, "soot"), 60),
            ignored ->
                (left, right, destination, entry, jdk, timeout) -> {
                  for (String side : List.of("before", "after")) {
                    assertTrue(Files.notExists(destination.resolve(side).resolve("soot.raw.json")));
                    assertTrue(
                        Files.notExists(
                            destination.resolve(side).resolve("static-callgraph.json")));
                  }
                  assertTrue(Files.notExists(destination.resolve("soot.log")));
                });

    stage.analyze(before, after, output, 8);
  }

  @Test
  void normalizesConstructorsAndJvmParameterTypes() throws IOException {
    assertEquals(
        "demo.Main$Inner#<init>(I[[Ljava/lang/String;)V",
        FathomGraph.methodId("<demo.Main$Inner: void <init>(int,java.lang.String[][])>"));
  }

  @Test
  void handlesPrimitiveObjectAndArrayDescriptors() throws IOException {
    assertEquals(
        "demo.Types#convert(IZLjava/lang/Object;[I)[[Ljava/lang/String;",
        FathomGraph.methodId(
            "<demo.Types: java.lang.String[][] convert(int,boolean,java.lang.Object,int[])>"));
  }

  private void writeJar(Path path, String type, int version) throws IOException {
    var writer = new ClassWriter(0);
    writer.visit(version, Opcodes.ACC_PUBLIC, type, null, "java/lang/Object", null);
    writer.visitEnd();
    try (var jar = new JarOutputStream(Files.newOutputStream(path))) {
      jar.putNextEntry(new JarEntry(type + ".class"));
      jar.write(writer.toByteArray());
      jar.closeEntry();
    }
  }
}
