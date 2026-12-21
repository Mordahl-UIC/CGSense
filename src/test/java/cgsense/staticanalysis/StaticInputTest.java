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
  void normalizesConstructorsAndJvmParameterTypes() throws IOException {
    assertEquals(
        "demo.Main$Inner#<init>(I[[Ljava/lang/String;)V",
        FathomGraph.methodId("<demo.Main$Inner: void <init>(int,java.lang.String[][])>"));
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
