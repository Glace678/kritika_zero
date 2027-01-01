// 【模块职责】统一编排 L091 刷图节拍、拍卖洗金、面交归集与同源网络配额 4 枚防御胶囊，共享 FairPlay 风险状态机与封禁处置闭环。
// 【上游入口与下游输出】对外暴露 onStageClear、onAuctionListingOrBuyout、onTradeCommit 与 onInboundConnectionOrPacket 四个 1 行入口，下沉至 FairPlayRiskRegistry、FairPlayBanStore 与 P12MarketAudit。
// 【线程模型与不变量】强约束显式注入非空 Database 与策略，杜绝隐式空库单例；正常玩家热路径零写库、不改动掉金/税率数值；SQLite 事务内仅更新内存风控避免写锁重入。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改编排或开关逻辑后运行 server-source/build.py 与 org.jfzr.loadlab.L091_GoldFarmFullChainTest 验证 50 机器人检出 >=95%、仓库号 100% 入队、正常玩家 0% 误封与账本守恒。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12MarketAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified L091 defense orchestrator composing cadence/loot, auction wash-trade, multi-hop trade
 * aggregation, and source IP quota/flood capsules on a shared Database and FairPlay state machine.
 */
public final class L091_IntegratedDefenseOrchestratorGuard {
  private static final Logger LOG =
      LoggerFactory.getLogger(L091_IntegratedDefenseOrchestratorGuard.class);

  public static final String PROP_ENABLED = "jfzr.l091.orchestrator.enabled";
  public static final String PROP_ENFORCE_BAN = "jfzr.l091.orchestrator.enforceBan";
  public static final String PROP_AUCTION_HARD_BLOCK = "jfzr.l091.orchestrator.auctionHardBlock";

  private static final Map<Database, L091_IntegratedDefenseOrchestratorGuard> BY_DATABASE =
      Collections.synchronizedMap(new WeakHashMap<>());

  public record Config(
      L091_CadenceAndLootGuard.Config cadenceConfig,
      L091_TradeAggregationGuard.Config tradeConfig,
      L091_SourceQuotaAndFloodGuard.Config sourceConfig,
      boolean enforceBan,
      boolean auctionHardBlock) {
    public Config {
      Objects.requireNonNull(cadenceConfig, "cadenceConfig");
      Objects.requireNonNull(tradeConfig, "tradeConfig");
      Objects.requireNonNull(sourceConfig, "sourceConfig");
    }

    public static Config standard() {
      return new Config(
          L091_CadenceAndLootGuard.Config.standard(),
          L091_TradeAggregationGuard.Config.defaults(),
          L091_SourceQuotaAndFloodGuard.Config.defaults(),
          true,
          true);
    }
  }

  public record StageClearOutcome(
      boolean active, L091_CadenceAndLootGuard.Assessment assessment, long banId) {
    public boolean flagged() {
      return assessment != null && assessment.flagged();
    }
  }

  public record AuctionOutcome(
      boolean active,
      L091_AuctionWashTradeGuard.Evaluation evaluation,
      L091_AuctionWashTradeGuard.FairPlayOutcome fairPlay,
      long sellerBanId,
      long buyerBanId) {
    public boolean blocked() {
      return evaluation != null && evaluation.blocked();
    }
  }

  public record InboundOutcome(
      boolean active,
      boolean allowed,
      String reason,
      String normalizedIp,
      L091_SourceQuotaAndFloodGuard.Permit permit,
      FairPlayEnforcementEngine.Decision riskDecision) {}

  private final Database db;
  private final FairPlayEnforcementEngine.Policy riskPolicy;
  private final Config config;
  private final LongSupplier epochMsClock;
  private final LongSupplier nanoClock;
  private final L091_CadenceAndLootGuard cadenceGuard;
  private final L091_TradeAggregationGuard tradeGuard;
  private final L091_SourceQuotaAndFloodGuard sourceGuard;

  public L091_IntegratedDefenseOrchestratorGuard(Database db) {
    this(db, FairPlayEnforcementEngine.Policy.standard(), Config.standard(),
        System::currentTimeMillis, System::nanoTime);
  }

  public L091_IntegratedDefenseOrchestratorGuard(
      Database db, FairPlayEnforcementEngine.Policy riskPolicy, Config config) {
    this(db, riskPolicy, config, System::currentTimeMillis, System::nanoTime);
  }

