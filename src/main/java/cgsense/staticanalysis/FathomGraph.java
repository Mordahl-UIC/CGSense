package cgsense.staticanalysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class FathomGraph {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Map<String, String> PRIMITIVES =
      Map.of(
          "void", "V", "boolean", "Z", "byte", "B", "char", "C", "short", "S", "int", "I", "long",
          "J", "float", "F", "double", "D");

  record Edge(String caller, String callee, Integer line, Integer bytecodeOffset) {}

  private FathomGraph() {}

  static List<Edge> read(Path path) throws IOException {
    JsonNode graph = JSON.readTree(path.toFile());
    if (graph == null || !graph.isObject()) {
      throw new IOException("Expected a Fathom Soot caller-to-edges object: " + path);
    }
    List<Edge> edges = new ArrayList<>();
    for (var entry : graph.properties()) {
      String caller = methodId(entry.getKey());
      if (!entry.getValue().isArray()) {
        throw new IOException("Expected edge array for " + entry.getKey() + " in " + path);
      }
      for (JsonNode row : entry.getValue()) {
        if (!row.path("targetMethod").isTextual()) {
          throw new IOException("Missing targetMethod in " + path + " for " + entry.getKey());
        }
        edges.add(
            new Edge(
                caller,
                methodId(row.path("targetMethod").textValue()),
                position(row.path("lineNumber")),
                position(row.path("bytecodeOffset"))));
      }
    }
    return List.copyOf(edges);
  }

  private static Integer position(JsonNode value) {
    return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0
        ? value.intValue()
        : null;
  }

  static String methodId(String signature) throws IOException {
    int ownerEnd = signature.indexOf(':');
    int params = signature.indexOf('(', ownerEnd + 1);
    int close = signature.lastIndexOf(')');
    if (!signature.startsWith("<")
        || !signature.endsWith(">")
        || ownerEnd <= 1
        || params <= ownerEnd
        || close != signature.length() - 2) {
      throw new IOException("Invalid Soot method signature: " + signature);
    }
    String[] method = signature.substring(ownerEnd + 1, params).strip().split("\\s+", 2);
    if (method.length != 2 || method[1].isBlank()) {
      throw new IOException("Invalid Soot method signature: " + signature);
    }
    StringBuilder result =
        new StringBuilder(signature.substring(1, ownerEnd).strip())
            .append('#')
            .append(method[1])
            .append('(');
    String arguments = signature.substring(params + 1, close).strip();
    if (!arguments.isEmpty()) {
      for (String type : arguments.split(",")) {
        result.append(descriptor(type.strip()));
      }
    }
    return result.append(')').append(descriptor(method[0])).toString();
  }

  private static String descriptor(String type) {
    if (type.endsWith("[]")) {
      return "[" + descriptor(type.substring(0, type.length() - 2));
    }
    return PRIMITIVES.getOrDefault(type, "L" + type.replace('.', '/') + ";");
  }
}
