import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import soot.PackManager;
import soot.Scene;
import soot.SootClass;
import soot.SootMethod;
import soot.options.Options;
import soot.tagkit.BytecodeOffsetTag;
import soot.jimple.toolkits.callgraph.Edge;

/** Runs inside the modern Soot image, against its bundled Soot libraries. */
public class TestRootRunner {
  public static void main(String[] args) throws Exception {
    Options.v().set_soot_classpath(args[0]);
    Options.v().set_process_dir(Arrays.asList(args[3], args[4]));
    Options.v().set_whole_program(true);
    Options.v().set_src_prec(Options.src_prec_class);
    Options.v().set_output_format(Options.output_format_none);
    Options.v().set_keep_line_number(true);
    Options.v().set_keep_offset(true);
    // Treat classes missing from the exported classpath as placeholders instead of aborting.
    // Libraries often reference compile-only annotations (e.g. SpotBugs' @SuppressFBWarnings)
    // whose JARs never reach the runtime classpath; they do not affect call edges.
    Options.v().set_allow_phantom_refs(true);
    // Soot resolves dispatch from the selected test roots. CHA includes possible concrete targets
    // even when a test instance has no explicit allocating caller.
    Options.v().setPhaseOption("cg.cha", "enabled:true");
    if (Runtime.version().feature() >= 25) {
      // Match the existing modern Fathom runner's treatment of JVM-generated classes.
      for (String species : Arrays.asList("F", "J")) {
        String name = "java.lang.invoke.BoundMethodHandle$Species_" + species;
        if (Files.notExists(Paths.get(java.net.URI.create(
            "jrt:/java.base/" + name.replace('.', '/') + ".class")))) {
          SootClass type = new SootClass(name);
          type.setResolvingLevel(SootClass.BODIES);
          Scene.v().addClass(type);
          type.setPhantomClass();
        }
      }
    }
    List<String> signatures = Files.readAllLines(Paths.get(args[1]));
    for (String signature : signatures) {
      Scene.v().addBasicClass(signature.substring(1, signature.indexOf(':')), SootClass.BODIES);
    }
    Scene.v().loadNecessaryClasses();
    List<SootMethod> roots = new ArrayList<>();
    for (String signature : signatures) {
      SootMethod method = Scene.v().getMethod(signature);
      method.getDeclaringClass().setApplicationClass();
      roots.add(method);
    }
    Scene.v().setEntryPoints(roots);
    PackManager.v().runPacks();
    Set<String> productionClasses = new HashSet<>();
    try (JarFile app = new JarFile(args[3])) {
      app.stream().filter(entry -> entry.getName().endsWith(".class"))
          .forEach(entry -> {
            String name = entry.getName();
            productionClasses.add(name.substring(0, name.length() - 6).replace('/', '.'));
          });
    }
    Map<String, List<Map<String, Object>>> graph = new LinkedHashMap<>();
    for (Edge edge : Scene.v().getCallGraph()) {
      // Tests, fixtures and dependencies participate in reachability. Only edges with both
      // endpoints declared in the exported production classes belong to the production graph.
      if (!productionClasses.contains(edge.src().getDeclaringClass().getName())
          || !productionClasses.contains(edge.tgt().getDeclaringClass().getName())) {
        continue;
      }
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("targetMethod", edge.tgt().getSignature());
      row.put("lineNumber", edge.srcUnit() == null ? -1 : edge.srcUnit().getJavaSourceStartLineNumber());
      BytecodeOffsetTag offset = edge.srcUnit() == null ? null :
          (BytecodeOffsetTag) edge.srcUnit().getTag("BytecodeOffsetTag");
      row.put("bytecodeOffset", offset == null ? -1 : offset.getBytecodeOffset());
      graph.computeIfAbsent(edge.src().getSignature(), key -> new ArrayList<>()).add(row);
    }
    new ObjectMapper().writeValue(new File(args[2]), graph);
  }
}
