// 【模块职责】维护滑动时间窗单向纯金币转账有向图，执行 3-4 跳反向溯源并驱动 FairPlay 高危风险入队。
// 【上游入口与下游输出】接收面交结算事件或次日 TradeSettlement.commit 回调；输出评估结论并写入 FairPlayRiskRegistry/FairPlayBanStore。
// 【线程模型与不变量】图谱状态由内部锁保护且按时间窗与 maxNodes 有界淘汰；数据库与风控写入在图谱锁外执行防死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或跳数后须实跑 GoldFarmStudioSimulationTest 验证 100% 检出与 0 误报。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;

/** Multi-hop face-to-face trade gold aggregation detector (L091 zero-conflict defense capsule). */
public final class L091_TradeAggregationGuard {
  public static final long DEFAULT_WINDOW_MS = 30L * 60L * 1000L;
  public static final int DEFAULT_MAX_NODES = 10_000;
  public static final int DEFAULT_MAX_TRACE_HOPS = 4;
  public static final int DEFAULT_MIN_UPSTREAM_SOURCES = 8;
  public static final int DEFAULT_DIRECT_FAN_IN_THRESHOLD = 6;
  public static final int DEFAULT_MIN_HOP_DEPTH = 2;
  public static final long DEFAULT_MIN_NET_GOLD_INFLOW = 5_000_000L;
  public static final long DEFAULT_MIN_RELAY_GOLD_VOLUME = 1_000_000L;
  public static final int DEFAULT_MIN_RELAY_UPSTREAM_SOURCES = 3;
  public static final double DEFAULT_MIN_PASS_THROUGH_RATIO = 0.85;
  private static final double ONE_SIDED_GOLD_ASYMMETRY_FLOOR = 0.90;

  private static final Map<Database, L091_TradeAggregationGuard> DEFAULT_GUARDS = new WeakHashMap<>();

  public enum NodeRole {
    NONE,
    SOURCE_FARMER,
    RELAY_MULE,
    WAREHOUSE_AGGREGATOR
  }

  public record Config(
      long windowMs, int maxNodes, int maxTraceHops, int minUpstreamSources,
      int directFanInThreshold, int minHopDepth, long minNetGoldInflow,
      long minRelayGoldVolume, int minRelayUpstreamSources, double minPassThroughRatio) {
    public Config {
      if (windowMs <= 0L || maxNodes <= 0 || maxTraceHops < 1 || maxTraceHops > 6
          || minUpstreamSources < 2 || directFanInThreshold < 2 || minHopDepth < 1
          || minNetGoldInflow <= 0L || minRelayGoldVolume <= 0L || minRelayUpstreamSources < 2
          || !(minPassThroughRatio > 0.0 && minPassThroughRatio <= 1.0)) {
        throw new IllegalArgumentException("invalid L091 guard config");
      }
    }

    public static Config defaults() {
      return new Config(
          DEFAULT_WINDOW_MS, DEFAULT_MAX_NODES, DEFAULT_MAX_TRACE_HOPS,
          DEFAULT_MIN_UPSTREAM_SOURCES, DEFAULT_DIRECT_FAN_IN_THRESHOLD, DEFAULT_MIN_HOP_DEPTH,
          DEFAULT_MIN_NET_GOLD_INFLOW, DEFAULT_MIN_RELAY_GOLD_VOLUME,
          DEFAULT_MIN_RELAY_UPSTREAM_SOURCES, DEFAULT_MIN_PASS_THROUGH_RATIO);
    }
  }

  public record TradeEvent(
      String tradeId, long initiatorId, String initiatorAccount, long partnerId,
      String partnerAccount, long initiatorGold, long partnerGold, long initiatorDia,
      long partnerDia, int itemsToInitiator, int itemsToPartner, long timestampMs) {}

  public record TraceMetrics(
      long characterId, int directFanIn, int uniqueUpstreamSources, int maxHopDepth,
      long grossOneSidedGoldInflow, long grossOneSidedGoldOutflow, long netOneSidedGoldInflow,
      double passThroughRatio, Set<Long> upstreamNodeIds) {}

  public record AssessmentResult(
      boolean oneSidedRecorded, long senderId, long receiverId, long transferredGold,
      NodeRole receiverRole, NodeRole senderRole, TraceMetrics receiverMetrics,
      TraceMetrics senderMetrics, FairPlayEnforcementEngine.Decision receiverDecision,
      FairPlayEnforcementEngine.Decision senderDecision, long receiverBanId, long senderBanId,
      Set<Long> flaggedChainNodes) {}

