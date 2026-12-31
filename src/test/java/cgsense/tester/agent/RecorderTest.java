package cgsense.tester.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RecorderTest {
  @Test
  void recordsNestedMethodCalls() {
    int outer = Recorder.registerMethod("demo/Nested", "outer", "()V", 0);
    int inner = Recorder.registerMethod("demo/Nested", "inner", "()V", 0);
    long before = edgeCount(Recorder.snapshot(), 0, outer, inner);

    Recorder.enter(outer);
    Recorder.enter(inner);
    Recorder.exit();
    Recorder.exit();

    assertEquals(before + 1, edgeCount(Recorder.snapshot(), 0, outer, inner));
  }

  @Test
  void countsRepeatedCalls() {
    int caller = Recorder.registerMethod("demo/Repeated", "caller", "()V", 0);
    int callee = Recorder.registerMethod("demo/Repeated", "callee", "()V", 0);
    long before = edgeCount(Recorder.snapshot(), 0, caller, callee);

    Recorder.enter(caller);
    for (int i = 0; i < 3; i++) {
      Recorder.enter(callee);
      Recorder.exit();
    }
    Recorder.exit();

    assertEquals(before + 3, edgeCount(Recorder.snapshot(), 0, caller, callee));
  }

  @Test
  void attributesCallsToCurrentTest() {
    int test = Recorder.registerMethod("demo/CalculatorTest", "calculates", "()V", 0);
    int target = Recorder.registerMethod("demo/Calculator", "calculate", "()I", 0);
    String runtimeClass = "demo.CalculatorTest" + test;

    Recorder.enterTest(runtimeClass, test, Recorder.KIND_TEST);
    Recorder.enter(target);
    Recorder.exit();
    Recorder.exitTest();

    Recorder.Snapshot snapshot = Recorder.snapshot();
    int context = contextId(snapshot, runtimeClass, "calculates", Recorder.KIND_TEST);
    assertEquals(1, edgeCount(snapshot, context, test, target));
  }

  @Test
  void exitTestClearsLeakedFrames() {
    int test = Recorder.registerMethod("demo/LeakTest", "leaks", "()V", 0);
    int leaked = Recorder.registerMethod("demo/LeakTest", "leaked", "()V", 0);
    int afterward = Recorder.registerMethod("demo/LeakTest", "afterward", "()V", 0);
    Recorder.Snapshot before = Recorder.snapshot();

    Recorder.enterTest("demo.LeakTest" + test, test, Recorder.KIND_TEST);
    Recorder.enter(leaked);
    Recorder.exitTest();
    Recorder.enter(afterward);
    Recorder.exit();

    Recorder.Snapshot after = Recorder.snapshot();
    assertEquals(edgeCount(before, 0, 0, afterward) + 1, edgeCount(after, 0, 0, afterward));
    assertEquals(edgeCount(before, 0, leaked, afterward), edgeCount(after, 0, leaked, afterward));
  }

  @Test
  void keepsRecorderStacksThreadLocal() throws Exception {
    int mainMethod = Recorder.registerMethod("demo/Threads", "mainThread", "()V", 0);
    int workerMethod = Recorder.registerMethod("demo/Threads", "workerThread", "()V", 0);
    Recorder.Snapshot before = Recorder.snapshot();

    Recorder.enter(mainMethod);
    Thread worker =
        new Thread(
            () -> {
              Recorder.enter(workerMethod);
              Recorder.exit();
            });
    worker.start();
    worker.join();
    Recorder.exit();

    Recorder.Snapshot after = Recorder.snapshot();
    assertEquals(edgeCount(before, 0, 0, workerMethod) + 1, edgeCount(after, 0, 0, workerMethod));
    assertEquals(
        edgeCount(before, 0, mainMethod, workerMethod),
        edgeCount(after, 0, mainMethod, workerMethod));
  }

  @Test
  void registersMethodsWithUniqueIds() {
    int firstAccess = 0x0001;
    int secondAccess = 0x0009;

    int first = Recorder.registerMethod("demo/Calculator", "calculate", "(I)I", firstAccess);
    int second = Recorder.registerMethod("demo/Calculator", "reset", "()V", secondAccess);
    Recorder.Snapshot snapshot = Recorder.snapshot();

    assertTrue(first > 0);
    assertNotEquals(first, second);

    assertEquals("demo/Calculator", snapshot.methods[first][0]);
    assertEquals("calculate", snapshot.methods[first][1]);
    assertEquals("(I)I", snapshot.methods[first][2]);
    assertEquals(firstAccess, snapshot.methodAccess[first]);

    assertEquals("demo/Calculator", snapshot.methods[second][0]);
    assertEquals("reset", snapshot.methods[second][1]);
    assertEquals("()V", snapshot.methods[second][2]);
    assertEquals(secondAccess, snapshot.methodAccess[second]);
  }

  private static int contextId(
      Recorder.Snapshot snapshot, String runtimeClass, String method, int kind) {
    for (int i = 0; i < snapshot.contexts.length; i++) {
      String[] context = snapshot.contexts[i];
      if (context[0].equals(runtimeClass)
          && context[1].equals(method)
          && context[2].equals(Integer.toString(kind))) {
        return i;
      }
    }
    throw new AssertionError("context not found");
  }

  private static long edgeCount(Recorder.Snapshot snapshot, int context, int caller, int callee) {
    for (int i = 0; i < snapshot.edgeKeys.length; i++) {
      long key = snapshot.edgeKeys[i];
      if (Recorder.edgeContext(key) == context
          && Recorder.edgeCaller(key) == caller
          && Recorder.edgeCallee(key) == callee) {
        return snapshot.edgeCounts[i];
      }
    }
    return 0;
  }
}
