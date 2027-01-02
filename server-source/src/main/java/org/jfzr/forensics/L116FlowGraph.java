/* 【模块职责】以压缩邻接表（CSR）构建确定性带时间戳有向多重图快照，支撑四大 RMT 取证算子高速只读查询。
 * 【上游入口与下游输出】上游由 L116RmtFlowGraphEngine 传入只读流水；下游向各算子暴露压缩边数组与共图关联查询。
 * 【线程模型与不变量】构图完成后内部原始数组只读不改；节点按账号字典序编号，边按时间戳与 txId 确定性排序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持零外部依赖与确定性排序，修改后运行 python3 server-source/build.py 与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;

final class L116FlowGraph {
  private static final String SYSTEM_PREFIX = "system:";
  private static final Comparator<TransferEvent> EVENT_ORDER =
      Comparator.comparingLong(TransferEvent::timestampMs)
          .thenComparingLong(TransferEvent::txId)
          .thenComparing(TransferEvent::sourceAccount)
          .thenComparing(TransferEvent::sinkAccount)
          .thenComparingLong(TransferEvent::amount)
          .thenComparingInt(TransferEvent::quantity)
          .thenComparingInt(TransferEvent::reasonOpcode)
          .thenComparing(TransferEvent::assetType)
          .thenComparing(TransferEvent::itemId);

  final int nodeCount;
  final int edgeCount;
  final String[] accounts;
  final long[] txId;
  final long[] timestampMs;
  final int[] src;
  final int[] dst;
  final long[] amount;
  final int[] quantity;
  final double[] unitPrice;
  final int[] reasonOpcode;
  final String[] assetType;
  final long[] itemUid;
  final String[] itemId;
  final int[] outHead;
  final int[] outEdgeIdx;
  final int[] inHead;
  final int[] inEdgeIdx;
  final int[] uniqueOutHead;
  final int[] uniqueOutDst;
  final int[] uniqueInHead;
  final int[] uniqueInSrc;
  final int[] uniqueUndirectedHead;
  final int[] uniqueUndirectedNbr;

  private L116FlowGraph(
      String[] accounts,
      long[] txId,
      long[] timestampMs,
      int[] src,
      int[] dst,
      long[] amount,
      int[] quantity,
      double[] unitPrice,
      int[] reasonOpcode,
      String[] assetType,
      long[] itemUid,
      String[] itemId,
      int[] outHead,
      int[] outEdgeIdx,
      int[] inHead,
      int[] inEdgeIdx,
      int[] uniqueOutHead,
      int[] uniqueOutDst,
      int[] uniqueInHead,
      int[] uniqueInSrc,
      int[] uniqueUndirectedHead,
      int[] uniqueUndirectedNbr) {
    this.nodeCount = accounts.length;
    this.edgeCount = txId.length;
    this.accounts = accounts;
    this.txId = txId;
    this.timestampMs = timestampMs;
    this.src = src;
    this.dst = dst;
    this.amount = amount;
    this.quantity = quantity;
    this.unitPrice = unitPrice;
    this.reasonOpcode = reasonOpcode;
    this.assetType = assetType;
    this.itemUid = itemUid;
    this.itemId = itemId;
    this.outHead = outHead;
    this.outEdgeIdx = outEdgeIdx;
    this.inHead = inHead;
    this.inEdgeIdx = inEdgeIdx;
    this.uniqueOutHead = uniqueOutHead;
    this.uniqueOutDst = uniqueOutDst;
    this.uniqueInHead = uniqueInHead;
    this.uniqueInSrc = uniqueInSrc;
    this.uniqueUndirectedHead = uniqueUndirectedHead;
    this.uniqueUndirectedNbr = uniqueUndirectedNbr;
  }

  static L116FlowGraph build(List<TransferEvent> rawEvents, ForensicsConfig config) {
    List<TransferEvent> filtered = filterAndSort(rawEvents, config.ignoreSystemAccounts());
    if (filtered.isEmpty()) {
      return empty();
    }
    String[] accounts = indexAccounts(filtered);
    HashMap<String, Integer> idMap = buildIdMap(accounts);
    int n = accounts.length;
    int m = filtered.size();
    EdgeColumns cols = extractEdges(filtered, idMap, n);

    int[] outHead = prefixSum(cols.outDeg);
    int[] inHead = prefixSum(cols.inDeg);
    int[] outEdgeIdx = fillCsr(cols.src, outHead, m);
    int[] inEdgeIdx = fillCsr(cols.dst, inHead, m);
    CsrPair uniqueOut = buildUniqueNeighbors(n, outHead, outEdgeIdx, cols.dst);
    CsrPair uniqueIn = buildUniqueNeighbors(n, inHead, inEdgeIdx, cols.src);
    CsrPair uniqueUndir = mergeUniqueNeighbors(n, uniqueOut, uniqueIn);

    return new L116FlowGraph(
        accounts, cols.txId, cols.timestampMs, cols.src, cols.dst,
        cols.amount, cols.quantity, cols.unitPrice, cols.reasonOpcode,
        cols.assetType, cols.itemUid, cols.itemId,
        outHead, outEdgeIdx, inHead, inEdgeIdx,
        uniqueOut.head, uniqueOut.data, uniqueIn.head, uniqueIn.data,
        uniqueUndir.head, uniqueUndir.data);
  }

  private static EdgeColumns extractEdges(
      List<TransferEvent> filtered, HashMap<String, Integer> idMap, int nodeCount) {
    int m = filtered.size();
    long[] txId = new long[m];
    long[] timestampMs = new long[m];
    int[] src = new int[m];
    int[] dst = new int[m];
    long[] amount = new long[m];
    int[] quantity = new int[m];
    double[] unitPrice = new double[m];
    int[] reasonOpcode = new int[m];
    String[] assetType = new String[m];
    long[] itemUid = new long[m];
    String[] itemId = new String[m];
    int[] outDeg = new int[nodeCount];
    int[] inDeg = new int[nodeCount];

    for (int i = 0; i < m; i++) {
      TransferEvent ev = filtered.get(i);
      int u = idMap.get(ev.sourceAccount());
      int v = idMap.get(ev.sinkAccount());
      txId[i] = ev.txId();
      timestampMs[i] = ev.timestampMs();
      src[i] = u;
      dst[i] = v;
      amount[i] = ev.amount();
      quantity[i] = ev.quantity();
      unitPrice[i] = (double) ev.amount() / (double) ev.quantity();
      reasonOpcode[i] = ev.reasonOpcode();
      assetType[i] = ev.assetType();
      itemUid[i] = ev.itemUid();
      itemId[i] = ev.itemId();
      outDeg[u]++;
      inDeg[v]++;
    }
    return new EdgeColumns(
        txId, timestampMs, src, dst, amount, quantity, unitPrice,
        reasonOpcode, assetType, itemUid, itemId, outDeg, inDeg);
  }

  private static L116FlowGraph empty() {
    int[] zeroHead = new int[] {0};
    int[] emptyInts = new int[0];
    return new L116FlowGraph(
        new String[0], new long[0], new long[0], emptyInts, emptyInts,
        new long[0], emptyInts, new double[0], emptyInts,
        new String[0], new long[0], new String[0],
        zeroHead, emptyInts, zeroHead, emptyInts,
        zeroHead, emptyInts, zeroHead, emptyInts, zeroHead, emptyInts);
  }

  private static List<TransferEvent> filterAndSort(List<TransferEvent> rawEvents, boolean ignoreSystem) {
    List<TransferEvent> result = new ArrayList<>(rawEvents.size());
    for (TransferEvent ev : rawEvents) {
      if (ev == null) {
        throw new IllegalArgumentException("TransferEvent element must not be null");
      }
      if (ignoreSystem && isSystemEvent(ev)) {
        continue;
      }
      result.add(ev);
    }
    result.sort(EVENT_ORDER);
    return result;
  }

  private static boolean isSystemEvent(TransferEvent ev) {
    return ev.sourceAccount().startsWith(SYSTEM_PREFIX)
        || ev.sinkAccount().startsWith(SYSTEM_PREFIX);
  }

  private static String[] indexAccounts(List<TransferEvent> events) {
    HashMap<String, Boolean> seen = new HashMap<>(Math.max(16, events.size() / 4));
    for (TransferEvent ev : events) {
      seen.put(ev.sourceAccount(), Boolean.TRUE);
      seen.put(ev.sinkAccount(), Boolean.TRUE);
    }
    String[] accounts = seen.keySet().toArray(new String[0]);
    Arrays.sort(accounts);
    return accounts;
  }

  private static HashMap<String, Integer> buildIdMap(String[] accounts) {
    HashMap<String, Integer> map = new HashMap<>(accounts.length * 2);
    for (int i = 0; i < accounts.length; i++) {
      map.put(accounts[i], i);
    }
    return map;
  }

  private static int[] prefixSum(int[] counts) {
    int[] head = new int[counts.length + 1];
    for (int i = 0; i < counts.length; i++) {
      head[i + 1] = head[i] + counts[i];
    }
    return head;
  }

  private static int[] fillCsr(int[] endpoint, int[] head, int edgeCount) {
    int[] cursor = Arrays.copyOf(head, head.length - 1);
    int[] indices = new int[edgeCount];
    for (int e = 0; e < edgeCount; e++) {
      int u = endpoint[e];
      indices[cursor[u]++] = e;
    }
    return indices;
  }

  private static CsrPair buildUniqueNeighbors(int n, int[] head, int[] edgeIdx, int[] peer) {
    int[] uHead = new int[n + 1];
    int[] scratch = new int[Math.max(1, edgeIdx.length)];
    int total = 0;
    for (int u = 0; u < n; u++) {
      int count = collectSortedUnique(head[u], head[u + 1], edgeIdx, peer, scratch, total);
      total += count;
      uHead[u + 1] = total;
    }
    return new CsrPair(uHead, Arrays.copyOf(scratch, total));
  }

  private static int collectSortedUnique(
      int start, int end, int[] edgeIdx, int[] peer, int[] dest, int destOffset) {
    int len = end - start;
    if (len == 0) {
      return 0;
    }
    for (int i = 0; i < len; i++) {
      dest[destOffset + i] = peer[edgeIdx[start + i]];
    }
    Arrays.sort(dest, destOffset, destOffset + len);
    int write = destOffset + 1;
    for (int read = destOffset + 1; read < destOffset + len; read++) {
      if (dest[read] != dest[write - 1]) {
        dest[write++] = dest[read];
      }
    }
    return write - destOffset;
  }

  private static CsrPair mergeUniqueNeighbors(int n, CsrPair out, CsrPair in) {
    int[] uHead = new int[n + 1];
    int[] scratch = new int[Math.max(1, out.data.length + in.data.length)];
    int total = 0;
    for (int u = 0; u < n; u++) {
      total = mergeTwoSortedSlices(
          out.data, out.head[u], out.head[u + 1],
          in.data, in.head[u], in.head[u + 1],
          scratch, total);
      uHead[u + 1] = total;
    }
    return new CsrPair(uHead, Arrays.copyOf(scratch, total));
  }

  private static int mergeTwoSortedSlices(
      int[] a, int aStart, int aEnd, int[] b, int bStart, int bEnd, int[] out, int pos) {
    int i = aStart;
    int j = bStart;
    while (i < aEnd && j < bEnd) {
      if (a[i] < b[j]) {
        out[pos++] = a[i++];
      } else if (b[j] < a[i]) {
        out[pos++] = b[j++];
      } else {
        out[pos++] = a[i++];
        j++;
      }
    }
    while (i < aEnd) {
      out[pos++] = a[i++];
    }
    while (j < bEnd) {
      out[pos++] = b[j++];
    }
    return pos;
  }

  int uniqueOutDegree(int u) {
    return uniqueOutHead[u + 1] - uniqueOutHead[u];
  }

  int uniqueInDegree(int u) {
    return uniqueInHead[u + 1] - uniqueInHead[u];
  }

  boolean hasOtherEdgeBetween(int u, int v, int excludedEdgeIdx) {
    for (int p = outHead[u]; p < outHead[u + 1]; p++) {
      int e = outEdgeIdx[p];
      if (e != excludedEdgeIdx && dst[e] == v) {
        return true;
      }
    }
    for (int p = outHead[v]; p < outHead[v + 1]; p++) {
      int e = outEdgeIdx[p];
      if (e != excludedEdgeIdx && dst[e] == u) {
        return true;
      }
    }
    return false;
  }

  boolean hasSharedUndirectedNeighbor(int u, int v) {
    int i = uniqueUndirectedHead[u];
    int iEnd = uniqueUndirectedHead[u + 1];
    int j = uniqueUndirectedHead[v];
    int jEnd = uniqueUndirectedHead[v + 1];
    while (i < iEnd && j < jEnd) {
      int nu = uniqueUndirectedNbr[i];
      int nv = uniqueUndirectedNbr[j];
      if (nu == nv) {
        return true;
      }
      if (nu < nv) {
        i++;
      } else {
        j++;
      }
    }
    return false;
  }

  private record CsrPair(int[] head, int[] data) {}

  private record EdgeColumns(
      long[] txId,
      long[] timestampMs,
      int[] src,
      int[] dst,
      long[] amount,
      int[] quantity,
      double[] unitPrice,
      int[] reasonOpcode,
      String[] assetType,
      long[] itemUid,
      String[] itemId,
      int[] outDeg,
      int[] inDeg) {}
}
