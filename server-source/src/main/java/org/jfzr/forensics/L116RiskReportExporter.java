// 【模块职责】提供零依赖、纯只读、字节级确定性的 L116 风险报告与可解释证据子图 JSON 导出器。
// 【上游入口与下游输出】接收内存态 RiskReport 与 ExportOptions，输出符合 RFC 8259 的确定性 JSON 字符串。
// 【线程模型与不变量】无状态纯函数式导出，绝对不调用执法写库或任何 SQL，重复导出同一输入字节级一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入写库依赖或第三方 JSON 库；变更后运行 server-source/build.py 与 L116RiskReportExporterTest。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Zero-dependency, strictly read-only deterministic JSON exporter for L116 risk reports and
 * explainable evidence subgraphs.
 */
public final class L116RiskReportExporter {
  public static final String SCHEMA_VERSION = "l116.risk-report.v1";
  public static final int DEFAULT_MAX_NODES = 256;
  public static final int DEFAULT_MAX_EDGES = 512;
  public static final int DEFAULT_DECIMAL_PLACES = 6;

  private static final Comparator<AccountRisk> ACCOUNT_ORDER =
      Comparator.comparingDouble(AccountRisk::riskScore)
          .reversed()
          .thenComparing(AccountRisk::accountId);

  private static final Comparator<EvidenceNode> NODE_PRIORITY =
      Comparator.comparingDouble(EvidenceNode::riskScore)
          .reversed()
          .thenComparing(Comparator.comparingDouble(EvidenceNode::taintRatio).reversed())
          .thenComparing(EvidenceNode::accountId);

  private static final Comparator<EvidenceNode> NODE_OUTPUT_ORDER =
      Comparator.comparing(EvidenceNode::accountId);

  private static final Comparator<EvidenceEdge> EDGE_PRIORITY =
      Comparator.comparingLong(EvidenceEdge::amount)
          .reversed()
          .thenComparing(Comparator.comparingLong(EvidenceEdge::taintedAmount).reversed())
          .thenComparingLong(EvidenceEdge::timestampMs)
          .thenComparing(EvidenceEdge::sourceAccountId)
          .thenComparing(EvidenceEdge::targetAccountId)
          .thenComparing(EvidenceEdge::channel)
          .thenComparing(EvidenceEdge::edgeId);

  private static final Comparator<EvidenceEdge> EDGE_OUTPUT_ORDER =
      Comparator.comparingLong(EvidenceEdge::timestampMs)
          .thenComparing(EvidenceEdge::sourceAccountId)
          .thenComparing(EvidenceEdge::targetAccountId)
          .thenComparing(EvidenceEdge::channel)
          .thenComparing(Comparator.comparingLong(EvidenceEdge::amount).reversed())
          .thenComparing(EvidenceEdge::edgeId);

  private L116RiskReportExporter() {}

  public enum RiskLevel {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL
  }

  public record ExportOptions(int maxNodes, int maxEdges, int decimalPlaces) {
    public ExportOptions {
      if (maxNodes < 0) {
        throw new IllegalArgumentException("maxNodes must be >= 0");
      }
      if (maxEdges < 0) {
        throw new IllegalArgumentException("maxEdges must be >= 0");
      }
      if (decimalPlaces < 0 || decimalPlaces > 9) {
        throw new IllegalArgumentException("decimalPlaces must be in [0, 9]");
      }
    }

    public static ExportOptions defaults() {
      return new ExportOptions(DEFAULT_MAX_NODES, DEFAULT_MAX_EDGES, DEFAULT_DECIMAL_PLACES);
    }
  }

  public record AccountRisk(
      String accountId,
      double riskScore,
      double taintRatio,
      RiskLevel riskLevel,
      List<String> matchedOperators,
      long taintedGold,
      long totalGold) {
    public AccountRisk {
      Objects.requireNonNull(accountId, "accountId");
      requireFinite("riskScore", riskScore);
      requireFinite("taintRatio", taintRatio);
      requireNonNegative("taintedGold", taintedGold);
      requireNonNegative("totalGold", totalGold);
      riskLevel = riskLevel == null ? RiskLevel.LOW : riskLevel;
      matchedOperators = normalizeOperators(matchedOperators);
    }
  }

