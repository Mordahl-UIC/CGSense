package cgsense.staticanalysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import cgsense.app.Main;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// End-to-end test for the `static-callgraph-pair` command. It compiles the before/after demo in
/// `static-analysis/demo`, runs the real Fathom Soot runner image in Docker, and checks both static
/// call graphs and the edge that only the after version has.
///
/// It needs Docker and the runner image for the target Java version, and is skipped when either is
/// missing. Choose the version with `-Dcgsense.static.java=<n>` (default 17).
final class StaticEndToEndTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static final Path DEMO = Paths.get("static-analysis/demo").toAbsolutePath().normalize();

  private static final String MAIN = "demo.Main#main([Ljava/lang/String;)V";
  private static final String CHECK = "demo.library.Support#check(Ljava/lang/Object;)V";
  private static final String REQUIRE_NON_NULL =
      "java.util.Objects#requireNonNull(Ljava/lang/Object;)Ljava/lang/Object;";
  private static final String NPE_INIT = "java.lang.NullPointerException#<init>()V";
  private static final String CHECKOUT = "demo.Main#checkout()V";
  private static final String SHIP = "demo.Main#ship()V";

  @Test
  void generatesStaticCallGraphsForBothVersions(@TempDir Path tempDir) throws Exception {
    int javaVersion = Integer.getInteger("cgsense.static.java", 17);
    String image = defaultRunnerImage(javaVersion);
    assumeTrue(image != null, "No default Soot runner image for Java " + javaVersion);
    assumeTrue(
        dockerImageExists(image), "Docker or the Soot runner image is unavailable: " + image);

    Path before = tempDir.resolve("before");
    Path after = tempDir.resolve("after");
    Path output = tempDir.resolve("results");
    prepareDemo(tempDir.resolve("build"), before, after, javaVersion);

    int exit =
        Main.execute(
            "static-callgraph-pair",
            "--before",
            before.toString(),
            "--after",
            after.toString(),
            "--output",
            output.toString(),
            "--target-java",
            Integer.toString(javaVersion),
            "--static-main-class",
            "demo.Main");

    assertEquals(0, exit, "static-callgraph-pair failed; see " + output.resolve("soot.log"));

    JsonNode analysis = JSON.readTree(output.resolve("analysis.json").toFile());
    assertEquals("success", analysis.path("status").asText(), analysis.toString());
    assertEquals(image, analysis.path("image").asText());
    assertEquals(javaVersion, analysis.path("target_java").asInt());
    assertEquals("demo.Main", analysis.path("main_class").asText());
    assertTrue(Files.isRegularFile(output.resolve("soot.log")), "Missing soot.log");

    JsonNode beforeGraph = graph(output, "before", image, javaVersion);
    JsonNode afterGraph = graph(output, "after", image, javaVersion);

    for (JsonNode graph : List.of(beforeGraph, afterGraph)) {
      // Application code calls into the dependency JAR, which calls into the JDK.
      assertTrue(hasEdge(graph, MAIN, CHECK), "Missing main -> Support.check");
      assertTrue(hasEdge(graph, MAIN, CHECKOUT), "Missing main -> checkout");
      assertTrue(hasEdge(graph, CHECK, REQUIRE_NON_NULL), "Missing Support.check -> JDK");
      assertTrue(hasEdge(graph, REQUIRE_NON_NULL, NPE_INIT), "JDK internals were not analyzed");
    }

    // The only code change between the versions: checkout() now calls ship().
    assertFalse(hasEdge(beforeGraph, CHECKOUT, SHIP), "checkout -> ship must not exist before");
    assertTrue(hasEdge(afterGraph, CHECKOUT, SHIP), "checkout -> ship must exist after");
    JsonNode diff = JSON.readTree(output.resolve("diff.json").toFile());
    assertTrue(
        hasEdge(JSON.createObjectNode().set("edges", diff.path("added_edges")), CHECKOUT, SHIP));
  }

  /// Checks one side's output files and returns its normalized graph.
  private static JsonNode graph(Path output, String side, String image, int javaVersion)
      throws IOException {
    Path dir = output.resolve(side);
    assertTrue(Files.isRegularFile(dir.resolve("soot.raw.json")), "Missing raw graph: " + side);
    JsonNode graph = JSON.readTree(dir.resolve("static-callgraph.json").toFile());
    assertEquals("fathom-soot", graph.path("analyzer").asText());
    assertEquals(image, graph.path("image").asText());
    assertEquals("cfa0", graph.path("config").asText());
    assertEquals(javaVersion, graph.path("target_java").asInt());
    assertEquals("demo.Main", graph.path("main_class").asText());
    assertTrue(graph.path("edges").isArray(), "Edges must be an array: " + side);
    assertFalse(graph.path("edges").isEmpty(), "No edges in the " + side + " graph");
    return graph;
  }

  private static boolean hasEdge(JsonNode graph, String caller, String callee) {
    for (JsonNode edge : graph.path("edges")) {
      if (caller.equals(edge.path("caller").asText())
          && callee.equals(edge.path("callee").asText())) {
        return true;
      }
    }
    return false;
  }

  /// Builds the inputs the command expects: `<side>/app.jar` and `<side>/dependencies/*.jar`, the
  /// same layout that `static-analysis/demo/prepare.sh` produces.
  private static void prepareDemo(Path build, Path before, Path after, int javaVersion)
      throws IOException {
    Path supportClasses = build.resolve("support");
    compile(supportClasses, javaVersion, null, DEMO.resolve("dependency/Support.java"));
    Path supportJar = build.resolve("support.jar");
    jar(supportClasses, supportJar);

    for (Path side : List.of(before, after)) {
      String name = side.getFileName().toString();
      Path classes = build.resolve(name);
      compile(classes, javaVersion, supportJar, DEMO.resolve(name).resolve("Main.java"));
      jar(classes, side.resolve("app.jar"));
      Path dependencies = Files.createDirectories(side.resolve("dependencies"));
      Files.copy(supportJar, dependencies.resolve("support.jar"));
    }
  }

  private static void compile(Path out, int javaVersion, Path classpath, Path source)
      throws IOException {
    JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    assertTrue(javac != null, "Tests must run on a JDK, not a JRE");
    Files.createDirectories(out);
    List<String> args = new ArrayList<>(List.of("--release", "" + javaVersion, "-g"));
    if (classpath != null) {
      args.addAll(List.of("-cp", classpath.toString()));
    }
    args.addAll(List.of("-d", out.toString(), source.toString()));
    assertEquals(0, javac.run(null, null, null, args.toArray(String[]::new)), "javac " + source);
  }

  private static void jar(Path classes, Path jar) throws IOException {
    Files.createDirectories(jar.getParent());
    try (OutputStream file = Files.newOutputStream(jar);
        JarOutputStream out = new JarOutputStream(file);
        Stream<Path> files = Files.walk(classes)) {
      for (Path path : files.filter(Files::isRegularFile).sorted().toList()) {
        out.putNextEntry(new JarEntry(classes.relativize(path).toString().replace('\\', '/')));
        Files.copy(path, out);
        out.closeEntry();
      }
    }
  }

  private static String defaultRunnerImage(int javaVersion) throws IOException {
    Properties catalog = new Properties();
    try (InputStream in =
        StaticAnalysisOptions.class.getResourceAsStream("soot-runners.properties")) {
      assertTrue(in != null, "Missing bundled Soot runner catalog");
      catalog.load(in);
    }
    return catalog.getProperty(Integer.toString(javaVersion));
  }

  private static boolean dockerImageExists(String image) {
    try {
      Process p =
          new ProcessBuilder("docker", "image", "inspect", image)
              .redirectErrorStream(true)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start();
      if (!p.waitFor(30, TimeUnit.SECONDS)) {
        p.destroyForcibly();
        return false;
      }
      return p.exitValue() == 0;
    } catch (IOException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
