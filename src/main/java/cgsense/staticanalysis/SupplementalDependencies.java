package cgsense.staticanalysis;

import cgsense.exec.CommandRunner;
import cgsense.tester.driver.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/** Resolves missing Soot classes only from declared provided/optional Maven artifacts. */
final class SupplementalDependencies {
  record Artifact(String group, String name, String version) {
    Artifact {
      for (String part : List.of(group, name, version)) {
        if (!part.matches("[A-Za-z0-9_][A-Za-z0-9_.+-]*") || part.contains("..")) {
          throw new IllegalArgumentException("Invalid artifact coordinate: " + part);
        }
      }
    }

    static Artifact parse(String value) {
      String[] parts = value.split(":", -1);
      if (parts.length != 3) throw new IllegalArgumentException("Invalid coordinate: " + value);
      return new Artifact(parts[0], parts[1], parts[2]);
    }

    String id() {
      return group + ":" + name + ":" + version;
    }

    String ga() {
      return group + ":" + name;
    }
  }

  record Declared(Artifact artifact, String scope) {}

  record Resolved(
      String missingClass,
      Artifact referencing,
      String referencingHash,
      Declared declaration,
      Path jar,
      String sha256) {}

  interface Catalog {
    List<Declared> declarations(Artifact owner) throws IOException;

    Path jar(Artifact artifact) throws IOException;
  }

  private record Key(List<String> coordinates, int javaVersion) {}

  // One resolver is shared across pairs in a pipeline process. Maven also caches downloaded JARs
  // on disk. The ordered original coordinate set prevents reuse across conflicting classpaths.
  private static final SupplementalDependencies DEFAULT =
      new SupplementalDependencies(new MavenCatalog());
  private final Catalog catalog;
  private final Map<Key, List<Resolved>> cache = new HashMap<>();
  private final Map<Artifact, List<Declared>> declarations = new HashMap<>();

  SupplementalDependencies(Catalog catalog) {
    this.catalog = catalog;
  }

  static SupplementalDependencies shared() {
    return DEFAULT;
  }

  Session session(Path bundle, Path destination, boolean tests, int javaVersion)
      throws IOException {
    Path directory =
        bundle.resolve(
            tests && Files.isDirectory(bundle.resolve("test-dependencies"))
                ? "test-dependencies"
                : "dependencies");
    Map<Path, Artifact> originals = new LinkedHashMap<>();
    List<Path> allJars = new ArrayList<>();
    if (Files.isDirectory(directory)) {
      try (var paths = Files.list(directory)) {
        allJars.addAll(paths.filter(p -> p.toString().endsWith(".jar")).sorted().toList());
      }
    }
    for (String name : tests ? List.of("app.jar", "tests.jar") : List.of("app.jar")) {
      Path jar = bundle.resolve(name);
      if (Files.isRegularFile(jar)) allJars.add(jar);
    }
    Path manifest = bundle.resolve("dependency-coordinates.tsv");
    if (Files.isRegularFile(manifest)) {
      Map<String, Artifact> identities = new TreeMap<>();
      for (String line : Files.readAllLines(manifest)) {
        String[] fields = line.split("\t", -1);
        if (fields.length == 2) identities.put(fields[0], Artifact.parse(fields[1]));
      }
      for (Path path : allJars) {
        Artifact artifact = identities.get(bundle.relativize(path).toString());
        if (artifact != null) originals.put(path, artifact);
      }
    }
    List<String> coordinates = new ArrayList<>();
    for (Path path : allJars) {
      if (path.getParent().equals(bundle)) continue; // application and test code vary per commit
      Artifact artifact = originals.get(path);
      coordinates.add(artifact == null ? "unknown:" + sha256(path) : artifact.id());
    }
    Session session =
        new Session(originals, allJars, destination, new Key(coordinates, javaVersion));
    for (Resolved resolved : cache.getOrDefault(session.key, List.of())) {
      if (session.reusable(resolved)) session.add(resolved);
    }
    return session;
  }

  final class Session {
    private final Map<Path, Artifact> originals;
    private final List<Path> allJars;
    private final Path destination;
    private final Key key;
    private final List<Resolved> supplied = new ArrayList<>();
    private final Set<String> attempted = new java.util.HashSet<>();

    Session(Map<Path, Artifact> originals, List<Path> allJars, Path destination, Key key) {
      this.originals = originals;
      this.allJars = allJars;
      this.destination = destination;
      this.key = key;
    }

