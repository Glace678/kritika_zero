/* 【模块职责】基于 FairPlayRiskRegistry 公开 API 承接 L023 假连击、时钟篡改与宏轰炸风控落盘，并在数据库不可用时优雅降级。
 * 【上游入口与下游输出】供 L023StyleAntiCheatGuard 回调消费 RiskAuditRecord；下游调用 FairPlayRiskRegistry.engineFor/persist 落盘。
 * 【线程模型与不变量】线程安全，绝不向战斗热路径抛出未捕获异常；db 为空、只读或异常时降级写入有界内存账本与结构化日志。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅调用 FairPlay 公开 API，严禁反射或调用私有桥接方法；变更后运行 L023WiringContractTest。
 */

package org.jfzr.expansion.l023;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.RiskAuditRecord;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Public-API FairPlay risk sink adapter for L023 anti-cheat audit records.
 *
 * <p>Replaces illegal cross-package calls to private {@code FairPlayReportBridge} methods by
 * routing signals exclusively through {@link FairPlayRiskRegistry#engineFor} and {@link
 * FairPlayRiskRegistry#persist}.
 */
public final class L023FairPlayRiskSink implements Consumer<RiskAuditRecord> {
  private static final Logger log = LoggerFactory.getLogger(L023FairPlayRiskSink.class);
  public static final int MAX_DEGRADED_HISTORY = 512;

  private static final L023FairPlayRiskSink SHARED =
      new L023FairPlayRiskSink(null, FairPlayEnforcementEngine.Policy.standard(), null, null);
  private static final L023StyleAntiCheatGuard SHARED_GUARD = new L023StyleAntiCheatGuard(SHARED);

  public record SinkResult(
      boolean persisted,
      boolean degraded,
      FairPlayEnforcementEngine.Decision decision,
      String reason) {
    public static SinkResult ignored() {
      return new SinkResult(false, false, null, "ignored");
    }

    public static SinkResult persisted(FairPlayEnforcementEngine.Decision decision) {
      return new SinkResult(true, false, decision, "persisted");
    }

    public static SinkResult degraded(FairPlayEnforcementEngine.Decision decision, String reason) {
      return new SinkResult(false, true, decision, reason);
    }
  }

  private final AtomicReference<Database> databaseRef;
  private final FairPlayEnforcementEngine.Policy policy;
  private final Function<Long, String> accountResolver;
  private final Consumer<FairPlayEnforcementEngine.Decision> decisionListener;
  private final AtomicLong acceptedCount = new AtomicLong();
  private final AtomicLong persistedCount = new AtomicLong();
  private final AtomicLong degradedCount = new AtomicLong();
  private final Deque<RiskAuditRecord> degradedRecords = new ArrayDeque<>();

  public L023FairPlayRiskSink(
      Database db,
      FairPlayEnforcementEngine.Policy policy,
      Function<Long, String> accountResolver,
      Consumer<FairPlayEnforcementEngine.Decision> decisionListener) {
    this.databaseRef = new AtomicReference<>(db);
    this.policy = Objects.requireNonNull(policy, "policy");
    this.accountResolver = accountResolver;
    this.decisionListener = decisionListener;
  }

  public static L023FairPlayRiskSink shared() {
    return SHARED;
  }

  public static L023StyleAntiCheatGuard sharedGuard() {
    return SHARED_GUARD;
  }

  public static L023StyleAntiCheatGuard sharedGuard(Database db) {
    if (db != null) {
      SHARED.bindDatabase(db);
    }
    return SHARED_GUARD;
  }

  public static L023FairPlayRiskSink forDatabase(Database db) {
    return new L023FairPlayRiskSink(db, FairPlayEnforcementEngine.Policy.standard(), null, null);
  }

  public static L023FairPlayRiskSink forDatabase(
      Database db, Function<Long, String> accountResolver) {
    return new L023FairPlayRiskSink(
        db, FairPlayEnforcementEngine.Policy.standard(), accountResolver, null);
  }

  public static L023FairPlayRiskSink forDatabase(
      Database db,
      FairPlayEnforcementEngine.Policy policy,
      Function<Long, String> accountResolver,
      Consumer<FairPlayEnforcementEngine.Decision> decisionListener) {
    FairPlayEnforcementEngine.Policy effectivePolicy =
        policy != null ? policy : FairPlayEnforcementEngine.Policy.standard();
    return new L023FairPlayRiskSink(db, effectivePolicy, accountResolver, decisionListener);
  }

  public static L023FairPlayRiskSink forSession(Database db, Session session) {
    String boundAccount = session == null ? "" : safeAccount(session.account());
    return forDatabase(db, ignoredCharId -> boundAccount);
  }

  public void bindDatabase(Database db) {
    databaseRef.set(db);
  }

  public Database database() {
    return databaseRef.get();
  }

  @Override
  public void accept(RiskAuditRecord record) {
    recordRisk(record);
  }

  public SinkResult recordRisk(RiskAuditRecord record) {
    if (record == null) {
      return SinkResult.ignored();
    }
    Signal signal = record.signal();
    if (signal == null || signal.allowedEvent()) {
      return SinkResult.ignored();
    }
    acceptedCount.incrementAndGet();
    Database db = databaseRef.get();
    if (db == null) {
      return degrade(record, null, "db_unavailable");
    }
    return assessAndPersist(db, record, signal);
  }

  public long acceptedCount() {
    return acceptedCount.get();
  }

  public long persistedCount() {
    return persistedCount.get();
  }

  public long degradedCount() {
    return degradedCount.get();
  }

  public List<RiskAuditRecord> degradedRecords() {
    synchronized (degradedRecords) {
      return List.copyOf(degradedRecords);
    }
  }

  private SinkResult assessAndPersist(Database db, RiskAuditRecord record, Signal signal) {
    long safeOwner = record.characterId() > 0L ? record.characterId() : 1L;
    String account = resolveAccount(record.characterId());
    long eventTimeMs =
        record.serverTimeMs() > 0L ? record.serverTimeMs() : System.currentTimeMillis();
    FairPlayEnforcementEngine.Decision decision = null;
    try {
      FairPlayEnforcementEngine engine =
          FairPlayRiskRegistry.engineFor(db, account, safeOwner, policy);
      decision = engine.assessMonotonic(safeOwner, eventTimeMs, signal);
      if (db.isReadOnlySnapshot()) {
        notifyListener(decision);
        return degrade(record, decision, "db_read_only_snapshot");
      }
      FairPlayRiskRegistry.persist(db, account, safeOwner, engine);
      persistedCount.incrementAndGet();
      notifyListener(decision);
      return SinkResult.persisted(decision);
    } catch (RuntimeException failure) {
      notifyListener(decision);
      return degrade(record, decision, failure.getClass().getSimpleName());
    }
  }

  private SinkResult degrade(
      RiskAuditRecord record, FairPlayEnforcementEngine.Decision decision, String reason) {
    long count = degradedCount.incrementAndGet();
    synchronized (degradedRecords) {
      if (degradedRecords.size() >= MAX_DEGRADED_HISTORY) {
        degradedRecords.removeFirst();
      }
      degradedRecords.addLast(record);
    }
    log.warn(
        "[l023-fairplay] risk sink degraded reason={} char={} run={} violation={} kind={} degradedCount={}",
        reason,
        record.characterId(),
        record.runId(),
        record.violationType(),
        record.signal().kind(),
        count);
    return SinkResult.degraded(decision, reason);
  }

  private String resolveAccount(long characterId) {
    if (accountResolver == null) {
      return "";
    }
    try {
      return safeAccount(accountResolver.apply(characterId));
    } catch (RuntimeException failure) {
      log.warn(
          "[l023-fairplay] account resolver failed char={}: {}",
          characterId,
          failure.getMessage());
      return "";
    }
  }

  private void notifyListener(FairPlayEnforcementEngine.Decision decision) {
    if (decisionListener == null || decision == null) {
      return;
    }
    try {
      decisionListener.accept(decision);
    } catch (RuntimeException failure) {
      log.warn("[l023-fairplay] decision listener failed: {}", failure.getMessage());
    }
  }

  private static String safeAccount(String raw) {
    return raw == null ? "" : raw.trim();
  }
}
