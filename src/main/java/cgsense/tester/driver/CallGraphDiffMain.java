package cgsense.tester.driver;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Compares the aggregate and per-test edges of two callgraph.json files.
 *
 * <p>This tool does not run tests or generate call graphs. It only compares call graphs that were
 * generated previously by dyncg version.
 */
public final class CallGraphDiffMain {

  private CallGraphDiffMain() {}

  /**
   * An edge identified by stable method signatures rather than the numeric node IDs stored in an
   * individual callgraph.json file.
   */
  private record Edge(String caller, String callee) implements Comparable<Edge> {

    @Override
    public int compareTo(Edge other) {
      int callerComparison = caller.compareTo(other.caller);

      if (callerComparison != 0) {
        return callerComparison;
      }

      return callee.compareTo(other.callee);
    }
  }

  private record TestContext(String status, Map<Edge, JsonNode> edges) {}

  public static Map<String, Object> buildDiff(Path beforePath, Path afterPath) throws IOException {

    JsonNode beforeGraph = readGraph(beforePath);
    JsonNode afterGraph = readGraph(afterPath);

    Map<Integer, String> beforeSignatures = loadSignatures(beforeGraph, beforePath);
    Map<Integer, String> afterSignatures = loadSignatures(afterGraph, afterPath);

    Set<Edge> beforeEdges = loadAggregateEdges(beforeGraph, beforePath, beforeSignatures);

    Set<Edge> afterEdges = loadAggregateEdges(afterGraph, afterPath, afterSignatures);

    TreeSet<Edge> addedEdges = new TreeSet<>(afterEdges);
    addedEdges.removeAll(beforeEdges);

    TreeSet<Edge> removedEdges = new TreeSet<>(beforeEdges);
    removedEdges.removeAll(afterEdges);

    TreeSet<Edge> unchangedEdges = new TreeSet<>(beforeEdges);
    unchangedEdges.retainAll(afterEdges);

    Map<String, Object> output = new LinkedHashMap<>();

    output.put("schema_version", 1);
    output.put("before", graphDescription(beforePath, beforeGraph));
    output.put("after", graphDescription(afterPath, afterGraph));

    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("before_edges", beforeEdges.size());
    stats.put("after_edges", afterEdges.size());
    stats.put("added_edges", addedEdges.size());
    stats.put("removed_edges", removedEdges.size());
    stats.put("unchanged_edges", unchangedEdges.size());

    output.put("stats", stats);
    output.put("added_edges", edgeObjects(addedEdges));
    output.put("removed_edges", edgeObjects(removedEdges));
    output.put(
        "test_context_diff",
        testContextDiff(
            beforeGraph, beforePath, beforeSignatures, afterGraph, afterPath, afterSignatures));

    return output;
  }

  private static JsonNode readGraph(Path path) throws IOException {

    if (!Files.isRegularFile(path)) {
      throw new IOException("call graph does not exist: " + path);
    }

    JsonNode graph = Json.MAPPER.readTree(path.toFile());

    if (graph == null || !graph.isObject()) {
      throw new IOException("call graph root must be a JSON object: " + path);
    }

    if (!graph.path("nodes").isArray()) {
      throw new IOException("call graph has no nodes array: " + path);
    }

    if (!graph.path("aggregate_edges").isArray()) {
      throw new IOException("call graph has no aggregate_edges array: " + path);
    }

    JsonNode stats = graph.path("stats");
    if ((stats.has("recording_complete") && !stats.path("recording_complete").asBoolean())
        || stats.path("incomplete_dumps").asLong() > 0
        || stats.path("runs_without_complete_dumps").asLong() > 0
        || stats.path("runs_without_tests").asLong() > 0) {
      throw new IOException("incomplete dynamic call graph recording: " + path);
    }
    for (JsonNode run : graph.path("runs")) {
      boolean completeDump = false;
      for (JsonNode dump : run.path("dumps")) {
        if (dump.path("used").asBoolean()) {
          if (!dump.path("complete").asBoolean()) {
            throw new IOException("incomplete dynamic call graph dump: " + path);
          }
          completeDump = true;
        }
      }
      if (!completeDump || run.path("timed_out").asBoolean()) {
        throw new IOException("missing complete dynamic call graph recording: " + path);
      }
    }
    return graph;
  }