  public L091_IntegratedDefenseOrchestratorGuard(
      Database db,
      FairPlayEnforcementEngine.Policy riskPolicy,
      Config config,
      LongSupplier epochMsClock,
      LongSupplier nanoClock) {
    this.db = Objects.requireNonNull(db, "db");
    this.riskPolicy = Objects.requireNonNull(riskPolicy, "riskPolicy");
    this.config = Objects.requireNonNull(config, "config");
    this.epochMsClock = Objects.requireNonNull(epochMsClock, "epochMsClock");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    this.cadenceGuard = new L091_CadenceAndLootGuard(config.cadenceConfig());
    this.tradeGuard = new L091_TradeAggregationGuard(config.tradeConfig(), riskPolicy);
    this.sourceGuard = new L091_SourceQuotaAndFloodGuard(
        config.sourceConfig(), db, riskPolicy, epochMsClock, nanoClock);
  }

  /** Returns the Database-scoped orchestrator for 1-line mainline wiring (never a null-DB singleton). */
  public static L091_IntegratedDefenseOrchestratorGuard forDatabase(Database db) {
    Objects.requireNonNull(db, "db");
    synchronized (BY_DATABASE) {
      return BY_DATABASE.computeIfAbsent(db, L091_IntegratedDefenseOrchestratorGuard::new);
    }
  }

  public static boolean isEnabled() {
    return !"false".equalsIgnoreCase(System.getProperty(PROP_ENABLED, "true").trim());
  }

  public Database database() {
    return db;
  }

  public FairPlayEnforcementEngine.Policy riskPolicy() {
    return riskPolicy;
  }

  public L091_CadenceAndLootGuard cadenceGuard() {
    return cadenceGuard;
  }

  public L091_TradeAggregationGuard tradeGuard() {
    return tradeGuard;
  }

  public L091_SourceQuotaAndFloodGuard sourceGuard() {
    return sourceGuard;
  }

  /** 1-line entry #1: Stage clear cadence & LOOT/QUEST gold-rate audit. */
  public StageClearOutcome onStageClear(
      String account, long characterId, long nowMs,
      EconomyAndProtocolValidator.Source source, long goldDelta, long explicitIntervalMs) {
    if (!isEnabled()) {
      return new StageClearOutcome(false, null, 0L);
    }
    var assessment = cadenceGuard.observe(
        db, account, characterId, nowMs, source, goldDelta, explicitIntervalMs, riskPolicy);
    if (!assessment.flagged() || assessment.decision() == null) {
      return new StageClearOutcome(true, assessment, 0L);
    }
    persistRisk(account, characterId);
    long banId = enforceIfEligible(assessment.decision(), account, null);
    return new StageClearOutcome(true, assessment, banId);
  }

  /** 1-line entry #2 (compact): Auction deal audit for P12MarketAudit.auditAuctionDealPrice. */
  public AuctionOutcome onAuctionListingOrBuyout(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long grossPrice, int quantity, long settledAt, boolean allowHardBlock)
      throws SQLException {
    return onAuctionListingOrBuyout(
        conn, channel, refId, sellerId, null, buyerId, null, itemId, grossPrice,
        quantity, settledAt, allowHardBlock, L091_AuctionWashTradeGuard.ItemAnchorHint.NONE);
  }