  public record EvidenceNode(
      String accountId,
      String role,
      double riskScore,
      double taintRatio,
      RiskLevel riskLevel,
      long totalInflow,
      long totalOutflow,
      List<String> matchedOperators) {
    public EvidenceNode {
      Objects.requireNonNull(accountId, "accountId");
      requireFinite("riskScore", riskScore);
      requireFinite("taintRatio", taintRatio);
      requireNonNegative("totalInflow", totalInflow);
      requireNonNegative("totalOutflow", totalOutflow);
      role = (role == null || role.isBlank()) ? "UNKNOWN" : role;
      riskLevel = riskLevel == null ? RiskLevel.LOW : riskLevel;
      matchedOperators = normalizeOperators(matchedOperators);
    }
  }

  public record EvidenceEdge(
      String edgeId,
      String sourceAccountId,
      String targetAccountId,
      String channel,
      long amount,
      long taintedAmount,
      long timestampMs,
      String operatorTag) {
    public EvidenceEdge {
      Objects.requireNonNull(sourceAccountId, "sourceAccountId");
      Objects.requireNonNull(targetAccountId, "targetAccountId");
      requireNonNegative("amount", amount);
      requireNonNegative("taintedAmount", taintedAmount);
      edgeId = edgeId == null ? "" : edgeId;
      channel = (channel == null || channel.isBlank()) ? "UNKNOWN" : channel;
      operatorTag = operatorTag == null ? "" : operatorTag;
    }
  }

  public record RiskReport(
      String reportId,
      long generatedAtMs,
      long analysisElapsedMs,
      List<AccountRisk> accounts,
      List<EvidenceNode> nodes,
      List<EvidenceEdge> edges) {
    public RiskReport {
      reportId = reportId == null ? "" : reportId;
      requireNonNegative("analysisElapsedMs", analysisElapsedMs);
      accounts = copyNonNull(accounts, "accounts");
      nodes = copyNonNull(nodes, "nodes");
      edges = copyNonNull(edges, "edges");
    }
  }

  private record PrunedSubgraph(
      List<EvidenceNode> nodes,
      List<EvidenceEdge> edges,
      boolean nodesTruncated,
      boolean edgesTruncated) {}

  public static String toJson(RiskReport report) {
    return toJson(report, ExportOptions.defaults());
  }

  public static String toJson(RiskReport report, ExportOptions options) {
    Objects.requireNonNull(report, "report");
    ExportOptions resolved = options == null ? ExportOptions.defaults() : options;

    List<AccountRisk> sortedAccounts = new ArrayList<>(report.accounts());
    sortedAccounts.sort(ACCOUNT_ORDER);
    PrunedSubgraph subgraph = pruneSubgraph(report.nodes(), report.edges(), resolved);

    int estimatedBytes =
        256 + sortedAccounts.size() * 160 + subgraph.nodes().size() * 160 + subgraph.edges().size() * 160;
    L116JsonWriter writer = new L116JsonWriter(estimatedBytes, resolved.decimalPlaces());
    writer.beginObject();
    writer.fieldString("schemaVersion", SCHEMA_VERSION, true);
    writer.fieldBoolean("readOnlyGuarantee", true, false);
    writer.fieldString("reportId", report.reportId(), false);
    writer.fieldLong("generatedAtMs", report.generatedAtMs(), false);
    appendSummary(writer, report, sortedAccounts, subgraph);
    appendAccounts(writer, sortedAccounts);
    appendSubgraph(writer, subgraph, resolved);
    writer.endObject();
    return writer.toString();
  }

  private static PrunedSubgraph pruneSubgraph(
      List<EvidenceNode> inputNodes, List<EvidenceEdge> inputEdges, ExportOptions options) {
    boolean nodesTruncated = inputNodes.size() > options.maxNodes();
    List<EvidenceNode> selectedNodes = selectNodes(inputNodes, options.maxNodes(), nodesTruncated);
    selectedNodes.sort(NODE_OUTPUT_ORDER);

    List<EvidenceEdge> candidateEdges =
        filterEdgesForRetainedNodes(inputEdges, selectedNodes, nodesTruncated);
    boolean edgesTruncated =
        candidateEdges.size() < inputEdges.size() || candidateEdges.size() > options.maxEdges();
    List<EvidenceEdge> selectedEdges = selectEdges(candidateEdges, options.maxEdges());
    selectedEdges.sort(EDGE_OUTPUT_ORDER);

    return new PrunedSubgraph(selectedNodes, selectedEdges, nodesTruncated, edgesTruncated);
  }