  private static Map<Integer, String> loadSignatures(JsonNode graph, Path path) throws IOException {
    Map<Integer, String> signatures = new LinkedHashMap<>();

    for (JsonNode node : graph.path("nodes")) {
      JsonNode id = node.get("id");
      JsonNode signature = node.get("signature");

      if (id == null || !id.canConvertToInt() || signature == null || !signature.isTextual()) {
        throw new IOException("invalid node in " + path + ": " + node);
      }

      signatures.put(id.asInt(), signature.asText());
    }
    return signatures;
  }

  private static Set<Edge> loadAggregateEdges(
      JsonNode graph, Path path, Map<Integer, String> signatures) throws IOException {
    TreeSet<Edge> edges = new TreeSet<>();

    for (JsonNode row : graph.path("aggregate_edges")) {
      if (!row.isArray() || row.size() < 2) {
        throw new IOException("invalid aggregate edge in " + path + ": " + row);
      }

      int callerId = row.get(0).asInt();
      int calleeId = row.get(1).asInt();

      String caller = signatures.get(callerId);
      String callee = signatures.get(calleeId);

      if (caller == null || callee == null) {
        throw new IOException(
            "aggregate edge references an unknown node " + "in " + path + ": " + row);
      }

      edges.add(new Edge(caller, callee));
    }

    return edges;
  }

  private static Map<String, Object> testContextDiff(
      JsonNode beforeGraph,
      Path beforePath,
      Map<Integer, String> beforeSignatures,
      JsonNode afterGraph,
      Path afterPath,
      Map<Integer, String> afterSignatures)
      throws IOException {
    Map<String, Object> output = new LinkedHashMap<>();
    if (!hasContextData(beforeGraph) || !hasContextData(afterGraph)) {
      output.put("available", false);
      output.put("reason", "one or both call graphs lack contexts or per-context edges");
      return output;
    }

    Map<String, TestContext> before = loadTestContexts(beforeGraph, beforePath, beforeSignatures);
    Map<String, TestContext> after = loadTestContexts(afterGraph, afterPath, afterSignatures);
    Set<String> names = new TreeSet<>(before.keySet());
    names.addAll(after.keySet());

    List<Map<String, Object>> contexts = new ArrayList<>();
    int addedContexts = 0;
    int removedContexts = 0;
    int changedSharedContexts = 0;
    int beforeEdgeCount = 0;
    int afterEdgeCount = 0;
    int addedEdgeCount = 0;
    int removedEdgeCount = 0;

    for (String name : names) {
      TestContext beforeContext = before.get(name);
      TestContext afterContext = after.get(name);
      Map<Edge, JsonNode> beforeEdges = beforeContext == null ? Map.of() : beforeContext.edges();
      Map<Edge, JsonNode> afterEdges = afterContext == null ? Map.of() : afterContext.edges();

      Set<Edge> added = new TreeSet<>(afterEdges.keySet());
      added.removeAll(beforeEdges.keySet());
      Set<Edge> removed = new TreeSet<>(beforeEdges.keySet());
      removed.removeAll(afterEdges.keySet());

      beforeEdgeCount += beforeEdges.size();
      afterEdgeCount += afterEdges.size();
      addedEdgeCount += added.size();
      removedEdgeCount += removed.size();

      String contextStatus;
      if (beforeContext == null) {
        contextStatus = "added";
        addedContexts++;
      } else if (afterContext == null) {
        contextStatus = "removed";
        removedContexts++;
      } else if (!added.isEmpty() || !removed.isEmpty()) {
        contextStatus = "shared";
        changedSharedContexts++;
      } else {
        continue;
      }

      Map<String, Object> context = new LinkedHashMap<>();
      context.put("context", name);
      context.put("context_status", contextStatus);
      context.put("before_status", beforeContext == null ? null : beforeContext.status());
      context.put("after_status", afterContext == null ? null : afterContext.status());
      context.put(
          "stats", edgeStats(beforeEdges.size(), afterEdges.size(), added.size(), removed.size()));
      context.put("added_edges", contextEdgeObjects(added, afterEdges));
      context.put("removed_edges", contextEdgeObjects(removed, beforeEdges));
      contexts.add(context);
    }

    int sharedContexts = before.size() - removedContexts;
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("before_contexts", before.size());
    stats.put("after_contexts", after.size());
    stats.put("added_contexts", addedContexts);
    stats.put("removed_contexts", removedContexts);
    stats.put("shared_contexts", sharedContexts);
    stats.put("changed_shared_contexts", changedSharedContexts);
    stats.put("unchanged_shared_contexts", sharedContexts - changedSharedContexts);
    stats.putAll(edgeStats(beforeEdgeCount, afterEdgeCount, addedEdgeCount, removedEdgeCount));

    output.put("available", true);
    output.put("stats", stats);
    output.put("contexts", contexts);
    return output;
  }