    boolean resolve(String missingClass) throws IOException {
      if (!missingClass.matches("[A-Za-z_$][A-Za-z0-9_$.]*") || !attempted.add(missingClass))
        return false;
      for (Path jar : allJars) if (contains(jar, missingClass, key.javaVersion)) return false;
      for (Resolved known : cache.getOrDefault(key, List.of())) {
        if (known.missingClass.equals(missingClass) && reusable(known)) {
          return add(known);
        }
      }
      String internal = missingClass.replace('.', '/');
      Map<Artifact, Resolved> candidates = new LinkedHashMap<>();
      Map<Path, Artifact> sources = new LinkedHashMap<>(originals);
      supplied.forEach(r -> sources.put(r.jar, r.declaration.artifact));
      for (var source : sources.entrySet()) {
        if (contains(source.getKey(), missingClass, key.javaVersion)) return false;
        if (!references(source.getKey(), internal, key.javaVersion)) continue;
        List<Declared> declared = declarations.get(source.getValue());
        if (declared == null) {
          declared = catalog.declarations(source.getValue());
          declarations.put(source.getValue(), declared);
        }
        for (Declared dependency : declared) {
          if (sources.values().stream().anyMatch(a -> a.ga().equals(dependency.artifact.ga())))
            continue;
          Path jar = catalog.jar(dependency.artifact);
          if (!contains(jar, missingClass, key.javaVersion)) continue;
          StaticInput.checkClasses(jar, key.javaVersion);
          candidates.putIfAbsent(
              dependency.artifact,
              new Resolved(
                  missingClass,
                  source.getValue(),
                  sha256(source.getKey()),
                  dependency,
                  jar,
                  sha256(jar)));
        }
      }
      // Ambiguous providers are deliberately left unresolved.
      if (candidates.size() != 1) return false;
      Resolved resolved = candidates.values().iterator().next();
      if (!add(resolved)) return false;
      List<Resolved> known = new ArrayList<>(cache.getOrDefault(key, List.of()));
      known.removeIf(r -> r.missingClass.equals(missingClass));
      known.add(resolved);
      cache.put(key, List.copyOf(known));
      return true;
    }

    private boolean reusable(Resolved resolved) throws IOException {
      if (!Files.isRegularFile(resolved.jar)
          || !sha256(resolved.jar).equals(resolved.sha256)
          || !contains(resolved.jar, resolved.missingClass, key.javaVersion)) return false;
      for (Path jar : allJars)
        if (contains(jar, resolved.missingClass, key.javaVersion)) return false;
      for (var source : originals.entrySet()) {
        if (source.getValue().equals(resolved.referencing)
            && sha256(source.getKey()).equals(resolved.referencingHash)) return true;
      }
      for (Resolved source : supplied) {
        if (source.declaration.artifact.equals(resolved.referencing)
            && source.sha256.equals(resolved.referencingHash)) return true;
      }
      return false;
    }

    private boolean add(Resolved resolved) throws IOException {
      if (originals.values().stream()
              .anyMatch(a -> a.ga().equals(resolved.declaration.artifact.ga()))
          || supplied.stream()
              .anyMatch(
                  r -> r.declaration.artifact.ga().equals(resolved.declaration.artifact.ga())))
        return false;
      Files.createDirectories(destination);
      Files.copy(
          resolved.jar,
          destination.resolve(String.format("%05d.jar", supplied.size() + 1)),
          StandardCopyOption.REPLACE_EXISTING);
      supplied.add(resolved);
      return true;
    }

    void report(Path path) throws IOException {
      Json.writePretty(
          path,
          Map.of(
              "supplemental_dependencies",
              supplied.stream()
                  .map(
                      r ->
                          Map.of(
                              "missingClass",
                              r.missingClass,
                              "referencedBy",
                              r.referencing.id(),
                              "resolvedArtifact",
                              r.declaration.artifact.id(),
                              "originalScope",
                              r.declaration.scope,
                              "sha256",
                              r.sha256,
                              "verified",
                              true))
                  .toList()));
    }
  }