  /** 1-line entry #2 (full): Auction wash-trade guard + P12MarketAudit + shared FairPlay risk loop. */
  public AuctionOutcome onAuctionListingOrBuyout(
      Connection conn, String channel, long refId, long sellerId, String sellerAccount,
      long buyerId, String buyerAccount, String itemId, long grossPrice, int quantity,
      long settledAt, boolean allowHardBlock, L091_AuctionWashTradeGuard.ItemAnchorHint hint)
      throws SQLException {
    if (!isEnabled()) {
      P12MarketAudit.auditAuctionDealPrice(
          conn, channel, refId, sellerId, buyerId, itemId, grossPrice, quantity, settledAt, allowHardBlock);
      return new AuctionOutcome(false, null, null, 0L, 0L);
    }
    boolean hardBlock = allowHardBlock && shouldAuctionHardBlock();
    boolean canWriteDb = conn == null || conn.getAutoCommit();
    try {
      var eval = L091_AuctionWashTradeGuard.guardAuctionDeal(
          conn, channel, refId, sellerId, buyerId, itemId, grossPrice, quantity, settledAt, hardBlock, hint);
      if (eval.verdict() == L091_AuctionWashTradeGuard.Verdict.ALLOW) {
        return new AuctionOutcome(true, eval, null, 0L, 0L);
      }
      var fp = reportAuctionSignals(eval, sellerId, sellerAccount, buyerId, buyerAccount, settledAt, canWriteDb);
      long sellerBan = canWriteDb ? enforceIfEligible(fp.sellerDecision(), sellerAccount, null) : 0L;
      long buyerBan = canWriteDb ? enforceIfEligible(fp.buyerDecision(), buyerAccount, null) : 0L;
      return new AuctionOutcome(true, eval, fp, sellerBan, buyerBan);
    } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
      reportBlockedAuction(blocked, sellerAccount, buyerAccount, settledAt, canWriteDb);
      throw blocked;
    }
  }

  /** 1-line entry #3 (primitive): Post-commit face-to-face trade aggregation audit. */
  public L091_TradeAggregationGuard.AssessmentResult onTradeCommit(
      String tradeId, long initiatorId, String initiatorAccount, long partnerId, String partnerAccount,
      long initiatorGold, long partnerGold, long initiatorDia, long partnerDia,
      int itemsToInitiator, int itemsToPartner, long nowMs)
      throws Exception {
    var event = new L091_TradeAggregationGuard.TradeEvent(
        tradeId, initiatorId, initiatorAccount, partnerId, partnerAccount,
        initiatorGold, partnerGold, initiatorDia, partnerDia,
        itemsToInitiator, itemsToPartner, nowMs);
    return onTradeCommit(event);
  }

  /** 1-line entry #3 (event): Post-commit face-to-face trade aggregation audit. */
  public L091_TradeAggregationGuard.AssessmentResult onTradeCommit(
      L091_TradeAggregationGuard.TradeEvent event) throws Exception {
    Objects.requireNonNull(event, "event");
    if (!isEnabled()) {
      return new L091_TradeAggregationGuard.AssessmentResult(
          false, event.initiatorId(), event.partnerId(), 0L,
          L091_TradeAggregationGuard.NodeRole.NONE, L091_TradeAggregationGuard.NodeRole.NONE,
          null, null, null, null, 0L, 0L, Set.of());
    }
    var result = tradeGuard.recordAndAssess(db, event, shouldEnforceBan());
    persistTradeFlaggedNodes(event, result);
    return result;
  }

  /** 1-line entry #4: Inbound TCP connection quota (frames==0 && bytes==0) or packet flood check. */
  public InboundOutcome onInboundConnectionOrPacket(
      String rawRemoteIp, String deviceFingerprint, String account,
      long characterId, int frames, int bytes) {
    if (!isEnabled()) {
      String ip = L091_SourceQuotaAndFloodGuard.normalizeIp(rawRemoteIp);
      return new InboundOutcome(false, true, "disabled", ip, null, null);
    }
    if (frames == 0 && bytes == 0) {
      var decision = sourceGuard.tryAcquire(rawRemoteIp, deviceFingerprint, account, characterId);
      if (!decision.allowed()) {
        persistInboundRisk(decision.normalizedIp(), account, characterId);
      }
      return new InboundOutcome(
          true, decision.allowed(), decision.reason(),
          decision.normalizedIp(), decision.permit(), decision.riskDecision());
    }
    var decision = sourceGuard.tryConsumeInbound(rawRemoteIp, frames, bytes, account, characterId);
    if (!decision.allowed()) {
      persistInboundRisk(decision.normalizedIp(), account, characterId);
    }
    return new InboundOutcome(
        true, decision.allowed(), decision.reason(),
        decision.normalizedIp(), null, decision.riskDecision());
  }

  /** Inspects the current FairPlay risk grade for an account/character without mutating risk score. */
  public FairPlayEnforcementEngine.Decision inspectRisk(String account, long characterId, long nowMs) {
    var engine = FairPlayRiskRegistry.engineFor(db, account, characterId, riskPolicy);
    return engine.assessMonotonic(characterId, nowMs, Signal.OK);
  }

  private boolean shouldEnforceBan() {
    if (!config.enforceBan()) {
      return false;
    }
    return !"false".equalsIgnoreCase(System.getProperty(PROP_ENFORCE_BAN, "true").trim());
  }

  private boolean shouldAuctionHardBlock() {
    if (!config.auctionHardBlock()) {
      return false;
    }
    return !"false".equalsIgnoreCase(System.getProperty(PROP_AUCTION_HARD_BLOCK, "true").trim());
  }

  private L091_AuctionWashTradeGuard.FairPlayOutcome reportAuctionSignals(
      L091_AuctionWashTradeGuard.Evaluation eval, long sellerId, String sellerAccount,
      long buyerId, String buyerAccount, long settledAt, boolean canPersist) {
    long ts = normalizeEpochMs(settledAt);
    var sellerDecision = assessActor(sellerAccount, sellerId, ts, eval.sellerSignal(), canPersist);
    var buyerDecision = assessActor(buyerAccount, buyerId, ts, eval.buyerSignal(), canPersist);
    return new L091_AuctionWashTradeGuard.FairPlayOutcome(sellerDecision, buyerDecision);
  }

  private void reportBlockedAuction(
      P12MarketAudit.AbnormalPriceBlockedException blocked,
      String sellerAccount, String buyerAccount, long settledAt, boolean canWriteDb) {
    long ts = normalizeEpochMs(settledAt);
    double ceiling = Math.max(1L, blocked.referencePrice()) * L091_AuctionWashTradeGuard.hardBlockPriceRatio();
    Signal hardSignal = new Signal(Signal.Kind.CURRENCY, 100, blocked.unitPrice(), ceiling, true);
    var sellerDecision = assessActor(sellerAccount, blocked.sellerId(), ts, hardSignal, canWriteDb);
    var buyerDecision = assessActor(buyerAccount, blocked.buyerId(), ts, hardSignal, canWriteDb);
    if (canWriteDb) {
      enforceIfEligible(sellerDecision, sellerAccount, null);
      enforceIfEligible(buyerDecision, buyerAccount, null);
    }
  }

  private FairPlayEnforcementEngine.Decision assessActor(
      String account, long characterId, long nowMs, Signal signal, boolean canPersist) {
    if (characterId <= 0L || signal == null || signal.allowedEvent()) {
      return null;
    }
    var engine = FairPlayRiskRegistry.engineFor(db, account, characterId, riskPolicy);
    var decision = engine.assessMonotonic(characterId, nowMs, signal);
    if (canPersist) {
      FairPlayRiskRegistry.persist(db, account, characterId, engine);
    }
    return decision;
  }

  private void persistTradeFlaggedNodes(
      L091_TradeAggregationGuard.TradeEvent event,
      L091_TradeAggregationGuard.AssessmentResult result) {
    if (result.receiverDecision() != null) {
      String receiverAcc =
          result.receiverId() == event.partnerId() ? event.partnerAccount() : event.initiatorAccount();
      persistRisk(receiverAcc, result.receiverId());
    }
    if (result.senderDecision() != null) {
      String senderAcc =
          result.senderId() == event.initiatorId() ? event.initiatorAccount() : event.partnerAccount();
      persistRisk(senderAcc, result.senderId());
    }
  }

  private void persistInboundRisk(String normalizedIp, String account, long characterId) {
    if (normalizedIp != null && !normalizedIp.isBlank()) {
      long ipOwner = ((long) ("ip:" + normalizedIp).hashCode() & 0x7fffffffL) + 1L;
      persistRisk("ip:" + normalizedIp, ipOwner);
    }
    if ((account != null && !account.isBlank()) || characterId > 0L) {
      long owner = characterId > 0L ? characterId : (((long) account.trim().hashCode() & 0x7fffffffL) + 1L);
      persistRisk(account, owner);
    }
  }

  private void persistRisk(String account, long characterId) {
    if ((account == null || account.isBlank()) && characterId <= 0L) {
      return;
    }
    var engine = FairPlayRiskRegistry.engineFor(db, account, characterId, riskPolicy);
    FairPlayRiskRegistry.persist(db, account, characterId, engine);
  }

  private long enforceIfEligible(
      FairPlayEnforcementEngine.Decision decision, String account, String ip) {
    if (decision == null || decision.signal().allowedEvent()) {
      return 0L;
    }
    boolean highRisk =
        decision.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
            || decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND;
    if (!highRisk) {
      return 0L;
    }
    try {
      boolean enforceActive = shouldEnforceBan() && !FairPlayBanStore.isBanned(db, account, decision.owner(), ip);
      return FairPlayBanStore.enforceDecision(db, null, decision, account, ip, enforceActive);
    } catch (Exception failure) {
      LOG.warn(
          "[L091-Orchestrator] FairPlay enforcement failed account={} owner={}",
          account, decision.owner(), failure);
      return 0L;
    }
  }

  private long normalizeEpochMs(long timestamp) {
    if (timestamp <= 0L) {
      return epochMsClock.getAsLong();
    }
    return timestamp < 10_000_000_000L ? timestamp * 1000L : timestamp;
  }
}