  private record TransferEdge(
      String tradeId, long senderId, long receiverId, long goldAmount, long timestampMs) {}

  private static final class NodeState {
    final long characterId;
    final List<TransferEdge> incoming = new ArrayList<>();
    final List<TransferEdge> outgoing = new ArrayList<>();
    long grossInflow;
    long grossOutflow;
    long lastActiveMs;

    NodeState(long characterId, long nowMs) {
      this.characterId = characterId;
      this.lastActiveMs = nowMs;
    }

    boolean isEmpty() {
      return incoming.isEmpty() && outgoing.isEmpty();
    }
  }

  private final Config config;
  private final FairPlayEnforcementEngine.Policy fairPlayPolicy;
  private final Object graphLock = new Object();
  private final Deque<TransferEdge> chronologicalEdges = new ArrayDeque<>();
  private final LinkedHashMap<Long, NodeState> nodes = new LinkedHashMap<>(64, 0.75f, true);
  private final Map<Long, String> accountDirectory = new HashMap<>();
  private final Set<Long> detectedRelays = new HashSet<>();
  private final Set<Long> detectedSources = new HashSet<>();
  private final Set<Long> detectedWarehouses = new HashSet<>();

  public L091_TradeAggregationGuard() {
    this(Config.defaults(), FairPlayEnforcementEngine.Policy.standard());
  }

  public L091_TradeAggregationGuard(Config config, FairPlayEnforcementEngine.Policy policy) {
    this.config = Objects.requireNonNull(config, "config");
    this.fairPlayPolicy = Objects.requireNonNull(policy, "policy");
  }

  public static L091_TradeAggregationGuard forDatabase(Database db) {
    Objects.requireNonNull(db, "db");
    synchronized (DEFAULT_GUARDS) {
      return DEFAULT_GUARDS.computeIfAbsent(db, unused -> new L091_TradeAggregationGuard());
    }
  }

  /** One-line post-commit integration hook for TradeSettlement.commit. */
  public static AssessmentResult onTradeCommitted(
      Database db, String tradeId, long initiatorId, long partnerId, long initiatorGold,
      long partnerGold, long initiatorDia, long partnerDia, int itemsToInitiator,
      int itemsToPartner, long nowMs)
      throws Exception {
    TradeEvent event = new TradeEvent(
        tradeId, initiatorId, null, partnerId, null, initiatorGold, partnerGold,
        initiatorDia, partnerDia, itemsToInitiator, itemsToPartner, nowMs);
    return forDatabase(db).recordAndAssess(db, event, true);
  }

  public AssessmentResult recordAndAssess(Database db, TradeEvent event, boolean enforceBan)
      throws Exception {
    Objects.requireNonNull(event, "event");
    TransferEdge edge = classifyOneSidedGoldTransfer(event);
    if (edge == null) {
      return new AssessmentResult(
          false, event.initiatorId(), event.partnerId(), 0L, NodeRole.NONE, NodeRole.NONE,
          null, null, null, null, 0L, 0L, Set.of());
    }
    TraceMetrics receiverMetrics;
    TraceMetrics senderMetrics;
    NodeRole receiverRole;
    NodeRole senderRole;
    Map<Long, String> accountsSnapshot;
    synchronized (graphLock) {
      rememberAccount(event.initiatorId(), event.initiatorAccount());
      rememberAccount(event.partnerId(), event.partnerAccount());
      pruneExpiredLocked(edge.timestampMs());
      insertEdgeLocked(edge);
      evictOverflowNodesLocked();
      receiverMetrics = traceNodeLocked(edge.receiverId());
      senderMetrics = traceNodeLocked(edge.senderId());
      receiverRole = classifyReceiverRole(receiverMetrics);
      senderRole = classifySenderRole(senderMetrics);
      accountsSnapshot = recordDetectionsLocked(edge, receiverRole, senderRole, receiverMetrics);
    }
    return applyFairPlayEnforcement(
        db, edge, receiverRole, senderRole, receiverMetrics, senderMetrics, accountsSnapshot, enforceBan);
  }

  public TraceMetrics inspectNode(long characterId, long nowMs) {
    synchronized (graphLock) {
      pruneExpiredLocked(nowMs);
      return traceNodeLocked(characterId);
    }
  }

