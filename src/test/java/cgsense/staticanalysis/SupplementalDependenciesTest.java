package cgsense.staticanalysis;

import static org.junit.jupiter.api.Assertions.*;

import cgsense.exec.CommandResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class SupplementalDependenciesTest {
  private static final SupplementalDependencies.Artifact OWNER =
      SupplementalDependencies.Artifact.parse("example:library:1");
  private static final SupplementalDependencies.Artifact EXTRA =
      SupplementalDependencies.Artifact.parse("example:annotations:2");

  @Test
  void retriesMissingClassAndReusesVerifiedArtifact(@TempDir Path root) throws Exception {
    Path bundle = Files.createDirectory(root.resolve("bundle"));
    Path deps = Files.createDirectory(bundle.resolve("dependencies"));
    writeJar(deps.resolve("00001.jar"), "demo/Library", "Ldemo/Missing;");
    Files.writeString(
        bundle.resolve("dependency-coordinates.tsv"),
        "dependencies/00001.jar\texample:library:1\n");
    Path annotation = root.resolve("annotations.jar");
    writeJar(annotation, "demo/Missing", null);
    AtomicInteger lookups = new AtomicInteger();
    var resolver =
        new SupplementalDependencies(
            new SupplementalDependencies.Catalog() {
              public List<SupplementalDependencies.Declared> declarations(
                  SupplementalDependencies.Artifact owner) {
                assertEquals(OWNER, owner);
                lookups.incrementAndGet();
                return List.of(new SupplementalDependencies.Declared(EXTRA, "provided"));
              }

              public Path jar(SupplementalDependencies.Artifact artifact) {
                assertEquals(EXTRA, artifact);
                return annotation;
              }
            });
    AtomicInteger calls = new AtomicInteger();
    var analyzer =
        new FathomSootAnalyzer(
            "soot",
            command -> {
              String mount =
                  command.stream()
                      .filter(arg -> arg.endsWith(":/output"))
                      .findFirst()
                      .orElseThrow();
              Path scratch = Path.of(mount.substring(0, mount.length() - ":/output".length()));
              try {
                int attempt = calls.incrementAndGet();
                if (attempt == 1) {
                  Files.writeString(scratch.resolve("cfa0/before.json"), "{}");
                  Files.createFile(scratch.resolve("before.complete"));
                  Files.writeString(scratch.resolve("after.missing"), "demo.Missing\n");
                  return new CommandResult(command, 1, 0, "missing annotation");
                }
                assertTrue(Files.isRegularFile(scratch.resolve("supplemental/after/00001.jar")));
                if (attempt > 2)
                  assertTrue(Files.isRegularFile(scratch.resolve("supplemental/before/00001.jar")));
                for (String side : List.of("before", "after")) {
                  Files.writeString(scratch.resolve("cfa0/" + side + ".json"), "{}");
                  if (!Files.exists(scratch.resolve(side + ".complete")))
                    Files.createFile(scratch.resolve(side + ".complete"));
                }
                return new CommandResult(command, 0, 0, "complete");
              } catch (Exception error) {
                throw new RuntimeException(error);
              }
            },
            resolver);
    Path first = Files.createDirectory(root.resolve("first"));
    analyzer.analyze(bundle, bundle, first, "demo.Main", 17, 60);
    assertEquals(2, calls.get());
    assertTrue(
        Files.readString(first.resolve("after/supplemental-dependencies.json"))
            .contains(EXTRA.id()));
    Path second = Files.createDirectory(root.resolve("second"));
    analyzer.analyze(bundle, bundle, second, "demo.Main", 17, 60);
    assertEquals(3, calls.get());
    assertEquals(1, lookups.get());
  }

  @Test
  void ignoresUndeclaredAndNonMatchingArtifacts(@TempDir Path root) throws Exception {
    Path bundle = Files.createDirectory(root.resolve("bundle"));
    Path deps = Files.createDirectory(bundle.resolve("dependencies"));
    writeJar(deps.resolve("00001.jar"), "demo/Library", "Ldemo/Missing;");
    Files.writeString(
        bundle.resolve("dependency-coordinates.tsv"),
        "dependencies/00001.jar\texample:library:1\n");
    Path unrelated = root.resolve("unrelated.jar");
    writeJar(unrelated, "demo/Other", null);
    var resolver =
        new SupplementalDependencies(
            new SupplementalDependencies.Catalog() {
              public List<SupplementalDependencies.Declared> declarations(
                  SupplementalDependencies.Artifact owner) {
                return List.of(new SupplementalDependencies.Declared(EXTRA, "provided"));
              }

              public Path jar(SupplementalDependencies.Artifact artifact) {
                return unrelated;
              }
            });
    var session = resolver.session(bundle, root.resolve("supplemental"), false, 17);
    assertFalse(session.resolve("demo.Missing"));
    assertFalse(session.resolve("demo.Unreferenced"));
    assertFalse(Files.exists(root.resolve("supplemental")));
  }

  @Test
  void parsesOnlyProvidedAndOptionalProjectDependencies(@TempDir Path root) throws Exception {
    Path pom = root.resolve("effective.xml");
    Files.writeString(
        pom,
        """
        <project><dependencies>
          <dependency><groupId>example</groupId><artifactId>annotations</artifactId><version>2</version><scope>provided</scope></dependency>
          <dependency><groupId>example</groupId><artifactId>optional</artifactId><version>1</version><optional>true</optional></dependency>
          <dependency><groupId>example</groupId><artifactId>normal</artifactId><version>1</version></dependency>
        </dependencies></project>
        """);
    assertEquals(
        List.of(
            new SupplementalDependencies.Declared(EXTRA, "provided"),
            new SupplementalDependencies.Declared(
                SupplementalDependencies.Artifact.parse("example:optional:1"), "optional")),
        SupplementalDependencies.parseDeclarations(pom));
  }

  private static void writeJar(Path path, String name, String annotation) throws Exception {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
    if (annotation != null) writer.visitAnnotation(annotation, false).visitEnd();
    writer.visitEnd();
    try (var jar = new JarOutputStream(Files.newOutputStream(path))) {
      jar.putNextEntry(new JarEntry(name + ".class"));
      jar.write(writer.toByteArray());
      jar.closeEntry();
    }
  }
}
