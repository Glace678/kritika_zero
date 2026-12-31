/* 【模块职责】纯 JDK 21 确定性 JSON 序列化器，将 L116 取证报告与最小可解释证据子图编码为标准 JSON 文本。
 * 【上游入口与下游输出】上游接收 ForensicsReport；下游输出字段顺序与数值精度完全确定的 JSON 字符串。
 * 【线程模型与不变量】无共享可变状态，线程安全；固定 Locale.ROOT 格式化浮点数并完整转义控制字符。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入第三方 JSON 库，修改后运行 python3 server-source/build.py 与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.List;
import java.util.Locale;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.EvidenceEdge;
import org.jfzr.forensics.L116ForensicsModels.EvidenceNode;
import org.jfzr.forensics.L116ForensicsModels.EvidenceSubgraph;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.StarHubHit;
import org.jfzr.forensics.L116ForensicsModels.WashCycleHit;

final class L116JsonWriter_PR1498 {
  private L116JsonWriter_PR1498() {}

  static String writeReport(ForensicsReport report) {
    StringBuilder sb = new StringBuilder(4096);
    sb.append('{');
    fieldInt(sb, "inputEventCount", report.inputEventCount(), true);
    fieldInt(sb, "nodeCount", report.nodeCount(), false);
    fieldInt(sb, "edgeCount", report.edgeCount(), false);
    fieldInt(sb, "nonTrivialSccCount", report.nonTrivialSccCount(), false);
    sb.append(",\"starHubs\":");
    writeStarHubs(sb, report.starHubs());
    sb.append(",\"washCycles\":");
    writeWashCycles(sb, report.washCycles());
    sb.append(",\"auctionOutliers\":");
    writeAuctionOutliers(sb, report.auctionOutliers());
    sb.append(",\"taintedAccounts\":");
    writeTaintedAccounts(sb, report.taintedAccounts());
    sb.append(",\"evidenceSubgraph\":");
    writeEvidenceSubgraph(sb, report.evidenceSubgraph());
    sb.append('}');
    return sb.toString();
  }

  private static void writeStarHubs(StringBuilder sb, List<StarHubHit> hits) {
    sb.append('[');
    for (int i = 0; i < hits.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      StarHubHit h = hits.get(i);
      sb.append('{');
      fieldStr(sb, "hubAccount", h.hubAccount(), true);
      fieldInt(sb, "uniqueSourceCount", h.uniqueSourceCount(), false);
      fieldInt(sb, "uniqueOutCount", h.uniqueOutCount(), false);
      fieldDouble(sb, "inOutDegreeRatio", h.inOutDegreeRatio(), false);
      fieldDouble(sb, "netInflowRatio", h.netInflowRatio(), false);
      fieldDouble(sb, "inflowGini", h.inflowGini(), false);
      fieldLong(sb, "totalInAmount", h.totalInAmount(), false);
      fieldLong(sb, "totalOutAmount", h.totalOutAmount(), false);
      fieldDouble(sb, "riskScore", h.riskScore(), false);
      sb.append(",\"feederAccounts\":");
      writeStringList(sb, h.feederAccounts());
      sb.append('}');
    }
    sb.append(']');
  }

  private static void writeWashCycles(StringBuilder sb, List<WashCycleHit> hits) {
    sb.append('[');
    for (int i = 0; i < hits.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      WashCycleHit h = hits.get(i);
      sb.append("{\"accounts\":");
      writeStringList(sb, h.accounts());
      sb.append(",\"txIds\":");
      writeLongList(sb, h.txIds());
      fieldInt(sb, "hopCount", h.hopCount(), false);
      fieldLong(sb, "windowMs", h.windowMs(), false);
      fieldLong(sb, "minAmount", h.minAmount(), false);
      fieldLong(sb, "maxAmount", h.maxAmount(), false);
      fieldDouble(sb, "retentionRatio", h.retentionRatio(), false);
      fieldDouble(sb, "riskScore", h.riskScore(), false);
      sb.append('}');
    }
    sb.append(']');
  }

  private static void writeAuctionOutliers(StringBuilder sb, List<AuctionOutlierHit> hits) {
    sb.append('[');
    for (int i = 0; i < hits.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      AuctionOutlierHit h = hits.get(i);
      sb.append('{');
      fieldLong(sb, "txId", h.txId(), true);
      fieldLong(sb, "timestampMs", h.timestampMs(), false);
      fieldStr(sb, "buyerAccount", h.buyerAccount(), false);
      fieldStr(sb, "sellerAccount", h.sellerAccount(), false);
      fieldStr(sb, "itemId", h.itemId(), false);
      fieldLong(sb, "itemUid", h.itemUid(), false);
      fieldLong(sb, "salePrice", h.salePrice(), false);
      fieldDouble(sb, "itemMedianPrice", h.itemMedianPrice(), false);
      fieldDouble(sb, "itemMad", h.itemMad(), false);
      fieldDouble(sb, "priceRatio", h.priceRatio(), false);
      fieldDouble(sb, "madScore", h.madScore(), false);
      fieldBool(sb, "coGraphLinked", h.coGraphLinked(), false);
      fieldDouble(sb, "riskScore", h.riskScore(), false);
      sb.append('}');
    }
    sb.append(']');
  }

  private static void writeTaintedAccounts(StringBuilder sb, List<AccountTaintResult> results) {
    sb.append('[');
    for (int i = 0; i < results.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      AccountTaintResult r = results.get(i);
      sb.append('{');
      fieldStr(sb, "accountId", r.accountId(), true);
      fieldDouble(sb, "taintRatio", r.taintRatio(), false);
      fieldDouble(sb, "taintedVolume", r.taintedVolume(), false);
      fieldDouble(sb, "totalObservedVolume", r.totalObservedVolume(), false);
      fieldInt(sb, "hopDistance", r.hopDistance(), false);
      sb.append(",\"seedReasons\":");
      writeStringList(sb, r.seedReasons());
      sb.append('}');
    }
    sb.append(']');
  }

  private static void writeEvidenceSubgraph(StringBuilder sb, EvidenceSubgraph graph) {
    sb.append("{\"nodes\":[");
    List<EvidenceNode> nodes = graph.nodes();
    for (int i = 0; i < nodes.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      EvidenceNode n = nodes.get(i);
      sb.append('{');
      fieldStr(sb, "accountId", n.accountId(), true);
      fieldDouble(sb, "taintRatio", n.taintRatio(), false);
      fieldInt(sb, "hopDistance", n.hopDistance(), false);
      sb.append(",\"tags\":");
      writeStringList(sb, n.tags());
      sb.append('}');
    }
    sb.append("],\"edges\":[");
    List<EvidenceEdge> edges = graph.edges();
    for (int i = 0; i < edges.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      EvidenceEdge e = edges.get(i);
      sb.append('{');
      fieldLong(sb, "txId", e.txId(), true);
      fieldLong(sb, "timestampMs", e.timestampMs(), false);
      fieldStr(sb, "sourceAccount", e.sourceAccount(), false);
      fieldStr(sb, "sinkAccount", e.sinkAccount(), false);
      fieldLong(sb, "amount", e.amount(), false);
      fieldStr(sb, "itemId", e.itemId(), false);
      fieldStr(sb, "evidenceType", e.evidenceType(), false);
      sb.append('}');
    }
    sb.append("]}");
  }

  private static void writeStringList(StringBuilder sb, List<String> items) {
    sb.append('[');
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      writeEscapedString(sb, items.get(i));
    }
    sb.append(']');
  }

  private static void writeLongList(StringBuilder sb, List<Long> items) {
    sb.append('[');
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(items.get(i).longValue());
    }
    sb.append(']');
  }

  private static void fieldStr(StringBuilder sb, String key, String value, boolean first) {
    writeKey(sb, key, first);
    writeEscapedString(sb, value);
  }

  private static void fieldInt(StringBuilder sb, String key, int value, boolean first) {
    writeKey(sb, key, first);
    sb.append(value);
  }

  private static void fieldLong(StringBuilder sb, String key, long value, boolean first) {
    writeKey(sb, key, first);
    sb.append(value);
  }

  private static void fieldBool(StringBuilder sb, String key, boolean value, boolean first) {
    writeKey(sb, key, first);
    sb.append(value);
  }

  private static void fieldDouble(StringBuilder sb, String key, double value, boolean first) {
    writeKey(sb, key, first);
    double safe = Double.isFinite(value) ? value : 0.0;
    sb.append(String.format(Locale.ROOT, "%.6f", safe));
  }

  private static void writeKey(StringBuilder sb, String key, boolean first) {
    if (!first) {
      sb.append(',');
    }
    writeEscapedString(sb, key);
    sb.append(':');
  }

  private static void writeEscapedString(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      appendEscapedChar(sb, c);
    }
    sb.append('"');
  }

  private static void appendEscapedChar(StringBuilder sb, char c) {
    switch (c) {
      case '"' -> sb.append("\\\"");
      case '\\' -> sb.append("\\\\");
      case '\b' -> sb.append("\\b");
      case '\f' -> sb.append("\\f");
      case '\n' -> sb.append("\\n");
      case '\r' -> sb.append("\\r");
      case '\t' -> sb.append("\\t");
      default -> {
        if (c < 0x20) {
          sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
        } else {
          sb.append(c);
        }
      }
    }
  }
}
