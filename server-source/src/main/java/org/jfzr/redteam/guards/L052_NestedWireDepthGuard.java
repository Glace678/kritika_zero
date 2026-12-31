/* 【模块职责】提供结构化二进制协议的递归限深、字段展开预算、容器计数下界及 XML Schema 深度预检守卫。
 * 【上游入口与下游输出】供 NativeWireCodec.Wire 与 NativeStructuredCodec 接线调用；越界时统一抛出 IllegalArgumentException。
 * 【线程模型与不变量】每个解码包独立持有单包作用域实例（非跨线程共享）；静态校验方法无共享可变状态、线程安全。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或校验逻辑后运行 python3 server-source/build.py 与 L052_NestedWireDepthGuardTest。
 */

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.Deque;
import org.w3c.dom.Document;
import org.w3c.dom.Node;

public final class L052_NestedWireDepthGuard {
  public static final int MAX_DEPTH = 64;
  public static final int MAX_TOTAL_FIELDS = 16_384;
  public static final int MAX_CONTAINER_ELEMENTS = 65_535;

  private final int maxDepth;
  private final int maxTotalFields;
  private int currentDepth;
  private int totalFields;

  public L052_NestedWireDepthGuard() {
    this(MAX_DEPTH, MAX_TOTAL_FIELDS);
  }

  public L052_NestedWireDepthGuard(int maxDepth, int maxTotalFields) {
    if (maxDepth < 1) {
      throw new IllegalArgumentException("maxDepth must be >= 1: " + maxDepth);
    }
    if (maxTotalFields < 1) {
      throw new IllegalArgumentException("maxTotalFields must be >= 1: " + maxTotalFields);
    }
    this.maxDepth = maxDepth;
    this.maxTotalFields = maxTotalFields;
  }

  public static L052_NestedWireDepthGuard forPacket() {
    return new L052_NestedWireDepthGuard();
  }

  public static L052_NestedWireDepthGuard withLimits(int maxDepth, int maxTotalFields) {
    return new L052_NestedWireDepthGuard(maxDepth, maxTotalFields);
  }

  public int maxDepth() {
    return this.maxDepth;
  }

  public int maxTotalFields() {
    return this.maxTotalFields;
  }

  public int currentDepth() {
    return this.currentDepth;
  }

  public int totalFields() {
    return this.totalFields;
  }

  public int remainingDepth() {
    return this.maxDepth - this.currentDepth;
  }

  public int remainingFields() {
    return this.maxTotalFields - this.totalFields;
  }

  /**
   * Validates an explicit candidate depth against the guard's maximum depth limit. Suitable for
   * 1-line wiring in {@code NativeWireCodec.Wire} child constructors.
   */
  public int checkDepth(int candidateDepth) {
    if (candidateDepth < 0) {
      throw new IllegalArgumentException("Wire nesting depth must be >= 0: " + candidateDepth);
    }
    if (candidateDepth > this.maxDepth) {
      throw new IllegalArgumentException(
          "Wire nesting depth limit exceeded: " + candidateDepth + " > " + this.maxDepth);
    }
    return candidateDepth;
  }

  public int enterNested() {
    int nextDepth = this.currentDepth + 1;
    checkDepth(nextDepth);
    this.currentDepth = nextDepth;
    return nextDepth;
  }

  public void exitNested() {
    if (this.currentDepth <= 0) {
      throw new IllegalStateException("Cannot exit nested wire scope at depth 0");
    }
    this.currentDepth--;
  }

  public Scope openScope() {
    enterNested();
    return new Scope(this);
  }

  public int recordField() {
    return recordFields(1);
  }

  public int recordFields(int count) {
    if (count < 0) {
      throw new IllegalArgumentException("Field count increment must be >= 0: " + count);
    }
    long projected = (long) this.totalFields + count;
    if (projected > this.maxTotalFields) {
      throw new IllegalArgumentException(
          "Wire field expansion budget exceeded: " + projected + " > " + this.maxTotalFields);
    }
    this.totalFields = (int) projected;
    return this.totalFields;
  }

  public void enterNode() {
    enterNested();
    try {
      recordField();
    } catch (IllegalArgumentException failure) {
      this.currentDepth--;
      throw failure;
    }
  }

  public int validateContainerCountWithBudget(
      long count, int remainingBytes, int minBytesPerElement, int maxElements) {
    int validated = validateContainerCount(count, remainingBytes, minBytesPerElement, maxElements);
    long projectedFields = (long) this.totalFields + validated;
    if (projectedFields > this.maxTotalFields) {
      throw new IllegalArgumentException(
          "Container expansion exceeds field budget: "
              + projectedFields
              + " > "
              + this.maxTotalFields);
    }
    return validated;
  }