  public int activeNodeCount(long nowMs) {
    synchronized (graphLock) {
      pruneExpiredLocked(nowMs);
      return nodes.size();
    }
  }

  public int activeEdgeCount(long nowMs) {
    synchronized (graphLock) {
      pruneExpiredLocked(nowMs);
      return chronologicalEdges.size();
    }
  }

  public Set<Long> detectedWarehouses() {
    synchronized (graphLock) {
      return Set.copyOf(detectedWarehouses);
    }
  }

  public Set<Long> detectedRelays() {
    synchronized (graphLock) {
      return Set.copyOf(detectedRelays);
    }
  }

  public Set<Long> detectedSources() {
    synchronized (graphLock) {
      return Set.copyOf(detectedSources);
    }
  }

  private TransferEdge classifyOneSidedGoldTransfer(TradeEvent event) {
    if (event.initiatorId() <= 0L || event.partnerId() <= 0L || event.initiatorId() == event.partnerId()) {
      return null;
    }
    if (event.initiatorDia() > 0L || event.partnerDia() > 0L) {
      return null;
    }
    long initGold = Math.max(0L, event.initiatorGold());
    long partGold = Math.max(0L, event.partnerGold());
    if (initGold == partGold) {
      return null;
    }
    boolean initiatorIsSender = initGold > partGold;
    int counterItems = initiatorIsSender ? event.itemsToInitiator() : event.itemsToPartner();
    if (counterItems > 0) {
      return null;
    }
    long netGold = Math.abs(initGold - partGold);
    if ((double) netGold / (double) Math.max(initGold, partGold) < ONE_SIDED_GOLD_ASYMMETRY_FLOOR) {
      return null;
    }
    long sender = initiatorIsSender ? event.initiatorId() : event.partnerId();
    long receiver = initiatorIsSender ? event.partnerId() : event.initiatorId();
    return new TransferEdge(event.tradeId(), sender, receiver, netGold, event.timestampMs());
  }

  private void rememberAccount(long characterId, String account) {
    if (characterId > 0L && account != null && !account.isBlank()) {
      accountDirectory.put(characterId, account.trim());
    }
  }

  private void insertEdgeLocked(TransferEdge edge) {
    chronologicalEdges.addLast(edge);
    NodeState sender = nodes.computeIfAbsent(edge.senderId(), id -> new NodeState(id, edge.timestampMs()));
    NodeState receiver = nodes.computeIfAbsent(edge.receiverId(), id -> new NodeState(id, edge.timestampMs()));
    sender.outgoing.add(edge);
    sender.grossOutflow = Math.addExact(sender.grossOutflow, edge.goldAmount());
    sender.lastActiveMs = Math.max(sender.lastActiveMs, edge.timestampMs());
    receiver.incoming.add(edge);
    receiver.grossInflow = Math.addExact(receiver.grossInflow, edge.goldAmount());
    receiver.lastActiveMs = Math.max(receiver.lastActiveMs, edge.timestampMs());
  }

  private void pruneExpiredLocked(long nowMs) {
    long cutoff = nowMs - config.windowMs();
    while (!chronologicalEdges.isEmpty() && chronologicalEdges.peekFirst().timestampMs() < cutoff) {
      detachEdgeLocked(chronologicalEdges.removeFirst());
    }
  }

  private void detachEdgeLocked(TransferEdge edge) {
    NodeState sender = nodes.get(edge.senderId());
    if (sender != null && sender.outgoing.remove(edge)) {
      sender.grossOutflow = Math.max(0L, sender.grossOutflow - edge.goldAmount());
      if (sender.isEmpty()) {
        nodes.remove(edge.senderId());
      }
    }
    NodeState receiver = nodes.get(edge.receiverId());
    if (receiver != null && receiver.incoming.remove(edge)) {
      receiver.grossInflow = Math.max(0L, receiver.grossInflow - edge.goldAmount());
      if (receiver.isEmpty()) {
        nodes.remove(edge.receiverId());
      }
    }
  }

  private void evictOverflowNodesLocked() {
    while (nodes.size() > config.maxNodes()) {
      Iterator<Map.Entry<Long, NodeState>> it = nodes.entrySet().iterator();
      if (!it.hasNext()) {
        return;
      }
      NodeState victim = it.next().getValue();
      it.remove();
      removeIncidentEdgesLocked(victim);
    }
  }

