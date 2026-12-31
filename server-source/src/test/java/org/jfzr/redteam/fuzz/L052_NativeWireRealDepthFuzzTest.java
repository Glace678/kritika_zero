/* 【模块职责】直连探测真实 NativeWireCodec.Wire 与 NativeStructuredCodec.SchemaNode.of 深度行为并区分守卫胶囊自测与生产接线状态。
 * 【上游入口与下游输出】在 -Xmx512m -Xss512k 下对 65/128/512/2000/4000/12000 阶梯深度执行探测并输出结构化结论。
 * 【线程模型与不变量】主流程顺序执行探测，额外并发自测验证多线程独立守卫零共享可变状态；支持 --require-wired 集成门禁模式。
 * 【安全修改指南（供人类与轻量 AI 阅读）】接线前后分别执行本测试（接线后追加 --require-wired）确认 0 StackOverflowError 且 <50ms / <=4MiB。
 */

package org.jfzr.redteam.fuzz;

import com.sun.management.ThreadMXBean;
import java.io.InputStream;
import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.redteam.guards.L052_NestedWireDepthGuard;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

public final class L052_NativeWireRealDepthFuzzTest {
  private static final int[] DEPTH_LADDER = {65, 128, 512, 2000, 4000, 12000};
  private static final long MAX_ELAPSED_MS = 50L;
  private static final long MAX_ALLOC_BYTES = 4L * 1024L * 1024L;
  private static final int LIST_TYPE_TAG = 14652;

  private static MethodHandle wireReader;
  private static MethodHandle wireNode;
  private static MethodHandle wireList;
  private static MethodHandle wireInteger;
  private static MethodHandle wireHash;
  private static MethodHandle schemaNodeOf;
  private static MethodHandle nodeStructureFactory;
  private static MethodHandle listStructureFactory;
  private static Class<?> wireClass;
  private static int assertions;

  private L052_NativeWireRealDepthFuzzTest() {}

  public static void main(String[] args) throws Throwable {
    boolean requireWired = parseRequireWired(args);
    initDirectHandles();

    runCapsuleSelfTests();
    boolean wireWired = detectWireGuardField();
    boolean schemaWired = detectSchemaNodeWired();

    System.out.printf(
        "[PROD ENTRY STATUS] NativeWireCodec.Wire=%s, NativeStructuredCodec.SchemaNode.of=%s%n",
        wireWired ? "WIRED" : "UNWIRED", schemaWired ? "WIRED" : "UNWIRED");

    probeRealWireNodeEntry(wireWired);
    probeRealWireListEntry(wireWired);
    probeRealSchemaNodeEntry(schemaWired);

    if (requireWired && (!wireWired || !schemaWired)) {
      throw new AssertionError(
          "Required production wiring missing: wireWired="
              + wireWired
              + ", schemaWired="
              + schemaWired);
    }

    System.out.printf(
        "L052_NativeWireRealDepthFuzzTest PASSED (%d assertions, wireWired=%s, schemaWired=%s)%n",
        assertions, wireWired, schemaWired);
  }

  private static boolean parseRequireWired(String[] args) {
    if (Boolean.getBoolean("l052.requireWired")) {
      return true;
    }
    for (String arg : args) {
      if ("--require-wired".equals(arg)) {
        return true;
      }
    }
    return false;
  }

  private static void initDirectHandles() throws Throwable {
    MethodHandles.Lookup self = MethodHandles.lookup();
    MethodHandles.Lookup protoLookup = MethodHandles.privateLookupIn(NativeWireCodec.class, self);
    wireClass = Class.forName("org.jfzr.protocol.NativeWireCodec$Wire");
    Class<?> structureClass = Class.forName("org.jfzr.protocol.NativeWireCodec$Structure");

    wireReader =
        protoLookup.findStatic(wireClass, "reader", MethodType.methodType(wireClass, byte[].class));
    wireNode =
        protoLookup.findVirtual(
            wireClass, "node", MethodType.methodType(void.class, String.class, structureClass));
    wireList =
        protoLookup.findVirtual(
            wireClass,
            "list",
            MethodType.methodType(void.class, String.class, int.class, structureClass));
    wireInteger =
        protoLookup.findVirtual(
            wireClass,
            "integer",
            MethodType.methodType(long.class, String.class, int.class, boolean.class));
    wireHash =
        protoLookup.findStatic(
            NativeWireCodec.class, "hash", MethodType.methodType(int.class, String.class));

    nodeStructureFactory = buildStructureFactory(protoLookup, self, structureClass, "stepNode");
    listStructureFactory = buildStructureFactory(protoLookup, self, structureClass, "stepList");

    MethodHandles.Lookup structuredLookup =
        MethodHandles.privateLookupIn(NativeStructuredCodec.class, self);
    Class<?> schemaNodeClass = Class.forName("org.jfzr.protocol.NativeStructuredCodec$SchemaNode");
    schemaNodeOf =
        structuredLookup.findStatic(
            schemaNodeClass, "of", MethodType.methodType(schemaNodeClass, Element.class));
  }