  public static int validateContainerCount(
      long count, int remainingBytes, int minBytesPerElement) {
    return validateContainerCount(
        count, remainingBytes, minBytesPerElement, MAX_CONTAINER_ELEMENTS);
  }

  /**
   * Validates a wire container element count against an explicit upper bound and the physical lower
   * bound implied by {@code remainingBytes} and {@code minBytesPerElement}.
   */
  public static int validateContainerCount(
      long count, int remainingBytes, int minBytesPerElement, int maxElements) {
    if (remainingBytes < 0) {
      throw new IllegalArgumentException("Remaining bytes must be >= 0: " + remainingBytes);
    }
    if (minBytesPerElement < 1) {
      throw new IllegalArgumentException("minBytesPerElement must be >= 1: " + minBytesPerElement);
    }
    if (maxElements < 0) {
      throw new IllegalArgumentException("maxElements must be >= 0: " + maxElements);
    }
    if (count < 0L) {
      throw new IllegalArgumentException("Container count must be >= 0: " + count);
    }
    if (count > maxElements) {
      throw new IllegalArgumentException(
          "Container count exceeds maxElements: " + count + " > " + maxElements);
    }
    long maxPossibleByBytes = remainingBytes / (long) minBytesPerElement;
    if (count > maxPossibleByBytes) {
      throw new IllegalArgumentException(
          "Container count "
              + count
              + " exceeds remaining byte budget ("
              + remainingBytes
              + " bytes, min "
              + minBytesPerElement
              + " bytes/element)");
    }
    return (int) count;
  }

  public static int validateSchemaDomDepth(Node root) {
    return validateSchemaTreeDepth(root, MAX_DEPTH);
  }

  public static int validateSchemaDomDepth(Node root, int maxDepth) {
    return validateSchemaTreeDepth(root, maxDepth);
  }

  public static int validateSchemaTreeDepth(Node root) {
    return validateSchemaTreeDepth(root, MAX_DEPTH);
  }

  /**
   * Iteratively validates the maximum element nesting depth of an XML Schema DOM subtree. Uses an
   * explicit stack so arbitrarily deep adversarial trees cannot trigger {@link StackOverflowError}.
   */
  public static int validateSchemaTreeDepth(Node root, int maxDepth) {
    if (root == null) {
      throw new IllegalArgumentException("Schema root node must not be null");
    }
    if (maxDepth < 1) {
      throw new IllegalArgumentException("maxDepth must be >= 1: " + maxDepth);
    }
    Node start = resolveStartElement(root);
    if (start == null) {
      return 0;
    }

    Deque<NodeDepth> stack = new ArrayDeque<>();
    stack.push(new NodeDepth(start, 1));
    int maxObserved = 0;

    while (!stack.isEmpty()) {
      NodeDepth current = stack.pop();
      if (current.depth > maxObserved) {
        maxObserved = current.depth;
      }
      pushChildElements(current.node, current.depth + 1, maxDepth, stack);
    }
    return maxObserved;
  }

  private static Node resolveStartElement(Node root) {
    if (root.getNodeType() == Node.DOCUMENT_NODE) {
      return ((Document) root).getDocumentElement();
    }
    if (root.getNodeType() != Node.ELEMENT_NODE) {
      throw new IllegalArgumentException(
          "Schema root must be an Element or Document node, got type " + root.getNodeType());
    }
    return root;
  }

  private static void pushChildElements(
      Node parent, int nextDepth, int maxDepth, Deque<NodeDepth> stack) {
    for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child.getNodeType() != Node.ELEMENT_NODE) {
        continue;
      }
      if (nextDepth > maxDepth) {
        throw new IllegalArgumentException(
            "Schema nesting depth limit exceeded: " + nextDepth + " > " + maxDepth);
      }
      stack.push(new NodeDepth(child, nextDepth));
    }
  }

  private record NodeDepth(Node node, int depth) {}

  public static final class Scope implements AutoCloseable {
    private final L052_NestedWireDepthGuard guard;
    private final int depth;
    private boolean closed;

    private Scope(L052_NestedWireDepthGuard guard) {
      this.guard = guard;
      this.depth = guard.currentDepth;
    }

    public int depth() {
      return this.depth;
    }

    @Override
    public void close() {
      if (!this.closed) {
        this.closed = true;
        this.guard.exitNested();
      }
    }
  }
}
