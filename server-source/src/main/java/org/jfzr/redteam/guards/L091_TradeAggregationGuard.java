// 【模块职责】维护滑动时间窗单向纯金币转账有向图，执行 3-4 跳反向溯源并驱动 FairPlay 高危风险入队。
// 【上游入口与下游输出】接收面交结算事件或次日 TradeSettlement.commit 回调；输出评估结论并写入 FairPlayRiskRegistry/FairPlayBanStore。
// 【线程模型与不变量】图谱状态由内部锁保护且按时间窗与 maxNodes 有界淘汰；数据库与风控写入在图谱锁外执行防死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或跳数后须实跑 GoldFarmStudioSimulationTest 验证 100% 检出与 0 误报。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Multi-hop face-to-face trade gold aggregation detector (L091 zero-conflict defense capsule). */
public final class L091_TradeAggregationGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L091_TradeAggregationGuard.class);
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
  public static final long MIN_ONE_SIDED_GOLD = 10_000L;
  public static final double ONE_SIDED_NET_GOLD_RATIO_FLOOR = 0.85;
  public static final long DEFAULT_WHITE_ITEM_BASE_GOLD = 1_000L;
  public static final long DEFAULT_DIA_GOLD_RATE = 300L;
  private static final String CHAR_FALLBACK_PREFIX = "char:";

  private static final Map<Database, L091_TradeAggregationGuard> DEFAULT_GUARDS = new WeakHashMap<>();

  public record CounterValuation(
      long whiteItemBaseGold,
      long diaGoldRate,
      long explicitCounterItemGoldValue,
      boolean lowConfidence) {
    public static final CounterValuation DEFAULT =
        new CounterValuation(DEFAULT_WHITE_ITEM_BASE_GOLD, DEFAULT_DIA_GOLD_RATE, -1L, false);

    public CounterValuation {
      if (whiteItemBaseGold < 0L || diaGoldRate < 0L) {
        throw new IllegalArgumentException("invalid counter valuation");
      }
    }

    public static CounterValuation withExplicitItemValue(long itemGoldValue) {
      return new CounterValuation(
          DEFAULT_WHITE_ITEM_BASE_GOLD, DEFAULT_DIA_GOLD_RATE, Math.max(0L, itemGoldValue), false);
    }
  }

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
      String tradeId,
      long senderId,
      long receiverId,
      long goldAmount,
      long timestampMs,
      boolean lowConfidenceValuation) {}

  private record ItemEstimate(long goldValue, boolean lowConfidence) {}

  private record ItemInfoRow(int itemLevel, String grade) {}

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
  private int lowConfidenceEdgeCount;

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
    return onTradeCommitted(
        db, tradeId, initiatorId, partnerId, initiatorGold, partnerGold,
        initiatorDia, partnerDia, itemsToInitiator, itemsToPartner, nowMs, CounterValuation.DEFAULT);
  }

  public static AssessmentResult onTradeCommitted(
      Database db, String tradeId, long initiatorId, long partnerId, long initiatorGold,
      long partnerGold, long initiatorDia, long partnerDia, int itemsToInitiator,
      int itemsToPartner, long nowMs, CounterValuation valuation)
      throws Exception {
    TradeEvent event = new TradeEvent(
        tradeId, initiatorId, null, partnerId, null, initiatorGold, partnerGold,
        initiatorDia, partnerDia, itemsToInitiator, itemsToPartner, nowMs);
    return forDatabase(db).recordAndAssess(db, event, valuation, true);
  }

  public AssessmentResult recordAndAssess(Database db, TradeEvent event, boolean enforceBan)
      throws Exception {
    return recordAndAssess(db, event, CounterValuation.DEFAULT, enforceBan);
  }

  public AssessmentResult recordAndAssess(
      Database db, TradeEvent event, CounterValuation valuation, boolean enforceBan)
      throws Exception {
    Objects.requireNonNull(event, "event");
    CounterValuation effectiveValuation = valuation == null ? CounterValuation.DEFAULT : valuation;
    TransferEdge edge = classifyOneSidedGoldTransfer(db, event, effectiveValuation);
    if (edge == null) {
      return new AssessmentResult(
          false, event.initiatorId(), event.partnerId(), 0L, NodeRole.NONE, NodeRole.NONE,
          null, null, null, null, 0L, 0L, Set.of());
    }
    String initAccount = resolveAccount(db, event.initiatorId(), event.initiatorAccount());
    String partAccount = resolveAccount(db, event.partnerId(), event.partnerAccount());
    TraceMetrics receiverMetrics;
    TraceMetrics senderMetrics;
    NodeRole receiverRole;
    NodeRole senderRole;
    Map<Long, String> accountsSnapshot;
    synchronized (graphLock) {
      rememberAccount(event.initiatorId(), initAccount);
      rememberAccount(event.partnerId(), partAccount);
      pruneExpiredLocked(edge.timestampMs());
      insertEdgeLocked(edge);
      if (edge.lowConfidenceValuation()) {
        lowConfidenceEdgeCount++;
      }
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

  public int lowConfidenceEdgeCount() {
    synchronized (graphLock) {
      return lowConfidenceEdgeCount;
    }
  }

  public String resolvedAccount(long characterId) {
    synchronized (graphLock) {
      return accountDirectory.get(characterId);
    }
  }

  private TransferEdge classifyOneSidedGoldTransfer(
      Database db, TradeEvent event, CounterValuation valuation) {
    if (event.initiatorId() <= 0L || event.partnerId() <= 0L || event.initiatorId() == event.partnerId()) {
      return null;
    }
    long initGold = Math.max(0L, event.initiatorGold());
    long partGold = Math.max(0L, event.partnerGold());
    if (initGold == partGold) {
      return null;
    }
    boolean initiatorIsSender = initGold > partGold;
    long goldTransferred = initiatorIsSender ? initGold : partGold;
    if (goldTransferred < MIN_ONE_SIDED_GOLD) {
      return null;
    }
    long counterGold = initiatorIsSender ? partGold : initGold;
    long sender = initiatorIsSender ? event.initiatorId() : event.partnerId();
    long receiver = initiatorIsSender ? event.partnerId() : event.initiatorId();
    long counterDia = Math.max(0L, initiatorIsSender ? event.partnerDia() : event.initiatorDia());
    int counterItems = Math.max(0, initiatorIsSender ? event.itemsToInitiator() : event.itemsToPartner());
    long counterDiaGold = saturatingMul(counterDia, valuation.diaGoldRate());
    ItemEstimate itemEstimate =
        estimateCounterItems(db, event.tradeId(), receiver, counterItems, valuation);
    long counterEstimatedGold =
        saturatingAdd(saturatingAdd(counterGold, counterDiaGold), itemEstimate.goldValue());
    long netGold = goldTransferred - counterEstimatedGold;
    if (netGold <= 0L || (double) netGold < (double) goldTransferred * ONE_SIDED_NET_GOLD_RATIO_FLOOR) {
      return null;
    }
    if (itemEstimate.lowConfidence()) {
      LOG.debug(
          "[L091] 低置信度对价估值 tradeId={} sender={} receiver={} items={} estGold={}",
          event.tradeId(), sender, receiver, counterItems, itemEstimate.goldValue());
    }
    return new TransferEdge(
        event.tradeId(), sender, receiver, netGold, event.timestampMs(), itemEstimate.lowConfidence());
  }

  private ItemEstimate estimateCounterItems(
      Database db, String tradeId, long itemOwnerId, int counterItems, CounterValuation valuation) {
    if (counterItems <= 0) {
      return new ItemEstimate(0L, false);
    }
    if (valuation.explicitCounterItemGoldValue() >= 0L) {
      return new ItemEstimate(valuation.explicitCounterItemGoldValue(), valuation.lowConfidence());
    }
    if (db != null && tradeId != null && !tradeId.isBlank()) {
      ItemEstimate fromDb = queryEscrowedItemEstimate(db, tradeId, itemOwnerId, counterItems, valuation);
      if (fromDb != null) {
        return fromDb;
      }
    }
    return new ItemEstimate(saturatingMul(counterItems, valuation.whiteItemBaseGold()), true);
  }

  private ItemEstimate queryEscrowedItemEstimate(
      Database db, String tradeId, long ownerId, int expectedItems, CounterValuation valuation) {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "trade_escrow_items")) {
        return null;
      }
      boolean hasPriceTable = TradeModels.tableExists(conn, "p12_content_item_price");
      boolean hasItemInfo = TradeModels.tableExists(conn, "ItemInfo");
      String sql =
          "SELECT item_id, grade, stack_count, enhance_level FROM trade_escrow_items "
              + "WHERE trade_id = ? AND owner_id = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, tradeId);
        ps.setLong(2, ownerId);
        return sumEscrowedItemRows(conn, ps, expectedItems, hasPriceTable, hasItemInfo, valuation);
      }
    } catch (SQLException failure) {
      LOG.debug("[L091] 查询托管物品估值失败 tradeId={} owner={}: {}", tradeId, ownerId, failure.getMessage());
      return null;
    }
  }

  private ItemEstimate sumEscrowedItemRows(
      Connection conn, PreparedStatement ps, int expectedItems, boolean hasPriceTable,
      boolean hasItemInfo, CounterValuation valuation)
      throws SQLException {
    long total = 0L;
    int matched = 0;
    boolean lowConfidence = false;
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        matched++;
        String itemId = rs.getString(1);
        String grade = rs.getString(2);
        int stack = Math.max(1, rs.getInt(3));
        int enhance = Math.max(0, rs.getInt(4));
        ItemEstimate single = estimateSingleItem(conn, itemId, grade, enhance, hasPriceTable, hasItemInfo, valuation);
        total = saturatingAdd(total, saturatingMul(single.goldValue(), stack));
        lowConfidence |= single.lowConfidence();
      }
    }
    if (matched == 0) {
      return null;
    }
    if (matched < expectedItems) {
      long missing = saturatingMul(expectedItems - matched, valuation.whiteItemBaseGold());
      total = saturatingAdd(total, missing);
      lowConfidence = true;
    }
    return new ItemEstimate(total, lowConfidence);
  }

  private ItemEstimate estimateSingleItem(
      Connection conn, String itemId, String grade, int enhance, boolean hasPriceTable,
      boolean hasItemInfo, CounterValuation valuation)
      throws SQLException {
    long catalogPrice = hasPriceTable ? queryCatalogPrice(conn, itemId) : 0L;
    if (catalogPrice > 0L) {
      return new ItemEstimate(applyEnhanceMultiplier(catalogPrice, enhance), false);
    }
    String resolvedGrade = grade == null ? "" : grade.trim();
    int itemLevel = 0;
    if (hasItemInfo && itemId != null && !itemId.isBlank()) {
      ItemInfoRow info = queryItemInfoLevelAndGrade(conn, itemId);
      itemLevel = info.itemLevel();
      if (resolvedGrade.isEmpty() && !info.grade().isEmpty()) {
        resolvedGrade = info.grade();
      }
    }
    ItemEstimate base = estimateByGradeAndLevel(resolvedGrade, itemLevel, valuation.whiteItemBaseGold());
    return new ItemEstimate(applyEnhanceMultiplier(base.goldValue(), enhance), base.lowConfidence());
  }

  private long queryCatalogPrice(Connection conn, String itemId) throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return 0L;
    }
    String sql = "SELECT buy_price, sell_price FROM p12_content_item_price WHERE item_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(rs.getLong(1), saturatingMul(Math.max(0L, rs.getLong(2)), 2L)) : 0L;
      }
    }
  }

  private ItemInfoRow queryItemInfoLevelAndGrade(Connection conn, String itemId) throws SQLException {
    String sql = "SELECT COALESCE(ItemLevel, 0), COALESCE(Grade, '') FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ItemInfoRow(0, "");
        }
        String g = rs.getString(2);
        return new ItemInfoRow(Math.max(0, rs.getInt(1)), g == null ? "" : g.trim());
      }
    }
  }

  private ItemEstimate estimateByGradeAndLevel(String grade, int itemLevel, long whiteBase) {
    if (grade == null || grade.isBlank()) {
      return new ItemEstimate(whiteBase, true);
    }
    long levelScale = Math.max(1L, itemLevel / 15L);
    return switch (grade.trim().toUpperCase(Locale.ROOT)) {
      case "LOW", "COMMON", "WHITE" -> new ItemEstimate(whiteBase, false);
      case "MIDDLE", "UNCOMMON", "MAGIC" -> new ItemEstimate(5_000L, false);
      case "HIGH", "SUPERIOR" -> new ItemEstimate(25_000L, false);
      case "RARE" -> new ItemEstimate(saturatingMul(50_000L, levelScale), false);
      case "EPIC", "LEGENDARY" -> new ItemEstimate(500_000L, false);
      case "MYTH", "MYTHIC" -> new ItemEstimate(1_500_000L, false);
      default -> new ItemEstimate(whiteBase, true);
    };
  }

  private static long applyEnhanceMultiplier(long basePrice, int enhanceLevel) {
    if (enhanceLevel <= 0 || basePrice <= 0L) {
      return Math.max(0L, basePrice);
    }
    double mult = enhanceLevel <= 7 ? 1.0 + enhanceLevel * 0.25 : Math.min(100.0, 2.75 * Math.pow(1.5, Math.min(enhanceLevel - 7, 12)));
    return Math.max(basePrice, Math.round(basePrice * mult));
  }

  private static long saturatingAdd(long a, long b) {
    if (b > 0L && a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }

  private static long saturatingMul(long a, long b) {
    if (a <= 0L || b <= 0L) {
      return 0L;
    }
    if (a > Long.MAX_VALUE / b) {
      return Long.MAX_VALUE;
    }
    return a * b;
  }

  private String resolveAccount(Database db, long characterId, String providedAccount) {
    if (providedAccount != null && !providedAccount.isBlank()) {
      return providedAccount.trim();
    }
    if (characterId <= 0L) {
      return null;
    }
    String cached = cachedAccount(characterId);
    if (cached != null && !isFallbackCharKey(cached)) {
      return cached;
    }
    if (db != null) {
      String fromDb = queryAccountFromDb(db, characterId);
      if (fromDb != null && !fromDb.isBlank()) {
        return fromDb;
      }
    }
    return CHAR_FALLBACK_PREFIX + characterId;
  }

  private String cachedAccount(long characterId) {
    synchronized (graphLock) {
      return accountDirectory.get(characterId);
    }
  }

  private String queryAccountFromDb(Database db, long characterId) {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "game_character")
          || !TradeModels.columnExists(conn, "game_character", "account_id")) {
        return null;
      }
      if (TradeModels.tableExists(conn, "account")
          && TradeModels.columnExists(conn, "account", "login")) {
        String login = querySingleString(
            conn,
            "SELECT a.login FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE ch.id = ? LIMIT 1",
            characterId);
        if (login != null && !login.isBlank()) {
          return login.trim();
        }
      }
      String accId = querySingleString(
          conn, "SELECT account_id FROM game_character WHERE id = ? LIMIT 1", characterId);
      return accId == null || accId.isBlank() ? null : accId.trim();
    } catch (SQLException failure) {
      LOG.debug("[L091] 角色归属账号反查失败 charId={}: {}", characterId, failure.getMessage());
      return null;
    }
  }

  private static String querySingleString(Connection conn, String sql, long param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        Object val = rs.getObject(1);
        return val == null ? null : val.toString();
      }
    }
  }

  private static boolean isFallbackCharKey(String account) {
    return account != null && account.startsWith(CHAR_FALLBACK_PREFIX);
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
    FairPlayEnforcementEngine engine =
        FairPlayRiskRegistry.engineFor(db, account, characterId, fairPlayPolicy);
    FairPlayEnforcementEngine.Decision decision = engine.assessMonotonic(characterId, nowMs, signal);
    FairPlayRiskRegistry.persist(db, account, characterId, engine);
    return decision;
  }

  private long maybeEnforceBan(
      Database db, FairPlayEnforcementEngine.Decision decision, String account, boolean enforceBan)
      throws Exception {
    if (db == null || decision == null || decision.signal().allowedEvent()) {
      return 0L;
    }
    String banAccount = isFallbackCharKey(account) ? null : account;
    boolean alreadyBanned = enforceBan && FairPlayBanStore.isBanned(db, banAccount, decision.owner(), null);
    return FairPlayBanStore.enforceDecision(db, null, decision, banAccount, null, enforceBan && !alreadyBanned);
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
