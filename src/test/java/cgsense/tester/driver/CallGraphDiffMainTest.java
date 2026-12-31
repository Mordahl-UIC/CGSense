package cgsense.tester.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CallGraphDiffMainTest {
  @Test
  void comparesEdgesBySignatureNotNumericId(@TempDir Path dir) throws Exception {
    Path before = dir.resolve("before.json");
    Path after = dir.resolve("after.json");
    Files.writeString(
        before, graphJson(1, "demo.Calculator#calculate()I", 2, "demo.Calculator#normalize(I)I"));
    Files.writeString(
        after, graphJson(7, "demo.Calculator#calculate()I", 4, "demo.Calculator#normalize(I)I"));

    Map<String, Object> diff = CallGraphDiffMain.buildDiff(before, after);
    @SuppressWarnings("unchecked")
    Map<String, Object> stats = (Map<String, Object>) diff.get("stats");

    assertEquals(1, stats.get("unchanged_edges"));
    assertEquals(0, stats.get("added_edges"));
    assertEquals(0, stats.get("removed_edges"));
    JsonNode diffJson = Json.MAPPER.valueToTree(diff);
    assertFalse(diffJson.path("test_context_diff").path("available").asBoolean());
  }

  @Test
  void reportsTestSpecificChangesWhenAggregateEdgesAreUnchanged(@TempDir Path dir)
      throws Exception {
    Path before = dir.resolve("before.json");
    Path after = dir.resolve("after.json");
    Files.writeString(
        before,
        """
        {
          "nodes": [
            {"id": 1, "signature": "a"}, {"id": 2, "signature": "b"},
            {"id": 3, "signature": "c"}
          ],
          "contexts": [
            {"id": 0, "name": "<unattributed>", "kind": "none"},
            {"id": 10, "name": "Test#changed", "kind": "test", "status": "passed"},
            {"id": 20, "name": "Test#unchanged", "kind": "test", "status": "passed"},
            {"id": 30, "name": "Test#removed", "kind": "test", "status": "passed"},
            {"id": 40, "name": "Test#fixture", "kind": "fixture"}
          ],
          "edges": [
            [10, 1, 2, 2, 1, [1, 1]], [20, 1, 2, 2, 1, [1, 1]],
            [20, 1, 3, 2, 1, [1, 1]], [40, 1, 2, 2, 1, [1, 1]],
            [0, 1, 2, 2, 1, [1, 1]]
          ],
          "aggregate_edges": [[1, 2], [1, 3]]
        }
        """);
    Files.writeString(
        after,
        """
        {
          "nodes": [
            {"id": 9, "signature": "c"}, {"id": 7, "signature": "a"},
            {"id": 4, "signature": "b"}
          ],
          "contexts": [
            {"id": 0, "name": "<unattributed>", "kind": "none"},
            {"id": 2, "name": "Test#unchanged", "kind": "test", "status": "passed"},
            {"id": 5, "name": "Test#changed", "kind": "test", "status": "passed"},
            {"id": 3, "name": "Test#added", "kind": "test", "status": "skipped"},
            {"id": 40, "name": "Test#fixture", "kind": "fixture"}
          ],
          "edges": [
            [5, 7, 9, 1, 0.5, [1, 0]], [2, 7, 4, 2, 2, [2, 2]],
            [2, 7, 9, 2, 1, [1, 1]]
          ],
          "aggregate_edges": [[7, 4], [7, 9]]
        }
        """);

    JsonNode diff = Json.MAPPER.valueToTree(CallGraphDiffMain.buildDiff(before, after));
    assertEquals(1, diff.path("schema_version").asInt());
    assertEquals(2, diff.path("stats").path("unchanged_edges").asInt());
    assertTrue(diff.path("added_edges").isEmpty());
    assertTrue(diff.path("removed_edges").isEmpty());

    JsonNode contextDiff = diff.path("test_context_diff");
    assertTrue(contextDiff.path("available").asBoolean());
    JsonNode stats = contextDiff.path("stats");
    assertEquals(3, stats.path("before_contexts").asInt());
    assertEquals(3, stats.path("after_contexts").asInt());
    assertEquals(2, stats.path("shared_contexts").asInt());
    assertEquals(1, stats.path("added_contexts").asInt());
    assertEquals(1, stats.path("removed_contexts").asInt());
    assertEquals(1, stats.path("changed_shared_contexts").asInt());
    assertEquals(1, stats.path("unchanged_shared_contexts").asInt());
    assertEquals(3, stats.path("before_edges").asInt());
    assertEquals(3, stats.path("after_edges").asInt());
    assertEquals(1, stats.path("added_edges").asInt());
    assertEquals(1, stats.path("removed_edges").asInt());
    assertEquals(2, stats.path("unchanged_edges").asInt());

    JsonNode contexts = contextDiff.path("contexts");
    assertEquals(3, contexts.size());
    JsonNode changed = contexts.get(1);
    assertEquals("Test#changed", changed.path("context").asText());
    assertEquals("shared", changed.path("context_status").asText());
    assertEquals("passed", changed.path("before_status").asText());
    assertEquals("passed", changed.path("after_status").asText());
    JsonNode added = changed.path("added_edges").get(0);
    JsonNode removed = changed.path("removed_edges").get(0);
    assertEquals("a", added.path("caller").asText());
    assertEquals("c", added.path("callee").asText());
    assertFalse(added.path("stable").asBoolean());
    assertEquals(1, added.path("runs_seen").asInt());
    assertEquals(0, added.path("counts_per_run").get(1).asInt());
    assertEquals("a", removed.path("caller").asText());
    assertEquals("b", removed.path("callee").asText());
    assertTrue(removed.path("stable").asBoolean());
    assertEquals(2, removed.path("runs_seen").asInt());

    assertEquals("added", contexts.get(0).path("context_status").asText());
    assertTrue(contexts.get(0).path("before_status").isNull());
    assertEquals("skipped", contexts.get(0).path("after_status").asText());
    assertEquals("removed", contexts.get(2).path("context_status").asText());
    assertTrue(contexts.get(2).path("after_status").isNull());
  }

  @Test
  void rejectsUnknownContextReferences(@TempDir Path dir) throws Exception {
    Path before = dir.resolve("before.json");
    Path after = dir.resolve("after.json");
    String graph =
        """
        {
          "nodes": [{"id": 1, "signature": "a"}, {"id": 2, "signature": "b"}],
          "contexts": [{"id": 1, "name": "Test#case", "kind": "test"}],
          "edges": [[1, 1, 2, 1, 1, [1]]],
          "aggregate_edges": [[1, 2]]
        }
        """;
    Files.writeString(before, graph);
    Files.writeString(after, graph.replace("[[1, 1, 2, 1, 1, [1]]]", "[[9, 1, 2, 1, 1, [1]]]"));
    assertThrows(IOException.class, () -> CallGraphDiffMain.buildDiff(before, after));
  }

  @Test
  void rejectsIncompleteRecordingsOnEitherSide(@TempDir Path dir) throws Exception {
    Path complete = dir.resolve("complete.json");
    Path partial = dir.resolve("partial.json");
    String graph = graphJson(1, "a", 2, "b");
    Files.writeString(complete, graph);
    Files.writeString(partial, "{\"stats\":{\"recording_complete\":false}," + graph.substring(1));
    assertThrows(IOException.class, () -> CallGraphDiffMain.buildDiff(complete, partial));
    assertThrows(IOException.class, () -> CallGraphDiffMain.buildDiff(partial, complete));
    Files.writeString(partial, "{\"stats\":{\"incomplete_dumps\":1}," + graph.substring(1));
    assertThrows(IOException.class, () -> CallGraphDiffMain.buildDiff(complete, partial));
  }

  private static String graphJson(int callerId, String caller, int calleeId, String callee) {
    return "{\"nodes\":[{\"id\":"
        + callerId
        + ",\"signature\":\""
        + caller
        + "\"},{\"id\":"
        + calleeId
        + ",\"signature\":\""
        + callee
        + "\"}],\"aggregate_edges\":[["
        + callerId
        + ","
        + calleeId
        + "]]}";
  }
}
