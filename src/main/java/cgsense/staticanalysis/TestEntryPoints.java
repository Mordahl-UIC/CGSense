package cgsense.staticanalysis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Finds shared test methods and their lifecycle roots without resolving production calls. */
final class TestEntryPoints {
  private static final String TEST_NG = "Lorg/testng/annotations/Test;";
  private static final String JUNIT3_BASE = "junit/framework/TestCase";
  private static final String METHOD_SOURCE = "Lorg/junit/jupiter/params/provider/MethodSource;";
  private static final String DATA_PROVIDER = "Lorg/testng/annotations/DataProvider;";
  private static final Set<String> DISABLED =
      Set.of(
          "Lorg/junit/Ignore;",
          "Lorg/junit/jupiter/api/Disabled;",
          "Lorg/testng/annotations/Ignore;");
  private static final Set<String> TEST_ANNOTATIONS =
      Set.of(
          "Lorg/junit/Test;",
          "Lorg/junit/jupiter/api/Test;",
          "Lorg/junit/jupiter/params/ParameterizedTest;",
          "Lorg/junit/jupiter/api/RepeatedTest;",
          "Lorg/junit/jupiter/api/TestFactory;",
          "Lorg/junit/jupiter/api/TestTemplate;",
          TEST_NG);

  private static final Set<String> FIXTURE_ANNOTATIONS =
      Set.of(
          "Lorg/junit/Before;",
          "Lorg/junit/After;",
          "Lorg/junit/BeforeClass;",
          "Lorg/junit/AfterClass;",
          "Lorg/junit/jupiter/api/BeforeEach;",
          "Lorg/junit/jupiter/api/AfterEach;",
          "Lorg/junit/jupiter/api/BeforeAll;",
          "Lorg/junit/jupiter/api/AfterAll;",
          "Lorg/testng/annotations/BeforeMethod;",
          "Lorg/testng/annotations/AfterMethod;",
          "Lorg/testng/annotations/BeforeClass;",
          "Lorg/testng/annotations/AfterClass;",
          "Lorg/testng/annotations/BeforeTest;",
          "Lorg/testng/annotations/AfterTest;",
          "Lorg/testng/annotations/BeforeSuite;",
          "Lorg/testng/annotations/AfterSuite;",
          "Lorg/testng/annotations/BeforeGroups;",
          "Lorg/testng/annotations/AfterGroups;");

  private record Method(String owner, String name, String descriptor) {
    String signature() {
      return "<"
          + owner.replace('/', '.')
          + ": "
          + Type.getReturnType(descriptor).getClassName()
          + " "
          + name
          + "("
          + String.join(
              ",",
              java.util.Arrays.stream(Type.getArgumentTypes(descriptor))
                  .map(Type::getClassName)
                  .toList())
          + ")>";
    }

    boolean initializer() {
      return name.equals("<init>") || name.equals("<clinit>");
    }
  }

  private record MethodInfo(int access, Set<String> annotations, AnnotationValues values) {
    boolean concrete() {
      return (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0;
    }
  }

  private static final class AnnotationValues {
    boolean disabled;
    boolean methodSource;
    final List<String> sources = new ArrayList<>();
    String providerName;
    String providerClass;
    String dataProvider;
  }

  private static final class ClassInfo {
    int access;
    final AnnotationValues values = new AnnotationValues();
    final List<String> parents = new ArrayList<>();
    final Set<String> annotations = new HashSet<>();
    final Map<Method, MethodInfo> methods = new HashMap<>();
    String enclosingClass;
  }

  record Selection(
      Set<String> beforeTests,
      Set<String> afterTests,
      Set<String> sharedTests,
      Set<String> beforeFixtures,
      Set<String> afterFixtures,
      Set<String> sharedFixtures) {
    Set<String> entries() {
      Set<String> entries = new TreeSet<>(sharedTests);
      entries.addAll(sharedFixtures);
      return entries;
    }
  }