  private static List<EvidenceNode> selectNodes(
      List<EvidenceNode> inputNodes, int maxNodes, boolean truncated) {
    if (!truncated) {
      return new ArrayList<>(inputNodes);
    }
    List<EvidenceNode> prioritized = new ArrayList<>(inputNodes);
    prioritized.sort(NODE_PRIORITY);
    return new ArrayList<>(prioritized.subList(0, maxNodes));
  }

  private static List<EvidenceEdge> filterEdgesForRetainedNodes(
      List<EvidenceEdge> inputEdges, List<EvidenceNode> retainedNodes, boolean nodesTruncated) {
    if (!nodesTruncated) {
      return new ArrayList<>(inputEdges);
    }
    Set<String> retainedIds = new HashSet<>(retainedNodes.size() * 2);
    for (EvidenceNode node : retainedNodes) {
      retainedIds.add(node.accountId());
    }
    List<EvidenceEdge> filtered = new ArrayList<>();
    for (EvidenceEdge edge : inputEdges) {
      if (retainedIds.contains(edge.sourceAccountId())
          && retainedIds.contains(edge.targetAccountId())) {
        filtered.add(edge);
      }
    }
    return filtered;
  }

  private static List<EvidenceEdge> selectEdges(List<EvidenceEdge> candidateEdges, int maxEdges) {
    if (candidateEdges.size() <= maxEdges) {
      return candidateEdges;
    }
    List<EvidenceEdge> prioritized = new ArrayList<>(candidateEdges);
    prioritized.sort(EDGE_PRIORITY);
    return new ArrayList<>(prioritized.subList(0, maxEdges));
  }

  private static void appendSummary(
      L116JsonWriter writer,
      RiskReport report,
      List<AccountRisk> sortedAccounts,
      PrunedSubgraph subgraph) {
    Map<String, Integer> riskCounts = countRiskLevels(sortedAccounts);
    Map<String, Integer> operatorCounts = countOperators(sortedAccounts);
    boolean truncated = subgraph.nodesTruncated() || subgraph.edgesTruncated();

    writer.comma();
    writer.fieldName("summary");
    writer.beginObject();
    writer.fieldLong("analysisElapsedMs", report.analysisElapsedMs(), true);
    writer.fieldInt("totalAccounts", sortedAccounts.size(), false);
    writer.fieldInt("totalNodes", report.nodes().size(), false);
    writer.fieldInt("totalEdges", report.edges().size(), false);
    writer.fieldInt("exportedNodes", subgraph.nodes().size(), false);
    writer.fieldInt("exportedEdges", subgraph.edges().size(), false);
    writer.fieldBoolean("truncated", truncated, false);
    writer.comma();
    writer.fieldName("riskLevelCounts");
    writer.writeIntMap(riskCounts);
    writer.comma();
    writer.fieldName("operatorHitCounts");
    writer.writeIntMap(operatorCounts);
    writer.endObject();
  }

  private static Map<String, Integer> countRiskLevels(List<AccountRisk> accounts) {
    Map<String, Integer> counts = new TreeMap<>();
    for (RiskLevel level : RiskLevel.values()) {
      counts.put(level.name(), 0);
    }
    for (AccountRisk account : accounts) {
      counts.merge(account.riskLevel().name(), 1, Integer::sum);
    }
    return counts;
  }

  private static Map<String, Integer> countOperators(List<AccountRisk> accounts) {
    Map<String, Integer> counts = new TreeMap<>();
    for (AccountRisk account : accounts) {
      for (String operator : account.matchedOperators()) {
        counts.merge(operator, 1, Integer::sum);
      }
    }
    return counts;
  }

  private static void appendAccounts(L116JsonWriter writer, List<AccountRisk> accounts) {
    writer.comma();
    writer.fieldName("accounts");
    writer.beginArray();
    for (int i = 0; i < accounts.size(); i++) {
      if (i > 0) {
        writer.comma();
      }
      appendAccount(writer, accounts.get(i));
    }
    writer.endArray();
  }

