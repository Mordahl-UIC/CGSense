package cgsense.staticanalysis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class TestEntryPointsTest {
  private static final String JUNIT_TEST = "Lorg/junit/jupiter/api/Test;";
  private static final String BEFORE_EACH = "Lorg/junit/jupiter/api/BeforeEach;";
  private static final String AFTER_EACH = "Lorg/junit/jupiter/api/AfterEach;";

  @Test
  void excludesDisabledTestsAndClasses(@TempDir Path dir) throws Exception {
    ClassWriter tests = type("demo/Tests", "java/lang/Object");
    method(tests, "active", JUNIT_TEST);
    var disabled = tests.visitMethod(Opcodes.ACC_PUBLIC, "disabled", "()V", null, null);
    disabled.visitAnnotation(JUNIT_TEST, true).visitEnd();
    disabled.visitAnnotation("Lorg/junit/jupiter/api/Disabled;", true).visitEnd();
    disabled.visitEnd();
    var ng = tests.visitMethod(Opcodes.ACC_PUBLIC, "disabledNg", "()V", null, null);
    var annotation = ng.visitAnnotation("Lorg/testng/annotations/Test;", true);
    annotation.visit("enabled", false);
    annotation.visitEnd();
    ng.visitEnd();
    ClassWriter ignored = type("demo/Ignored", "java/lang/Object");
    ignored.visitAnnotation("Lorg/junit/Ignore;", true).visitEnd();
    method(ignored, "ignored", "Lorg/junit/Test;");
    method(ignored, "setup", BEFORE_EACH);
    writeJar(dir, Map.of("demo/Tests", tests, "demo/Ignored", ignored));
    var result = TestEntryPoints.select(dir, dir);
    assertEquals(Set.of("<demo.Tests: void active()>"), result.sharedTests());
    assertEquals(Set.of(), result.sharedFixtures());
  }

  @Test
  void discoversInheritedDependencyTestsAndComposedAnnotations(@TempDir Path dir) throws Exception {
    ClassWriter base = new ClassWriter(0);
    base.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
        "lib/Base",
        null,
        "java/lang/Object",
        null);
    method(base, "inherited", "Llib/CustomTest;");
    method(base, "setup", BEFORE_EACH);
    ClassWriter custom = annotation("lib/CustomTest", JUNIT_TEST);
    ClassWriter tests = type("demo/Tests", "lib/Base");
    method(tests, "setup", BEFORE_EACH);
    method(tests, "direct", "Llib/CustomTest;");
    writeJar(dir, Map.of("demo/Tests", tests));
    Path deps = Files.createDirectory(dir.resolve("test-dependencies"));
    writeJar(deps, Map.of("lib/Base", base, "lib/CustomTest", custom));
    var result = TestEntryPoints.select(dir, dir);
    assertEquals(
        Set.of("<lib.Base: void inherited()>", "<demo.Tests: void direct()>"),
        result.sharedTests());
    assertEquals(Set.of("<demo.Tests: void setup()>"), result.sharedFixtures());
  }

  @Test
  void includesNamedAndDefaultParameterizedProviders(@TempDir Path dir) throws Exception {
    ClassWriter tests = type("demo/Tests", "java/lang/Object");
    var parameterized = tests.visitMethod(Opcodes.ACC_PUBLIC, "parameterized", "(I)V", null, null);
    parameterized.visitAnnotation("Lorg/junit/jupiter/params/ParameterizedTest;", true).visitEnd();
    var source =
        parameterized.visitAnnotation("Lorg/junit/jupiter/params/provider/MethodSource;", true);
    var array = source.visitArray("value");
    array.visit(null, "inputs");
    array.visitEnd();
    source.visitEnd();
    parameterized.visitEnd();
    method(tests, "inputs", null);
    var defaultSource = tests.visitMethod(Opcodes.ACC_PUBLIC, "defaults", "(I)V", null, null);
    defaultSource.visitAnnotation("Lorg/junit/jupiter/params/ParameterizedTest;", true).visitEnd();
    defaultSource
        .visitAnnotation("Lorg/junit/jupiter/params/provider/MethodSource;", true)
        .visitEnd();
    defaultSource.visitEnd();
    var defaultProvider = tests.visitMethod(Opcodes.ACC_STATIC, "defaults", "()[I", null, null);
    defaultProvider.visitEnd();
    var ng = tests.visitMethod(Opcodes.ACC_PUBLIC, "ng", "(I)V", null, null);
    var ngAnnotation = ng.visitAnnotation("Lorg/testng/annotations/Test;", true);
    ngAnnotation.visit("dataProvider", "numbers");
    ngAnnotation.visitEnd();
    ng.visitEnd();
    var provider =
        tests.visitMethod(Opcodes.ACC_PUBLIC, "values", "()[[Ljava/lang/Object;", null, null);
    var providerAnnotation =
        provider.visitAnnotation("Lorg/testng/annotations/DataProvider;", true);
    providerAnnotation.visit("name", "numbers");
    providerAnnotation.visitEnd();
    provider.visitEnd();
    writeJar(dir, Map.of("demo/Tests", tests));
    var result = TestEntryPoints.select(dir, dir);
    assertEquals(
        Set.of(
            "<demo.Tests: void parameterized(int)>",
            "<demo.Tests: void ng(int)>",
            "<demo.Tests: void defaults(int)>"),
        result.sharedTests());
    assertEquals(
        Set.of(
            "<demo.Tests: void inputs()>",
            "<demo.Tests: java.lang.Object[][] values()>",
            "<demo.Tests: int[] defaults()>"),
        result.sharedFixtures());
  }

  @Test
  void selectsMatchingTestSignaturesWithoutResolvingTheirProductionCalls(@TempDir Path dir)
      throws Exception {
    Path before = Files.createDirectory(dir.resolve("before"));
    Path after = Files.createDirectory(dir.resolve("after"));
    for (Path revision : Set.of(before, after)) {
      ClassWriter tests = type("demo/Tests", "java/lang/Object");
      var test = tests.visitMethod(Opcodes.ACC_PUBLIC, "test", "()V", null, null);
      test.visitAnnotation(JUNIT_TEST, true).visitEnd();
      test.visitCode();
      // An unchanged source test may have different compiled targets after a production change.
      test.visitInsn(Opcodes.ACONST_NULL);
      test.visitMethodInsn(
          Opcodes.INVOKEINTERFACE,
          revision.equals(before) ? "demo/Api" : "demo/NewApi",
          "run",
          "()V",
          true);
      test.visitInsn(Opcodes.RETURN);
      test.visitMaxs(1, 1);
      test.visitEnd();
      method(tests, "helper", null);
      method(tests, revision.equals(before) ? "removedTest" : "addedTest", JUNIT_TEST);
      writeJar(revision, Map.of("demo/Tests", tests));
    }

    var result = TestEntryPoints.select(before, after);
    assertEquals(
        Set.of("<demo.Tests: void test()>", "<demo.Tests: void removedTest()>"),
        result.beforeTests());
    assertEquals(
        Set.of("<demo.Tests: void test()>", "<demo.Tests: void addedTest()>"), result.afterTests());
    assertEquals(Set.of("<demo.Tests: void test()>"), result.sharedTests());
    assertEquals(result.sharedTests(), result.entries());
  }

  @Test
  void includesOnlySharedFixturesForSelectedTestsAndTheirSuperclasses(@TempDir Path dir)
      throws Exception {
    Path before = Files.createDirectory(dir.resolve("before"));
    Path after = Files.createDirectory(dir.resolve("after"));
    for (Path revision : Set.of(before, after)) {
      ClassWriter base = type("demo/Base", "java/lang/Object");
      method(base, "setup", BEFORE_EACH);
      method(base, "cleanup", AFTER_EACH);
      constructor(base, "java/lang/Object");

      ClassWriter tests = type("demo/Tests", "demo/Base");
      method(tests, "test", JUNIT_TEST);
      constructor(tests, "demo/Base");
      initializer(tests);
      method(tests, revision.equals(before) ? "oldFixture" : "newFixture", BEFORE_EACH);
      method(tests, "helper", null);

      String unrelatedName = revision.equals(before) ? "demo/OldTests" : "demo/NewTests";
      ClassWriter unrelated = type(unrelatedName, "java/lang/Object");
      method(unrelated, "unrelatedTest", JUNIT_TEST);
      method(unrelated, "unrelatedFixture", BEFORE_EACH);
      constructor(unrelated, "java/lang/Object");

      writeJar(revision, Map.of("demo/Tests", tests, "demo/Base", base, unrelatedName, unrelated));
    }

    var result = TestEntryPoints.select(before, after);
    assertEquals(Set.of("<demo.Tests: void test()>"), result.sharedTests());
    assertEquals(
        Set.of(
            "<demo.Base: void <init>()>",
            "<demo.Base: void setup()>",
            "<demo.Base: void cleanup()>",
            "<demo.Tests: void <init>()>",
            "<demo.Tests: void <clinit>()>"),
        result.sharedFixtures());
    var beforeFixtures = new HashSet<>(result.sharedFixtures());
    beforeFixtures.add("<demo.Tests: void oldFixture()>");
    assertEquals(beforeFixtures, result.beforeFixtures());
    var afterFixtures = new HashSet<>(result.sharedFixtures());
    afterFixtures.add("<demo.Tests: void newFixture()>");
    assertEquals(afterFixtures, result.afterFixtures());
    var roots = new HashSet<>(result.sharedFixtures());
    roots.addAll(result.sharedTests());
    assertEquals(roots, result.entries());
  }

  @Test
  void includesFixturesOfSubclassesInheritingSharedTest(@TempDir Path dir) throws Exception {
    ClassWriter base = type("demo/BaseTests", "java/lang/Object");
    method(base, "test", JUNIT_TEST);
    ClassWriter derived = type("demo/DerivedTests", "demo/BaseTests");
    method(derived, "setup", BEFORE_EACH);
    ClassWriter overriding = type("demo/OverrideTests", "demo/BaseTests");
    method(overriding, "test", null);
    method(overriding, "setup", BEFORE_EACH);
    writeJar(
        dir,
        Map.of(
            "demo/BaseTests", base,
            "demo/DerivedTests", derived,
            "demo/OverrideTests", overriding));

    var result = TestEntryPoints.select(dir, dir);
    assertEquals(Set.of("<demo.BaseTests: void test()>"), result.sharedTests());
    assertEquals(Set.of("<demo.DerivedTests: void setup()>"), result.sharedFixtures());
  }

  @Test
  void recognizesJunit3AndClassLevelTestNgTests(@TempDir Path dir) throws Exception {
    ClassWriter legacy = type("demo/LegacyTests", "junit/framework/TestCase");
    method(legacy, "testLegacy", null);
    method(legacy, "setUp", null);
    method(legacy, "tearDown", null);
    method(legacy, "helper", null);

    ClassWriter testNg = type("demo/TestNgTests", "java/lang/Object");
    testNg.visitAnnotation("Lorg/testng/annotations/Test;", true).visitEnd();
    method(testNg, "runTest", null);
    method(testNg, "setup", "Lorg/testng/annotations/BeforeMethod;");
    writeJar(dir, Map.of("demo/LegacyTests", legacy, "demo/TestNgTests", testNg));

    var result = TestEntryPoints.select(dir, dir);
    assertEquals(
        Set.of("<demo.LegacyTests: void testLegacy()>", "<demo.TestNgTests: void runTest()>"),
        result.sharedTests());
    assertEquals(
        Set.of(
            "<demo.LegacyTests: void setUp()>",
            "<demo.LegacyTests: void tearDown()>",
            "<demo.TestNgTests: void setup()>"),
        result.sharedFixtures());
  }

  @Test
  void recognizesComposedTestAndFixtureAnnotationsFromTestClasses(@TempDir Path dir)
      throws Exception {
    ClassWriter testAnnotation = annotation("demo/MyTest", JUNIT_TEST);
    ClassWriter setupAnnotation = annotation("demo/MySetup", BEFORE_EACH);
    ClassWriter tests = type("demo/Tests", "java/lang/Object");
    method(tests, "test", "Ldemo/MyTest;");
    method(tests, "setup", "Ldemo/MySetup;");
    writeJar(
        dir,
        Map.of(
            "demo/Tests", tests, "demo/MyTest", testAnnotation, "demo/MySetup", setupAnnotation));

    var result = TestEntryPoints.select(dir, dir);
    assertEquals(Set.of("<demo.Tests: void test()>"), result.sharedTests());
    assertEquals(Set.of("<demo.Tests: void setup()>"), result.sharedFixtures());
  }

  private static ClassWriter type(String name, String parent) {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, parent, null);
    return writer;
  }

  private static ClassWriter annotation(String name, String metaAnnotation) {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_ANNOTATION,
        name,
        null,
        "java/lang/Object",
        new String[] {"java/lang/annotation/Annotation"});
    writer.visitAnnotation(metaAnnotation, true).visitEnd();
    return writer;
  }

  private static void method(ClassWriter writer, String name, String annotation) {
    var method = writer.visitMethod(Opcodes.ACC_PUBLIC, name, "()V", null, null);
    if (annotation != null) method.visitAnnotation(annotation, true).visitEnd();
    method.visitCode();
    method.visitInsn(Opcodes.RETURN);
    method.visitMaxs(0, 1);
    method.visitEnd();
  }

  private static void constructor(ClassWriter writer, String parent) {
    var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
    method.visitCode();
    method.visitVarInsn(Opcodes.ALOAD, 0);
    method.visitMethodInsn(Opcodes.INVOKESPECIAL, parent, "<init>", "()V", false);
    method.visitInsn(Opcodes.RETURN);
    method.visitMaxs(1, 1);
    method.visitEnd();
  }

  private static void initializer(ClassWriter writer) {
    var method = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
    method.visitCode();
    method.visitInsn(Opcodes.RETURN);
    method.visitMaxs(0, 0);
    method.visitEnd();
  }

  private static void writeJar(Path revision, Map<String, ClassWriter> classes) throws Exception {
    try (var jar = new JarOutputStream(Files.newOutputStream(revision.resolve("tests.jar")))) {
      for (var entry : classes.entrySet()) {
        jar.putNextEntry(new JarEntry(entry.getKey() + ".class"));
        jar.write(entry.getValue().toByteArray());
        jar.closeEntry();
      }
    }
  }
}