  private static MethodHandle buildStructureFactory(
      MethodHandles.Lookup protoLookup,
      MethodHandles.Lookup self,
      Class<?> structureClass,
      String methodName)
      throws Throwable {
    MethodHandle impl =
        self.findStatic(
            L052_NativeWireRealDepthFuzzTest.class,
            methodName,
            MethodType.methodType(void.class, int[].class, Object.class));
    CallSite site =
        LambdaMetafactory.metafactory(
            protoLookup,
            "apply",
            MethodType.methodType(structureClass, int[].class),
            MethodType.methodType(void.class, wireClass),
            impl,
            MethodType.methodType(void.class, wireClass));
    return site.getTarget();
  }

  public static void stepNode(int[] remaining, Object wire) {
    if (remaining[0] <= 0) {
      return;
    }
    remaining[0]--;
    try {
      wireNode.invoke(wire, "n", nodeStructureFactory.invoke(remaining));
    } catch (RuntimeException | Error ex) {
      throw ex;
    } catch (Throwable ex) {
      throw new IllegalStateException("Unexpected wire.node failure", ex);
    }
  }

  public static void stepList(int[] remaining, Object wire) {
    try {
      if (remaining[0] <= 0) {
        wireInteger.invoke(wire, "leaf", 1, false);
        return;
      }
      remaining[0]--;
      wireList.invoke(wire, "n", LIST_TYPE_TAG, listStructureFactory.invoke(remaining));
    } catch (RuntimeException | Error ex) {
      throw ex;
    } catch (Throwable ex) {
      throw new IllegalStateException("Unexpected wire.list failure", ex);
    }
  }

  private static void runCapsuleSelfTests() throws Exception {
    System.out.println("[CAPSULE SELF-TEST] Validating L052_NestedWireDepthGuard independently");
    for (int depth : DEPTH_LADDER) {
      ProbeResult wireRes = measure(() -> runGuardedWireDepth(depth));
      assertControlledRejection("capsule.wire depth=" + depth, wireRes);
      Document doc = buildNestedSchemaDocument(depth);
      ProbeResult domRes =
          measure(
              () ->
                  L052_NestedWireDepthGuard.validateSchemaDomDepth(
                      doc, L052_NestedWireDepthGuard.MAX_DEPTH));
      assertControlledRejection("capsule.dom depth=" + depth, domRes);
    }
    verifyConcurrentGuardSafety();
    verifyProductionSchemasAndRoundTrip();
  }

  private static void runGuardedWireDepth(int targetDepth) {
    L052_NestedWireDepthGuard guard = L052_NestedWireDepthGuard.forPacket();
    for (int level = 1; level <= targetDepth; level++) {
      guard.checkDepth(level);
    }
  }