  static Selection select(Path before, Path after) throws IOException {
    Map<String, ClassInfo> left = read(before.resolve("tests.jar"));
    Map<String, ClassInfo> right = read(after.resolve("tests.jar"));
    Set<String> leftOwners = Set.copyOf(left.keySet());
    Set<String> rightOwners = Set.copyOf(right.keySet());
    loadMetadata(before, left);
    loadMetadata(after, right);
    Set<Method> leftTests = tests(left, leftOwners);
    Set<Method> rightTests = tests(right, rightOwners);
    // Commit mining excludes test source changes. Match by signature because a production
    // change (e.g. overload resolution) can change compiled instructions in an unchanged test.
    Set<Method> sharedTests = intersection(leftTests, rightTests);
    Set<Method> leftFixtures = fixtures(left, sharedTests, leftOwners);
    Set<Method> rightFixtures = fixtures(right, sharedTests, rightOwners);
    leftFixtures.addAll(providers(left, sharedTests));
    rightFixtures.addAll(providers(right, sharedTests));
    return new Selection(
        signatures(leftTests),
        signatures(rightTests),
        signatures(sharedTests),
        signatures(leftFixtures),
        signatures(rightFixtures),
        signatures(intersection(leftFixtures, rightFixtures)));
  }

  private static Set<Method> tests(Map<String, ClassInfo> classes, Set<String> testOwners) {
    Set<Method> roots = new HashSet<>();
    for (String receiver : testOwners) {
      ClassInfo receiverType = classes.get(receiver);
      if ((receiverType.access
                  & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE | Opcodes.ACC_ANNOTATION))
              != 0
          || disabledClass(classes, receiver)) continue;
      boolean junit3 = isSubtype(classes, receiver, JUNIT3_BASE, new HashSet<>());
      for (String owner : ancestors(classes, receiver)) {
        ClassInfo type = classes.get(owner);
        boolean testNgClass =
            receiverType.annotations.contains(TEST_NG) || type.annotations.contains(TEST_NG);
        type.methods.forEach(
            (method, info) -> {
              if (!info.concrete()
                  || method.initializer()
                  || info.values().disabled
                  || hasAny(classes, info.annotations(), DISABLED)
                  || !method.equals(resolve(classes, receiver, method, new HashSet<>()))
                  || (!owner.equals(receiver) && (info.access() & Opcodes.ACC_PRIVATE) != 0))
                return;
              boolean annotated = hasAny(classes, info.annotations(), TEST_ANNOTATIONS);
              boolean testNgMethod =
                  testNgClass
                      && (info.access() & (Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC))
                          == Opcodes.ACC_PUBLIC
                      && !hasAny(classes, info.annotations(), FIXTURE_ANNOTATIONS)
                      && !info.annotations().contains(DATA_PROVIDER)
                      && !info.annotations().contains("Lorg/testng/annotations/Factory;");
              boolean junit3Method =
                  junit3
                      && (info.access() & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC))
                          == Opcodes.ACC_PUBLIC
                      && method.name().startsWith("test")
                      && method.descriptor().equals("()V");
              if (annotated || testNgMethod || junit3Method) roots.add(method);
            });
      }
    }
    return roots;
  }

  private static Set<Method> fixtures(
      Map<String, ClassInfo> classes, Set<Method> sharedTests, Set<String> testOwners) {
    Map<String, Set<String>> children = new HashMap<>();
    classes.forEach(
        (owner, type) ->
            type.parents.forEach(
                parent -> children.computeIfAbsent(parent, key -> new HashSet<>()).add(owner)));
    Map<String, Set<String>> descendants = new HashMap<>();
    Set<String> participating = new HashSet<>();
    for (Method test : sharedTests) {
      ClassInfo declaring = classes.get(test.owner());
      if (testOwners.contains(test.owner())
          && (declaring.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) == 0
          && !disabledClass(classes, test.owner())) participating.add(test.owner());
      // A test declared in a base class or interface may also run on inheriting test classes.
      // Include their lifecycle methods, but skip classes that override the selected test.
      MethodInfo info = classes.get(test.owner()).methods.get(test);
      if ((info.access() & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) == 0) {
        for (String type :
            descendants.computeIfAbsent(test.owner(), owner -> descendants(children, owner))) {
          Method inherited = resolve(classes, type, test, new HashSet<>());
          if (testOwners.contains(type)
              && test.equals(inherited)
              && !disabledClass(classes, type)
              && (classes.get(type).access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) == 0)
            participating.add(type);
        }
      }
    }

    // Include setup/teardown and initializers declared in test superclasses and enclosing
    // JUnit nested test classes. Helper method bodies are left to the call graph analyzer.
    Set<String> receivers = new HashSet<>(participating);
    var pending = new ArrayDeque<>(participating);
    while (!pending.isEmpty()) {
      ClassInfo type = classes.get(pending.remove());
      for (String parent : type.parents) {
        if (classes.containsKey(parent) && participating.add(parent)) pending.add(parent);
      }
      if (type.annotations.contains("Lorg/junit/jupiter/api/Nested;")
          && type.enclosingClass != null
          && classes.containsKey(type.enclosingClass)
          && participating.add(type.enclosingClass)) {
        receivers.add(type.enclosingClass);
        pending.add(type.enclosingClass);
      }
    }

    Set<Method> result = new HashSet<>();
    Map<String, Set<String>> receiversByOwner = new HashMap<>();
    for (String receiver : receivers) {
      for (String owner : ancestors(classes, receiver)) {
        receiversByOwner.computeIfAbsent(owner, key -> new HashSet<>()).add(receiver);
      }
    }
    for (String owner : participating) {
      boolean junit3 = isSubtype(classes, owner, JUNIT3_BASE, new HashSet<>());
      classes
          .get(owner)
          .methods
          .forEach(
              (method, info) -> {
                boolean junit3Fixture =
                    junit3
                        && (method.name().equals("setUp") || method.name().equals("tearDown"))
                        && method.descriptor().equals("()V");
                if (info.concrete()
                    && !info.values().disabled
                    && !hasAny(classes, info.annotations(), DISABLED)
                    && (method.initializer()
                        || hasAny(classes, info.annotations(), FIXTURE_ANNOTATIONS)
                        || junit3Fixture)
                    && (method.initializer()
                        || receiversByOwner.getOrDefault(owner, Set.of()).stream()
                            .anyMatch(
                                receiver ->
                                    method.equals(
                                        resolve(classes, receiver, method, new HashSet<>()))))) {
                  result.add(method);
                }
              });
    }
    return result;
  }

  private static boolean disabledClass(Map<String, ClassInfo> classes, String owner) {
    ClassInfo type = classes.get(owner);
    if (type == null) return false;
    if (type.values.disabled || hasAny(classes, type.annotations, DISABLED)) return true;
    return type.annotations.contains("Lorg/junit/jupiter/api/Nested;")
        && type.enclosingClass != null
        && disabledClass(classes, type.enclosingClass);
  }

  private static Set<String> ancestors(Map<String, ClassInfo> classes, String receiver) {
    Set<String> result = new HashSet<>();
    var pending = new ArrayDeque<String>();
    pending.add(receiver);
    while (!pending.isEmpty()) {
      String owner = pending.remove();
      if (classes.containsKey(owner) && result.add(owner))
        pending.addAll(classes.get(owner).parents);
    }
    return result;
  }

  private static Set<Method> providers(Map<String, ClassInfo> classes, Set<Method> tests) {
    Set<Method> result = new HashSet<>();
    for (Method test : tests) {
      MethodInfo info = classes.get(test.owner()).methods.get(test);
      List<AnnotationValues> metadataValues = new ArrayList<>();
      metadataValues.add(info.values());
      Set<String> visited = new HashSet<>();
      var pending = new ArrayDeque<>(info.annotations());
      while (!pending.isEmpty()) {
        String annotation = pending.remove();
        if (!visited.add(annotation)) continue;
        ClassInfo annotationType = classes.get(Type.getType(annotation).getInternalName());
        if (annotationType != null) {
          metadataValues.add(annotationType.values);
          pending.addAll(annotationType.annotations);
        }
      }
      for (AnnotationValues values : metadataValues) {
        if (values.methodSource) {
          List<String> names = values.sources.isEmpty() ? List.of(test.name()) : values.sources;
          for (String name : names) {
            int separator = name.indexOf('#');
            String owner =
                separator < 0 ? test.owner() : name.substring(0, separator).replace('.', '/');
            String methodName = separator < 0 ? name : name.substring(separator + 1);
            // JUnit also permits an explicit parameter list in the method-source specification.
            for (String candidate : ancestors(classes, owner)) {
              classes
                  .get(candidate)
                  .methods
                  .forEach(
                      (method, metadata) -> {
                        String parameters =
                            String.join(
                                ",",
                                java.util.Arrays.stream(Type.getArgumentTypes(method.descriptor()))
                                    .map(Type::getClassName)
                                    .toList());
                        if (metadata.concrete()
                            && !method.equals(test)
                            && (methodName.equals(method.name())
                                || methodName
                                    .replace(" ", "")
                                    .equals(method.name() + "(" + parameters + ")")))
                          result.add(method);
                      });
            }
          }
        }
        String provider = values.dataProvider;
        if (provider != null && !provider.isBlank()) {
          String owner = values.providerClass == null ? test.owner() : values.providerClass;
          for (String candidate : ancestors(classes, owner)) {
            classes
                .get(candidate)
                .methods
                .forEach(
                    (method, metadata) -> {
                      if (metadata.concrete()
                          && metadata.annotations().contains(DATA_PROVIDER)
                          && provider.equals(
                              metadata.values().providerName == null
                                  ? method.name()
                                  : metadata.values().providerName)) result.add(method);
                    });
          }
        }
      }
    }
    return result;
  }

  private static Set<String> descendants(Map<String, Set<String>> children, String owner) {
    Set<String> result = new HashSet<>();
    var pending = new ArrayDeque<>(children.getOrDefault(owner, Set.of()));
    while (!pending.isEmpty()) {
      String child = pending.remove();
      if (result.add(child)) pending.addAll(children.getOrDefault(child, Set.of()));
    }
    return result;
  }

  private static boolean hasAny(
      Map<String, ClassInfo> classes, Set<String> annotations, Set<String> recognized) {
    Set<String> visited = new HashSet<>();
    var pending = new ArrayDeque<>(annotations);
    while (!pending.isEmpty()) {
      String annotation = pending.remove();
      if (recognized.contains(annotation)) return true;
      if (!visited.add(annotation)) continue;
      // Composed annotations declared in test classes are also available in tests.jar.
      ClassInfo type = classes.get(Type.getType(annotation).getInternalName());
      if (type != null) pending.addAll(type.annotations);
    }
    return false;
  }

  private static boolean isSubtype(
      Map<String, ClassInfo> classes, String owner, String target, Set<String> visited) {
    if (owner.equals(target)) return true;
    ClassInfo type = classes.get(owner);
    if (type == null || !visited.add(owner)) return false;
    return type.parents.stream().anyMatch(parent -> isSubtype(classes, parent, target, visited));
  }

  private static Method resolve(
      Map<String, ClassInfo> classes, String owner, Method method, Set<String> visited) {
    ClassInfo type = classes.get(owner);
    if (type == null || !visited.add(owner)) return null;
    Method candidate = new Method(owner, method.name(), method.descriptor());
    if (type.methods.containsKey(candidate)) return candidate;
    for (String parent : type.parents) {
      Method inherited = resolve(classes, parent, method, visited);
      if (inherited != null) return inherited;
    }
    return null;
  }

  private static <T> Set<T> intersection(Set<T> before, Set<T> after) {
    Set<T> common = new HashSet<>(before);
    common.retainAll(after);
    return common;
  }

  private static Set<String> signatures(Set<Method> methods) {
    Set<String> result = new TreeSet<>();
    methods.forEach(method -> result.add(method.signature()));
    return result;
  }

  private static Map<String, ClassInfo> read(Path jarPath) throws IOException {
    Map<String, ClassInfo> classes = new HashMap<>();
    try (JarFile jar = new JarFile(jarPath.toFile())) {
      for (var entry : jar.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
        try (var input = jar.getInputStream(entry)) {
          readClass(new ClassReader(input), classes);
        }
      }
    }
    return classes;
  }

  /** Resolve only referenced annotation types, ancestors and explicit provider owners. */
  private static void loadMetadata(Path bundle, Map<String, ClassInfo> classes) throws IOException {
    List<JarFile> jars = new ArrayList<>();
    try {
      Path app = bundle.resolve("app.jar");
      if (Files.isRegularFile(app)) jars.add(new JarFile(app.toFile()));
      for (String directory : List.of("test-dependencies", "dependencies")) {
        Path path = bundle.resolve(directory);
        if (!Files.isDirectory(path)) continue;
        try (var files = Files.list(path)) {
          for (Path jar : files.filter(p -> p.toString().endsWith(".jar")).sorted().toList())
            jars.add(new JarFile(jar.toFile()));
        }
      }
      var pending = new ArrayDeque<>(classes.keySet());
      Set<String> visited = new HashSet<>();
      while (!pending.isEmpty()) {
        String owner = pending.remove();
        if (!visited.add(owner)) continue;
        if (!classes.containsKey(owner) && !owner.startsWith("java/")) {
          for (JarFile jar : jars) {
            var entry = jar.getJarEntry(owner + ".class");
            if (entry == null) continue;
            try (var input = jar.getInputStream(entry)) {
              readClass(new ClassReader(input), classes);
            }
            break;
          }
        }
        ClassInfo type = classes.get(owner);
        if (type == null) continue;
        // Annotation definitions need their meta-annotations, not their framework method hierarchy.
        if ((type.access & Opcodes.ACC_ANNOTATION) == 0) pending.addAll(type.parents);
        type.annotations.forEach(a -> pending.add(Type.getType(a).getInternalName()));
        for (String source : type.values.sources) {
          int separator = source.indexOf('#');
          if (separator >= 0) pending.add(source.substring(0, separator).replace('.', '/'));
        }
        for (MethodInfo info : type.methods.values()) {
          info.annotations().forEach(a -> pending.add(Type.getType(a).getInternalName()));
          if (info.values().providerClass != null) pending.add(info.values().providerClass);
          for (String source : info.values().sources) {
            int separator = source.indexOf('#');
            if (separator >= 0) pending.add(source.substring(0, separator).replace('.', '/'));
          }
        }
      }
    } finally {
      for (JarFile jar : jars) jar.close();
    }
  }

  private static AnnotationVisitor annotationValues(String descriptor, AnnotationValues values) {
    if (descriptor.equals(METHOD_SOURCE)) values.methodSource = true;
    return new AnnotationVisitor(Opcodes.ASM9) {
      @Override
      public void visit(String name, Object value) {
        if ((descriptor.equals(TEST_NG) || FIXTURE_ANNOTATIONS.contains(descriptor))
            && name.equals("enabled")
            && Boolean.FALSE.equals(value)) values.disabled = true;
        if (descriptor.equals(TEST_NG) && name.equals("dataProvider") && value instanceof String s)
          values.dataProvider = s;
        if (descriptor.equals(TEST_NG)
            && name.equals("dataProviderClass")
            && value instanceof Type t) values.providerClass = t.getInternalName();
        if (descriptor.equals(DATA_PROVIDER) && name.equals("name") && value instanceof String s)
          values.providerName = s;
      }

      @Override
      public AnnotationVisitor visitArray(String name) {
        if (!descriptor.equals(METHOD_SOURCE) || !name.equals("value")) return null;
        return new AnnotationVisitor(Opcodes.ASM9) {
          @Override
          public void visit(String unused, Object value) {
            if (value instanceof String s) values.sources.add(s);
          }
        };
      }
    };
  }

  private static void readClass(ClassReader reader, Map<String, ClassInfo> classes) {
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          private String owner;
          private final ClassInfo type = new ClassInfo();

          @Override
          public void visit(
              int version,
              int access,
              String name,
              String signature,
              String superName,
              String[] interfaces) {
            owner = name;
            type.access = access;
            if (superName != null) type.parents.add(superName);
            if (interfaces != null) type.parents.addAll(List.of(interfaces));
            classes.put(name, type);
          }

          @Override
          public void visitInnerClass(String name, String outerName, String innerName, int access) {
            if (name.equals(owner)) type.enclosingClass = outerName;
          }

          @Override
          public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            type.annotations.add(descriptor);
            return annotationValues(descriptor, type.values);
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            Set<String> annotations = new HashSet<>();
            AnnotationValues values = new AnnotationValues();
            type.methods.put(
                new Method(owner, name, descriptor), new MethodInfo(access, annotations, values));
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                annotations.add(descriptor);
                return annotationValues(descriptor, values);
              }
            };
          }
        },
        ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES | ClassReader.SKIP_CODE);
  }
}
