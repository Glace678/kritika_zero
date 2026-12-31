/* 【模块职责】验证 L052_NestedWireDepthGuard 的阶梯递归限深、字段预算、容器下界与 117 生产 Schema 回归。
 * 【上游入口与下游输出】独立 main 在 -Xss512k 下压测 65/128/512/4000/12000 层嵌套并校验 native_structured_schema.xml。
 * 【线程模型与不变量】单线程确定性断言，零修改业务数据或存量源码，所有越界用例必须零 StackOverflowError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整限深阈值或新增协议节点后执行本测试确认原版协议全量通过。
 */

package org.jfzr.redteam.fuzz;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.redteam.guards.L052_NestedWireDepthGuard;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class L052_NestedWireDepthGuardTest {
  private static final int[] ADVERSARIAL_DEPTHS = {65, 128, 512, 4000, 12000};
  private static final long MAX_ELAPSED_MS = 50L;
  private static final long MAX_HEAP_DELTA_BYTES = 4L * 1024L * 1024L;

  private static int assertions;

  private L052_NestedWireDepthGuardTest() {}

  public static void main(String[] args) throws Exception {
    testBoundaryDepthAndScopeRestore();
    testAdversarialWireDepthLadder();
    testFieldExpansionBudget();
    testContainerCountValidation();
    testProductionSchemas117();
    testAdversarialSchemaDomDepthLadder();
    testLegitimateProtocolRoundTrip();
    System.out.println("L052_NestedWireDepthGuardTest PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L052 check failed: " + label);
    }
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    } catch (StackOverflowError overflow) {
      throw new AssertionError("Unexpected StackOverflowError for " + label, overflow);
    }
    throw new AssertionError("Expected IllegalArgumentException for " + label);
  }

  private static void testBoundaryDepthAndScopeRestore() {
    L052_NestedWireDepthGuard guard = L052_NestedWireDepthGuard.forPacket();
    check(guard.maxDepth() == 64, "default maxDepth is 64");
    check(guard.maxTotalFields() == 16_384, "default maxTotalFields is 16384");
    check(guard.checkDepth(0) == 0, "depth 0 allowed");
    check(guard.checkDepth(64) == 64, "depth 64 allowed");
    expectIllegalArgument(() -> guard.checkDepth(-1), "negative depth rejected");
    expectIllegalArgument(() -> guard.checkDepth(65), "depth 65 rejected");

    List<L052_NestedWireDepthGuard.Scope> scopes = new ArrayList<>();
    for (int level = 1; level <= 64; level++) {
      scopes.add(guard.openScope());
      check(guard.currentDepth() == level, "currentDepth matches " + level);
    }
    expectIllegalArgument(guard::openScope, "65th nested scope rejected");
    check(guard.currentDepth() == 64, "depth unchanged after rejection");

    for (int i = scopes.size() - 1; i >= 0; i--) {
      scopes.get(i).close();
      scopes.get(i).close();
    }
    check(guard.currentDepth() == 0, "depth restored to 0 after closing scopes");
  }

  private static void testAdversarialWireDepthLadder() {
    for (int targetDepth : ADVERSARIAL_DEPTHS) {
      L052_NestedWireDepthGuard guard = L052_NestedWireDepthGuard.forPacket();
      long heapBefore = usedHeapBytes();
      long startNanos = System.nanoTime();

      expectIllegalArgument(
          () -> traverseGuardedWire(guard, 0, targetDepth),
          "wire depth " + targetDepth + " rejected");

      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
      long heapDelta = Math.max(0L, usedHeapBytes() - heapBefore);
      check(guard.currentDepth() == 0, "depth unwound to 0 for target " + targetDepth);
      check(
          elapsedMs < MAX_ELAPSED_MS,
          "wire depth " + targetDepth + " rejected in " + elapsedMs + "ms (<50ms)");
      check(
          heapDelta <= MAX_HEAP_DELTA_BYTES,
          "wire depth " + targetDepth + " heap delta " + heapDelta + " bytes (<=4 MiB)");
      System.out.printf(
          "  [WIRE LADDER] depth=%d rejected in %d ms, heapDelta=%d bytes%n",
          targetDepth, elapsedMs, heapDelta);
    }
  }

  private static void traverseGuardedWire(
      L052_NestedWireDepthGuard guard, int currentLevel, int targetDepth) {
    if (currentLevel >= targetDepth) {
      return;
    }
    try (L052_NestedWireDepthGuard.Scope scope = guard.openScope()) {
      check(scope.depth() == currentLevel + 1, "scope depth matches recursion level");
      guard.recordField();
      traverseGuardedWire(guard, currentLevel + 1, targetDepth);
    }
  }

  private static void testFieldExpansionBudget() {
    L052_NestedWireDepthGuard guard = L052_NestedWireDepthGuard.forPacket();
    guard.recordFields(L052_NestedWireDepthGuard.MAX_TOTAL_FIELDS);
    check(guard.totalFields() == 16_384, "exact 16384 fields allowed");
    check(guard.remainingFields() == 0, "remainingFields is 0");
    expectIllegalArgument(guard::recordField, "16385th field rejected");
    expectIllegalArgument(() -> guard.recordFields(-1), "negative field increment rejected");

    L052_NestedWireDepthGuard tight = L052_NestedWireDepthGuard.withLimits(64, 100);
    tight.recordFields(90);
    check(
        tight.validateContainerCountWithBudget(10, 40, 4, 65_535) == 10,
        "container fitting field budget allowed");
    expectIllegalArgument(
        () -> tight.validateContainerCountWithBudget(11, 44, 4, 65_535),
        "container exceeding field budget rejected");
  }

  private static void testContainerCountValidation() {
    check(
        L052_NestedWireDepthGuard.validateContainerCount(0, 0, 4, 65_535) == 0,
        "empty container at buffer end allowed");
    check(
        L052_NestedWireDepthGuard.validateContainerCount(10, 40, 4, 65_535) == 10,
        "exact byte budget container allowed");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateContainerCount(11, 40, 4, 65_535),
        "contradictory container count exceeding remaining bytes rejected");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateContainerCount(65_536, 1_000_000, 1, 65_535),
        "count exceeding maxElements rejected");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateContainerCount(-1, 100, 4, 65_535),
        "negative container count rejected");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateContainerCount(Integer.MAX_VALUE, 1024, 4, 65_535),
        "overflow container count rejected");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateContainerCount(0, -1, 4, 65_535),
        "negative remainingBytes rejected");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateContainerCount(0, 10, 0, 65_535),
        "zero minBytesPerElement rejected");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateContainerCount(0, 10, 4, -1),
        "negative maxElements rejected");
  }

  private static void testProductionSchemas117() throws Exception {
    Document doc;
    try (InputStream input =
        NativeStructuredCodec.class.getResourceAsStream("/native_structured_schema.xml")) {
      check(input != null, "native_structured_schema.xml resource present");
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      doc = factory.newDocumentBuilder().parse(input);
    }

    Element root = doc.getDocumentElement();
    int rootDepth = L052_NestedWireDepthGuard.validateSchemaTreeDepth(root);
    int docDepth =
        L052_NestedWireDepthGuard.validateSchemaTreeDepth(doc, L052_NestedWireDepthGuard.MAX_DEPTH);
    check(rootDepth == 9, "root <protocols> max depth is 9 (got " + rootDepth + ")");
    check(docDepth == 9, "Document node max depth is 9 (got " + docDepth + ")");

    int protocolCount = 0;
    int maxProtocolDepth = 0;
    Map<Integer, Integer> depthByOpcode = new LinkedHashMap<>();
    for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element el && "protocol".equals(el.getTagName())) {
        protocolCount++;
        int opcode = Integer.parseInt(el.getAttribute("opcode"));
        int protoDepth =
            L052_NestedWireDepthGuard.validateSchemaTreeDepth(
                el, L052_NestedWireDepthGuard.MAX_DEPTH);
        depthByOpcode.put(opcode, protoDepth);
        if (protoDepth > maxProtocolDepth) {
          maxProtocolDepth = protoDepth;
        }
      }
    }

    check(protocolCount == 117, "expected 117 protocols in schema (got " + protocolCount + ")");
    check(maxProtocolDepth == 8, "max single protocol depth is 8 (got " + maxProtocolDepth + ")");
    check(depthByOpcode.getOrDefault(2862, -1) == 8, "opcode 2862 depth is 8");
    check(depthByOpcode.getOrDefault(46965, -1) == 6, "opcode 46965 depth is 6");
    System.out.printf(
        "  [SCHEMA REGRESSION] 117/117 protocols passed (rootDepth=%d, maxProtoDepth=%d)%n",
        rootDepth, maxProtocolDepth);
  }

  private static void testAdversarialSchemaDomDepthLadder() throws Exception {
    DocumentBuilder builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();

    Element depth64 = buildNestedSchemaElement(builder.newDocument(), 64);
    check(
        L052_NestedWireDepthGuard.validateSchemaTreeDepth(depth64, 64) == 64,
        "schema depth 64 allowed");

    for (int targetDepth : ADVERSARIAL_DEPTHS) {
      Element deepRoot = buildNestedSchemaElement(builder.newDocument(), targetDepth);
      long heapBefore = usedHeapBytes();
      long startNanos = System.nanoTime();

      expectIllegalArgument(
          () ->
              L052_NestedWireDepthGuard.validateSchemaTreeDepth(
                  deepRoot, L052_NestedWireDepthGuard.MAX_DEPTH),
          "schema DOM depth " + targetDepth + " rejected");

      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
      long heapDelta = Math.max(0L, usedHeapBytes() - heapBefore);
      check(
          elapsedMs < MAX_ELAPSED_MS,
          "schema depth " + targetDepth + " rejected in " + elapsedMs + "ms (<50ms)");
      check(
          heapDelta <= MAX_HEAP_DELTA_BYTES,
          "schema depth " + targetDepth + " heap delta " + heapDelta + " bytes (<=4 MiB)");
      System.out.printf(
          "  [SCHEMA LADDER] depth=%d rejected in %d ms, heapDelta=%d bytes%n",
          targetDepth, elapsedMs, heapDelta);
    }

    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateSchemaTreeDepth(null, 64),
        "null schema root rejected");
    expectIllegalArgument(
        () -> L052_NestedWireDepthGuard.validateSchemaTreeDepth(depth64, 0),
        "zero maxDepth rejected");
  }

  private static Element buildNestedSchemaElement(Document doc, int totalLevels) {
    Element root = doc.createElement("field");
    Element current = root;
    for (int level = 2; level <= totalLevels; level++) {
      Element child = doc.createElement("field");
      current.appendChild(child);
      current = child;
    }
    return root;
  }

  private static void testLegitimateProtocolRoundTrip() {
    check(NativeStructuredCodec.opcodes().size() == 117, "NativeStructuredCodec loads 117 opcodes");
    int[] sampleOpcodes = {49034, 61256, 15240, 105, 58553};
    for (int opcode : sampleOpcodes) {
      Map<String, Object> absent = NativeStructuredCodec.absentState(opcode);
      byte[] encoded = NativeStructuredCodec.encode(opcode, absent);
      NativeWireCodec.Decoded decoded = NativeStructuredCodec.decode(opcode, encoded);
      check(decoded.opcode() == opcode, "round-trip opcode matches " + opcode);
      check(decoded.values().equals(absent), "round-trip values match for opcode " + opcode);
    }
  }

  private static long usedHeapBytes() {
    Runtime rt = Runtime.getRuntime();
    return rt.totalMemory() - rt.freeMemory();
  }
}