  private static String sha256(Path jar) throws IOException {
    try {
      var digest = java.security.MessageDigest.getInstance("SHA-256");
      try (var input = new java.security.DigestInputStream(Files.newInputStream(jar), digest)) {
        input.transferTo(java.io.OutputStream.nullOutputStream());
      }
      return java.util.HexFormat.of().formatHex(digest.digest());
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static boolean contains(Path jar, String name, int version) throws IOException {
    try (JarFile file =
        new JarFile(
            jar.toFile(),
            false,
            ZipFile.OPEN_READ,
            Runtime.Version.parse(Integer.toString(version)))) {
      return file.getJarEntry(name.replace('.', '/') + ".class") != null;
    }
  }

  private static boolean references(Path jar, String internal, int version) throws IOException {
    try (JarFile file =
        new JarFile(
            jar.toFile(),
            false,
            ZipFile.OPEN_READ,
            Runtime.Version.parse(Integer.toString(version)))) {
      for (var entry :
          file.versionedStream().filter(e -> e.getName().endsWith(".class")).toList()) {
        try (var input = file.getInputStream(entry)) {
          if (new String(input.readAllBytes(), StandardCharsets.ISO_8859_1).contains(internal))
            return true;
        }
      }
    }
    return false;
  }

  private static final class MavenCatalog implements Catalog {
    private final Path repository =
        Path.of(System.getProperty("cgsense.supplemental.cache", "data/static-dependency-cache"))
            .toAbsolutePath()
            .normalize();

    @Override
    public List<Declared> declarations(Artifact owner) throws IOException {
      Files.createDirectories(repository);
      Path directory = Files.createTempDirectory("cgsense-effective-pom-");
      try {
        Path effective = directory.resolve("effective.xml");
        invoke(
            directory,
            "org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom",
            "-Dartifact=" + owner.id(),
            "-Doutput=" + effective);
        return parseDeclarations(effective);
      } finally {
        cgsense.tester.driver.FileUtil.deleteRecursively(directory);
      }
    }

    @Override
    public Path jar(Artifact artifact) throws IOException {
      Path jar =
          repository
              .resolve(artifact.group.replace('.', '/'))
              .resolve(artifact.name)
              .resolve(artifact.version)
              .resolve(artifact.name + "-" + artifact.version + ".jar");
      if (!Files.isRegularFile(jar)) {
        Files.createDirectories(repository);
        Path working = Files.createTempDirectory("cgsense-dependency-get-");
        try {
          invoke(
              working,
              "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:get",
              "-Dartifact=" + artifact.id(),
              "-Dtransitive=false");
        } finally {
          cgsense.tester.driver.FileUtil.deleteRecursively(working);
        }
      }
      if (!Files.isRegularFile(jar))
        throw new IOException("Missing resolved artifact " + artifact.id());
      return jar;
    }

    private void invoke(Path directory, String... args) throws IOException {
      // Maven Help requires a project even with -Dartifact. Use a neutral, isolated POM.
      Files.writeString(
          directory.resolve("pom.xml"),
          """
          <project xmlns="http://maven.apache.org/POM/4.0.0">
            <modelVersion>4.0.0</modelVersion>
            <groupId>cgsense</groupId><artifactId>supplemental-resolution</artifactId>
            <version>1</version><packaging>pom</packaging>
          </project>
          """);
      List<String> command =
          new ArrayList<>(List.of("mvn", "-B", "-ntp", "-Dmaven.repo.local=" + repository));
      command.addAll(List.of(args));
      var result = CommandRunner.run(command, directory);
      if (!result.ok())
        throw new IOException("Supplemental Maven resolution failed: " + result.output());
    }
  }

  static List<Declared> parseDeclarations(Path pom) throws IOException {
    try {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      Element project = factory.newDocumentBuilder().parse(pom.toFile()).getDocumentElement();
      Element dependencies = child(project, "dependencies");
      List<Declared> result = new ArrayList<>();
      if (dependencies == null) return result;
      for (var node = dependencies.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (!(node instanceof Element dependency) || !dependency.getTagName().equals("dependency"))
          continue;
        String scope = value(dependency, "scope");
        boolean optional = value(dependency, "optional").equals("true");
        if (!scope.equals("provided")
            && !(optional
                && (scope.isEmpty() || scope.equals("compile") || scope.equals("runtime"))))
          continue;
        String type = value(dependency, "type");
        if ((!type.isEmpty() && !type.equals("jar")) || !value(dependency, "classifier").isEmpty())
          continue;
        result.add(
            new Declared(
                new Artifact(
                    value(dependency, "groupId"),
                    value(dependency, "artifactId"),
                    value(dependency, "version")),
                scope.equals("provided") ? "provided" : "optional"));
      }
      return result;
    } catch (Exception error) {
      throw new IOException("Cannot read effective dependency metadata: " + pom, error);
    }
  }

  private static Element child(Element element, String name) {
    for (var node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element child && child.getTagName().equals(name)) return child;
    }
    return null;
  }

  private static String value(Element element, String name) {
    Element child = child(element, name);
    return child == null ? "" : child.getTextContent().strip();
  }
}