  private void removeIncidentEdgesLocked(NodeState victim) {
    Set<TransferEdge> dead = new HashSet<>(victim.incoming);
    dead.addAll(victim.outgoing);
    if (dead.isEmpty()) {
      return;
    }
    chronologicalEdges.removeIf(dead::contains);
    for (TransferEdge edge : dead) {
      detachEdgeLocked(edge);
    }
  }

  private TraceMetrics traceNodeLocked(long targetId) {
    NodeState root = nodes.get(targetId);
    if (root == null) {
      return new TraceMetrics(targetId, 0, 0, 0, 0L, 0L, 0L, 0.0, Set.of());
    }
    Set<Long> directSenders = new HashSet<>();
    for (TransferEdge edge : root.incoming) {
      directSenders.add(edge.senderId());
    }
    Set<Long> upstream = new HashSet<>();
    int maxDepth = bfsUpstreamLocked(targetId, upstream);
    double passThrough =
        root.grossInflow > 0L ? (double) root.grossOutflow / (double) root.grossInflow : 0.0;
    return new TraceMetrics(
        targetId, directSenders.size(), upstream.size(), maxDepth, root.grossInflow,
        root.grossOutflow, root.grossInflow - root.grossOutflow, passThrough,
        Collections.unmodifiableSet(upstream));
  }

  private int bfsUpstreamLocked(long targetId, Set<Long> upstreamOut) {
    Set<Long> visited = new HashSet<>();
    Deque<long[]> queue = new ArrayDeque<>();
    visited.add(targetId);
    queue.addLast(new long[] {targetId, 0L});
    int maxDepth = 0;
    while (!queue.isEmpty()) {
      long[] current = queue.removeFirst();
      int depth = (int) current[1];
      if (depth >= config.maxTraceHops()) {
        continue;
      }
      NodeState node = nodes.get(current[0]);
      if (node != null) {
        maxDepth = enqueueIncomingSenders(node, depth + 1, visited, upstreamOut, queue, maxDepth);
      }
    }
    return maxDepth;
  }

  private int enqueueIncomingSenders(
      NodeState node, int nextDepth, Set<Long> visited, Set<Long> upstreamOut,
      Deque<long[]> queue, int maxDepth) {
    int updatedMax = maxDepth;
    for (TransferEdge edge : node.incoming) {
      long senderId = edge.senderId();
      if (visited.add(senderId)) {
        upstreamOut.add(senderId);
        updatedMax = Math.max(updatedMax, nextDepth);
        queue.addLast(new long[] {senderId, nextDepth});
      }
    }
    return updatedMax;
  }

  private NodeRole classifyReceiverRole(TraceMetrics metrics) {
    boolean highVolume = metrics.netOneSidedGoldInflow() >= config.minNetGoldInflow();
    boolean multiHopFunnel = metrics.uniqueUpstreamSources() >= config.minUpstreamSources()
        && metrics.maxHopDepth() >= config.minHopDepth();
    boolean highDirectFanIn = metrics.directFanIn() >= config.directFanInThreshold();
    return highVolume && (multiHopFunnel || highDirectFanIn)
        ? NodeRole.WAREHOUSE_AGGREGATOR : NodeRole.NONE;
  }

  private NodeRole classifySenderRole(TraceMetrics metrics) {
    boolean isRelay = metrics.grossOneSidedGoldInflow() >= config.minRelayGoldVolume()
        && metrics.passThroughRatio() >= config.minPassThroughRatio()
        && metrics.uniqueUpstreamSources() >= config.minRelayUpstreamSources();
    return isRelay ? NodeRole.RELAY_MULE : NodeRole.NONE;
  }

  private Map<Long, String> recordDetectionsLocked(
      TransferEdge edge, NodeRole receiverRole, NodeRole senderRole, TraceMetrics receiverMetrics) {
    Map<Long, String> snapshot = new HashMap<>();
    if (senderRole == NodeRole.RELAY_MULE) {
      detectedRelays.add(edge.senderId());
      copyAccount(snapshot, edge.senderId());
    }
    if (receiverRole == NodeRole.WAREHOUSE_AGGREGATOR) {
      detectedWarehouses.add(edge.receiverId());
      copyAccount(snapshot, edge.receiverId());
      classifyUpstreamChainLocked(receiverMetrics.upstreamNodeIds(), snapshot);
    }
    return snapshot;
  }