  private static void verifyConcurrentGuardSafety() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int t = 0; t < 16; t++) {
        tasks.add(L052_NativeWireRealDepthFuzzTest::runSingleThreadGuardCheck);
      }
      for (Future<Boolean> future : pool.invokeAll(tasks)) {
        check(Boolean.TRUE.equals(future.get()), "concurrent guard task succeeded");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static boolean runSingleThreadGuardCheck() {
    L052_NestedWireDepthGuard guard = L052_NestedWireDepthGuard.forPacket();
    for (int d = 1; d <= L052_NestedWireDepthGuard.MAX_DEPTH; d++) {
      if (guard.checkDepth(d) != d) {
        return false;
      }
    }
    Document doc = buildNestedSchemaDocument(128);
    return throwsIllegalArg(() -> guard.checkDepth(L052_NestedWireDepthGuard.MAX_DEPTH + 1))
        && throwsIllegalArg(
            () ->
                L052_NestedWireDepthGuard.validateSchemaDomDepth(
                    doc, L052_NestedWireDepthGuard.MAX_DEPTH));
  }

  private static boolean throwsIllegalArg(Runnable action) {
    try {
      action.run();
      return false;
    } catch (IllegalArgumentException expected) {
      return true;
    }
  }

  private static void verifyProductionSchemasAndRoundTrip() throws Exception {
    Document doc;
    try (InputStream in =
        NativeStructuredCodec.class.getResourceAsStream("/native_structured_schema.xml")) {
      check(in != null, "native_structured_schema.xml present");
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      doc = factory.newDocumentBuilder().parse(in);
    }
    int depth =
        L052_NestedWireDepthGuard.validateSchemaDomDepth(doc, L052_NestedWireDepthGuard.MAX_DEPTH);
    check(depth == 9, "production schema document depth is 9 (got " + depth + ")");
    check(NativeStructuredCodec.opcodes().size() == 117, "117 opcodes loaded");

    for (int opcode : NativeStructuredCodec.opcodes()) {
      Map<String, Object> absent = NativeStructuredCodec.absentState(opcode);
      byte[] encoded = NativeStructuredCodec.encode(opcode, absent);
      NativeWireCodec.Decoded decoded = NativeStructuredCodec.decode(opcode, encoded);
      check(decoded.opcode() == opcode, "opcode round-trip match " + opcode);
      check(decoded.values().equals(absent), "values round-trip match " + opcode);
    }
    System.out.println("  [CAPSULE SELF-TEST] 117/117 NativeStructuredCodec round-trips PASSED");
  }

  private static boolean detectWireGuardField() {
    for (Field field : wireClass.getDeclaredFields()) {
      if (field.getType() == L052_NestedWireDepthGuard.class) {
        return true;
      }
    }
    return false;
  }

  private static boolean detectSchemaNodeWired() {
    Element root = buildNestedSchemaDocument(65).getDocumentElement();
    return measure(() -> invokeRealSchemaNodeElement(root)).outcome == Outcome.ILLEGAL_ARGUMENT;
  }

  private static void probeRealWireNodeEntry(boolean wired) {
    check(measure(() -> invokeRealWireNode(8)).outcome == Outcome.ALLOWED, "Wire.node depth=8");
    check(measure(() -> invokeRealWireNode(64)).outcome == Outcome.ALLOWED, "Wire.node depth=64");
    for (int depth : DEPTH_LADDER) {
      ProbeResult res = measure(() -> invokeRealWireNode(depth));
      verifyProbeOutcome("PROD Wire.node", depth, res, wired);
    }
  }

  private static void probeRealWireListEntry(boolean wired) throws Throwable {
    check(measure(() -> invokeRealWireList(8)).outcome == Outcome.ALLOWED, "Wire.list depth=8");
    check(measure(() -> invokeRealWireList(64)).outcome == Outcome.ALLOWED, "Wire.list depth=64");
    for (int depth : DEPTH_LADDER) {
      byte[] payload = buildNestedListPayload(depth);
      verifyProbeOutcome("PROD Wire.list", depth, measure(() -> invokeRealWireList(depth, payload)), wired);
    }
  }

  private static void probeRealSchemaNodeEntry(boolean wired) {
    Element root8 = buildNestedSchemaDocument(8).getDocumentElement();
    Element root64 = buildNestedSchemaDocument(64).getDocumentElement();
    check(measure(() -> invokeRealSchemaNodeElement(root8)).outcome == Outcome.ALLOWED, "SchemaNode depth=8");
    check(measure(() -> invokeRealSchemaNodeElement(root64)).outcome == Outcome.ALLOWED, "SchemaNode depth=64");
    for (int depth : DEPTH_LADDER) {
      Element root = buildNestedSchemaDocument(depth).getDocumentElement();
      verifyProbeOutcome("PROD SchemaNode.of", depth, measure(() -> invokeRealSchemaNodeElement(root)), wired);
    }
  }

  private static void verifyProbeOutcome(String label, int depth, ProbeResult res, boolean wired) {
    System.out.printf(
        "  [%s | %s] depth=%d outcome=%s elapsedMs=%d allocBytes=%d%n",
        label, wired ? "WIRED" : "UNWIRED", depth, res.outcome, res.elapsedMs, res.allocBytes);
    if (wired) {
      assertControlledRejection(label + " depth=" + depth, res);
    } else {
      check(
          res.outcome == Outcome.ALLOWED || res.outcome == Outcome.STACK_OVERFLOW,
          "unwired " + label + " depth=" + depth + " observed baseline behavior");
    }
  }

  private static void invokeRealWireNode(int depth) {
    try {
      stepNode(new int[] {depth}, wireReader.invoke(new byte[0]));
    } catch (RuntimeException | Error ex) {
      throw ex;
    } catch (Throwable ex) {
      throw new IllegalStateException("Unexpected Wire.node failure", ex);
    }
  }

  private static void invokeRealWireList(int depth) {
    try {
      invokeRealWireList(depth, buildNestedListPayload(depth));
    } catch (RuntimeException | Error ex) {
      throw ex;
    } catch (Throwable ex) {
      throw new IllegalStateException("Unexpected Wire.list failure", ex);
    }
  }

  private static void invokeRealWireList(int depth, byte[] payload) {
    try {
      stepList(new int[] {depth}, wireReader.invoke(payload));
    } catch (RuntimeException | Error ex) {
      throw ex;
    } catch (Throwable ex) {
      throw new IllegalStateException("Unexpected Wire.list failure", ex);
    }
  }

  private static byte[] buildNestedListPayload(int depth) throws Throwable {
    int fieldTag = (int) wireHash.invoke("n");
    byte[] buf = new byte[depth * 8 + 1];
    int pos = 0;
    for (int i = 0; i < depth; i++) {
      buf[pos++] = (byte) (fieldTag & 0xFF);
      buf[pos++] = (byte) ((fieldTag >>> 8) & 0xFF);
      buf[pos++] = (byte) (LIST_TYPE_TAG & 0xFF);
      buf[pos++] = (byte) ((LIST_TYPE_TAG >>> 8) & 0xFF);
      buf[pos++] = 1;
      pos += 3;
    }
    buf[pos] = 42;
    return buf;
  }

  private static void invokeRealSchemaNodeElement(Element root) {
    try {
      schemaNodeOf.invoke(root);
    } catch (RuntimeException | Error ex) {
      throw ex;
    } catch (Throwable ex) {
      throw new IllegalStateException("Unexpected SchemaNode.of failure", ex);
    }
  }

  private static Document buildNestedSchemaDocument(int totalLevels) {
    try {
      DocumentBuilder builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
      Document doc = builder.newDocument();
      Element root = doc.createElement("field");
      root.setAttribute("name", "l1");
      root.setAttribute("kind", totalLevels == 1 ? "scalar" : "object");
      doc.appendChild(root);
      Element current = root;
      for (int level = 2; level <= totalLevels; level++) {
        Element child = doc.createElement("field");
        child.setAttribute("name", "l" + level);
        child.setAttribute("kind", level == totalLevels ? "scalar" : "object");
        current.appendChild(child);
        current = child;
      }
      return doc;
    } catch (Exception ex) {
      throw new IllegalStateException("Cannot build nested schema DOM", ex);
    }
  }

  private static ProbeResult measure(Runnable action) {
    long allocBefore = currentThreadAllocatedBytes();
    long startNanos = System.nanoTime();
    Outcome outcome = Outcome.ALLOWED;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      outcome = Outcome.ILLEGAL_ARGUMENT;
    } catch (StackOverflowError overflow) {
      outcome = Outcome.STACK_OVERFLOW;
    }
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    long allocDelta = Math.max(0L, currentThreadAllocatedBytes() - allocBefore);
    return new ProbeResult(outcome, elapsedMs, allocDelta);
  }

  private static long currentThreadAllocatedBytes() {
    java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    if (bean instanceof ThreadMXBean sunBean && sunBean.isThreadAllocatedMemorySupported()) {
      return sunBean.getCurrentThreadAllocatedBytes();
    }
    Runtime rt = Runtime.getRuntime();
    return rt.totalMemory() - rt.freeMemory();
  }

  private static void assertControlledRejection(String label, ProbeResult res) {
    check(
        res.outcome == Outcome.ILLEGAL_ARGUMENT,
        label + " expected ILLEGAL_ARGUMENT, got " + res.outcome);
    check(res.elapsedMs < MAX_ELAPSED_MS, label + " elapsedMs=" + res.elapsedMs + " (<50ms)");
    check(
        res.allocBytes <= MAX_ALLOC_BYTES,
        label + " allocBytes=" + res.allocBytes + " (<=4 MiB)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L052 real depth probe failed: " + label);
    }
  }

  private enum Outcome {
    ALLOWED,
    ILLEGAL_ARGUMENT,
    STACK_OVERFLOW
  }

  private record ProbeResult(Outcome outcome, long elapsedMs, long allocBytes) {}
}