  private static void appendAccount(L116JsonWriter writer, AccountRisk account) {
    writer.beginObject();
    writer.fieldString("accountId", account.accountId(), true);
    writer.fieldDecimal("riskScore", account.riskScore(), false);
    writer.fieldDecimal("taintRatio", account.taintRatio(), false);
    writer.fieldString("riskLevel", account.riskLevel().name(), false);
    writer.fieldLong("taintedGold", account.taintedGold(), false);
    writer.fieldLong("totalGold", account.totalGold(), false);
    writer.comma();
    writer.fieldName("matchedOperators");
    writer.writeStringArray(account.matchedOperators());
    writer.endObject();
  }

  private static void appendSubgraph(
      L116JsonWriter writer, PrunedSubgraph subgraph, ExportOptions options) {
    writer.comma();
    writer.fieldName("evidenceSubgraph");
    writer.beginObject();
    writer.fieldInt("maxNodes", options.maxNodes(), true);
    writer.fieldInt("maxEdges", options.maxEdges(), false);
    writer.fieldBoolean("nodesTruncated", subgraph.nodesTruncated(), false);
    writer.fieldBoolean("edgesTruncated", subgraph.edgesTruncated(), false);
    appendNodes(writer, subgraph.nodes());
    appendEdges(writer, subgraph.edges());
    writer.endObject();
  }

  private static void appendNodes(L116JsonWriter writer, List<EvidenceNode> nodes) {
    writer.comma();
    writer.fieldName("nodes");
    writer.beginArray();
    for (int i = 0; i < nodes.size(); i++) {
      if (i > 0) {
        writer.comma();
      }
      appendNode(writer, nodes.get(i));
    }
    writer.endArray();
  }

  private static void appendNode(L116JsonWriter writer, EvidenceNode node) {
    writer.beginObject();
    writer.fieldString("accountId", node.accountId(), true);
    writer.fieldString("role", node.role(), false);
    writer.fieldDecimal("riskScore", node.riskScore(), false);
    writer.fieldDecimal("taintRatio", node.taintRatio(), false);
    writer.fieldString("riskLevel", node.riskLevel().name(), false);
    writer.fieldLong("totalInflow", node.totalInflow(), false);
    writer.fieldLong("totalOutflow", node.totalOutflow(), false);
    writer.comma();
    writer.fieldName("matchedOperators");
    writer.writeStringArray(node.matchedOperators());
    writer.endObject();
  }

  private static void appendEdges(L116JsonWriter writer, List<EvidenceEdge> edges) {
    writer.comma();
    writer.fieldName("edges");
    writer.beginArray();
    for (int i = 0; i < edges.size(); i++) {
      if (i > 0) {
        writer.comma();
      }
      appendEdge(writer, edges.get(i));
    }
    writer.endArray();
  }

  private static void appendEdge(L116JsonWriter writer, EvidenceEdge edge) {
    writer.beginObject();
    writer.fieldString("edgeId", edge.edgeId(), true);
    writer.fieldString("sourceAccountId", edge.sourceAccountId(), false);
    writer.fieldString("targetAccountId", edge.targetAccountId(), false);
    writer.fieldString("channel", edge.channel(), false);
    writer.fieldLong("amount", edge.amount(), false);
    writer.fieldLong("taintedAmount", edge.taintedAmount(), false);
    writer.fieldLong("timestampMs", edge.timestampMs(), false);
    writer.fieldString("operatorTag", edge.operatorTag(), false);
    writer.endObject();
  }

  private static List<String> normalizeOperators(List<String> operators) {
    if (operators == null || operators.isEmpty()) {
      return List.of();
    }
    TreeSet<String> sorted = new TreeSet<>();
    for (String op : operators) {
      if (op != null && !op.isBlank()) {
        sorted.add(op);
      }
    }
    return List.copyOf(sorted);
  }

  private static <T> List<T> copyNonNull(List<T> items, String fieldName) {
    if (items == null || items.isEmpty()) {
      return List.of();
    }
    List<T> copy = new ArrayList<>(items.size());
    for (T item : items) {
      copy.add(Objects.requireNonNull(item, fieldName + " element"));
    }
    return List.copyOf(copy);
  }

  private static void requireFinite(String name, double value) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(name + " must be finite");
    }
  }

  private static void requireNonNegative(String name, long value) {
    if (value < 0) {
      throw new IllegalArgumentException(name + " must be >= 0");
    }
  }
}