  private void classifyUpstreamChainLocked(Set<Long> upstreamIds, Map<Long, String> snapshot) {
    for (long nodeId : upstreamIds) {
      copyAccount(snapshot, nodeId);
      NodeState state = nodes.get(nodeId);
      if (state == null || state.incoming.isEmpty()) {
        detectedSources.add(nodeId);
      } else {
        detectedRelays.add(nodeId);
      }
    }
  }

  private void copyAccount(Map<Long, String> target, long characterId) {
    String account = accountDirectory.get(characterId);
    if (account != null) {
      target.put(characterId, account);
    }
  }

  private AssessmentResult applyFairPlayEnforcement(
      Database db, TransferEdge edge, NodeRole receiverRole, NodeRole senderRole,
      TraceMetrics receiverMetrics, TraceMetrics senderMetrics, Map<Long, String> accounts,
      boolean enforceBan)
      throws Exception {
    FairPlayEnforcementEngine.Decision receiverDecision = null;
    FairPlayEnforcementEngine.Decision senderDecision = null;
    long receiverBanId = 0L;
    long senderBanId = 0L;
    Set<Long> chainNodes = new HashSet<>();

    if (senderRole == NodeRole.RELAY_MULE) {
      Signal relaySignal = buildRelaySignal(senderMetrics);
      String senderAcc = accounts.get(edge.senderId());
      senderDecision = assessInRegistry(db, senderAcc, edge.senderId(), edge.timestampMs(), relaySignal);
      senderBanId = maybeEnforceBan(db, senderDecision, senderAcc, enforceBan);
      chainNodes.add(edge.senderId());
    }
    if (receiverRole == NodeRole.WAREHOUSE_AGGREGATOR) {
      Signal warehouseSignal = new Signal(
          Signal.Kind.CURRENCY, 100, receiverMetrics.netOneSidedGoldInflow(),
          config.minNetGoldInflow(), true);
      String receiverAcc = accounts.get(edge.receiverId());
      receiverDecision = assessInRegistry(db, receiverAcc, edge.receiverId(), edge.timestampMs(), warehouseSignal);
      receiverBanId = maybeEnforceBan(db, receiverDecision, receiverAcc, enforceBan);
      chainNodes.add(edge.receiverId());
      chainNodes.addAll(receiverMetrics.upstreamNodeIds());
      registerUpstreamChainSignals(db, receiverMetrics.upstreamNodeIds(), accounts, edge.timestampMs());
    }
    return new AssessmentResult(
        true, edge.senderId(), edge.receiverId(), edge.goldAmount(), receiverRole, senderRole,
        receiverMetrics, senderMetrics, receiverDecision, senderDecision, receiverBanId,
        senderBanId, Collections.unmodifiableSet(chainNodes));
  }

  private Signal buildRelaySignal(TraceMetrics metrics) {
    boolean hard = metrics.uniqueUpstreamSources() >= config.minUpstreamSources();
    int weight = hard ? 100 : 85;
    return new Signal(Signal.Kind.CURRENCY, weight, metrics.grossOneSidedGoldInflow(), config.minRelayGoldVolume(), hard);
  }

  private FairPlayEnforcementEngine.Decision assessInRegistry(
      Database db, String account, long characterId, long nowMs, Signal signal) {
    if (db == null) {
      return new FairPlayEnforcementEngine(fairPlayPolicy).assessMonotonic(characterId, nowMs, signal);
    }
    return FairPlayRiskRegistry.engineFor(db, account, characterId, fairPlayPolicy)
        .assessMonotonic(characterId, nowMs, signal);
  }

  private long maybeEnforceBan(
      Database db, FairPlayEnforcementEngine.Decision decision, String account, boolean enforceBan)
      throws Exception {
    if (db == null || decision == null || decision.signal().allowedEvent()) {
      return 0L;
    }
    boolean alreadyBanned = enforceBan && FairPlayBanStore.isBanned(db, account, decision.owner(), null);
    return FairPlayBanStore.enforceDecision(db, null, decision, account, null, enforceBan && !alreadyBanned);
  }

  private void registerUpstreamChainSignals(
      Database db, Set<Long> upstreamIds, Map<Long, String> accounts, long nowMs) {
    if (db == null || upstreamIds.isEmpty()) {
      return;
    }
    Signal linkSignal =
        new Signal(Signal.Kind.CURRENCY, 45, upstreamIds.size(), config.minUpstreamSources(), false);
    for (long nodeId : upstreamIds) {
      assessInRegistry(db, accounts.get(nodeId), nodeId, nowMs, linkSignal);
    }
  }
}
