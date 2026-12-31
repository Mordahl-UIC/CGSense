package cgsense.staticanalysis;

import cgsense.tester.driver.Json;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Compares unique caller/callee pairs across two completed static call graphs. */
final class StaticCallGraphDiff {
  private StaticCallGraphDiff() {}

  private record Edge(String caller, String callee) implements Comparable<Edge> {
    @Override
    public int compareTo(Edge other) {
      int comparison = caller.compareTo(other.caller);
      return comparison != 0 ? comparison : callee.compareTo(other.callee);
    }
  }

  static void write(Path output, List<FathomGraph.Edge> before, List<FathomGraph.Edge> after)
      throws IOException {
    TreeSet<Edge> beforeEdges = uniqueEdges(before);
    TreeSet<Edge> afterEdges = uniqueEdges(after);

    TreeSet<Edge> added = new TreeSet<>(afterEdges);
    added.removeAll(beforeEdges);

    TreeSet<Edge> removed = new TreeSet<>(beforeEdges);
    removed.removeAll(afterEdges);

    Map<String, Object> diff = new LinkedHashMap<>();
    diff.put("schema_version", 1);
    diff.put("before", Map.of("file", "before/static-callgraph.json"));
    diff.put("after", Map.of("file", "after/static-callgraph.json"));

    Map<String, Integer> stats = new LinkedHashMap<>();
    stats.put("before_edges", beforeEdges.size());
    stats.put("after_edges", afterEdges.size());
    stats.put("added_edges", added.size());
    stats.put("removed_edges", removed.size());
    stats.put("unchanged_edges", beforeEdges.size() - removed.size());
    diff.put("stats", stats);
    diff.put("added_edges", added);
    diff.put("removed_edges", removed);
    Json.writePretty(output.resolve("diff.json"), diff);
  }

  private static TreeSet<Edge> uniqueEdges(List<FathomGraph.Edge> edges) {
    TreeSet<Edge> result = new TreeSet<>();
    for (FathomGraph.Edge edge : edges) {
      result.add(new Edge(edge.caller(), edge.callee()));
    }
    return result;
  }
}