  private static boolean hasContextData(JsonNode graph) {
    return graph.has("contexts") && graph.has("edges");
  }

  private static Map<String, TestContext> loadTestContexts(
      JsonNode graph, Path path, Map<Integer, String> signatures) throws IOException {
    if (!graph.path("contexts").isArray() || !graph.path("edges").isArray()) {
      throw new IOException("contexts and edges must be arrays in " + path);
    }

    Map<Integer, JsonNode> contextById = new LinkedHashMap<>();
    Map<String, TestContext> tests = new TreeMap<>();
    for (JsonNode context : graph.path("contexts")) {
      JsonNode id = context.path("id");
      JsonNode name = context.path("name");
      JsonNode kind = context.path("kind");
      if (!id.isIntegralNumber()
          || !id.canConvertToInt()
          || !name.isTextual()
          || !kind.isTextual()) {
        throw new IOException("invalid context in " + path + ": " + context);
      }
      if (contextById.putIfAbsent(id.intValue(), context) != null) {
        throw new IOException("duplicate context ID in " + path + ": " + id);
      }
      if (kind.asText().equals("test")) {
        TestContext test = new TestContext(textOrNull(context.get("status")), new TreeMap<>());
        if (tests.putIfAbsent(name.asText(), test) != null) {
          throw new IOException("duplicate test context in " + path + ": " + name);
        }
      }
    }

    for (JsonNode row : graph.path("edges")) {
      if (!row.isArray() || row.size() < 3) {
        throw new IOException("invalid contextual edge in " + path + ": " + row);
      }
      for (int i = 0; i < 3; i++) {
        if (!row.get(i).isIntegralNumber() || !row.get(i).canConvertToInt()) {
          throw new IOException("invalid contextual edge ID in " + path + ": " + row);
        }
      }
      JsonNode context = contextById.get(row.get(0).intValue());
      String caller = signatures.get(row.get(1).intValue());
      String callee = signatures.get(row.get(2).intValue());
      if (context == null || caller == null || callee == null) {
        throw new IOException("contextual edge references an unknown ID in " + path + ": " + row);
      }
      if (context.path("kind").asText().equals("test")) {
        tests.get(context.path("name").asText()).edges().put(new Edge(caller, callee), row);
      }
    }
    return tests;
  }

  private static Map<String, Object> edgeStats(int before, int after, int added, int removed) {
    Map<String, Object> stats = new LinkedHashMap<>();
    stats.put("before_edges", before);
    stats.put("after_edges", after);
    stats.put("added_edges", added);
    stats.put("removed_edges", removed);
    stats.put("unchanged_edges", before - removed);
    return stats;
  }

  private static List<Map<String, Object>> contextEdgeObjects(
      Set<Edge> edges, Map<Edge, JsonNode> observations) {
    List<Map<String, Object>> result = new ArrayList<>();
    for (Edge edge : edges) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("caller", edge.caller());
      item.put("callee", edge.callee());
      JsonNode row = observations.get(edge);
      JsonNode runsSeen = row.path(3);
      JsonNode counts = row.path(5);
      if (runsSeen.isIntegralNumber()) {
        item.put("runs_seen", runsSeen);
      }
      if (counts.isArray()) {
        item.put("counts_per_run", counts);
        if (runsSeen.isIntegralNumber() && !counts.isEmpty()) {
          item.put("stable", runsSeen.intValue() == counts.size());
        }
      }
      result.add(item);
    }
    return result;
  }

  private static Map<String, Object> graphDescription(Path path, JsonNode graph) {

    Map<String, Object> description = new LinkedHashMap<>();

    description.put("file", path.toString());
    description.put("label", textOrNull(graph.get("version_label")));
    description.put("commit", textOrNull(graph.get("commit")));

    return description;
  }

  private static String textOrNull(JsonNode value) {
    if (value == null || value.isNull()) {
      return null;
    }

    return value.asText();
  }

  private static List<Map<String, String>> edgeObjects(Set<Edge> edges) {

    List<Map<String, String>> result = new ArrayList<>();

    for (Edge edge : edges) {
      Map<String, String> item = new LinkedHashMap<>();
      item.put("caller", edge.caller());
      item.put("callee", edge.callee());
      result.add(item);
    }

    return result;
  }
}
