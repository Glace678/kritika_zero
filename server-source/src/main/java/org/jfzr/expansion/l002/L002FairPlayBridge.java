// 【模块职责】将 L002 内存剖析违规事件桥接至 FairPlayRiskRegistry 计分与 FairPlayBanStore 取证断连。
// 【上游入口与下游输出】L002MemoryProfileGuard 调用；写入 p9_fairplay_evidence 并按策略触发封禁与断连。
// 【线程模型与不变量】依赖 FairPlayRiskRegistry 与 FairPlayBanStore 内部同步；日志仅输出清洗后的脱敏元数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整信号权重或断连判定后运行 L002MemoryProfileGuardTest。
package org.jfzr.expansion.l002;

import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bridges L002 memory-profile guard violations into FairPlay scoring, evidence journal, and kicks. */
public final class L002FairPlayBridge {
  private static final Logger log = LoggerFactory.getLogger(L002FairPlayBridge.class);

  public record EnforcementReceipt(
      double score,
      FairPlayEnforcementEngine.Grade grade,
      long banId,
      boolean disconnected,
      boolean evidencePersisted) {}

  private final FairPlayEnforcementEngine.Policy policy;
  private final boolean enforceActive;

  public L002FairPlayBridge() {
    this(FairPlayEnforcementEngine.Policy.standard(), true);
  }

  public L002FairPlayBridge(FairPlayEnforcementEngine.Policy policy, boolean enforceActive) {
    this.policy = policy == null ? FairPlayEnforcementEngine.Policy.standard() : policy;
    this.enforceActive = enforceActive;
  }

  public EnforcementReceipt reportViolation(
      Database db,
      SessionManager sessions,
      Session session,
      int opcode,
      int bodyLength,
      Signal signal,
      String reason,
      String sanitizedSummary,
      long nowMs) {
    if (db == null || signal == null || signal.allowedEvent()) {
      return new EnforcementReceipt(0.0, FairPlayEnforcementEngine.Grade.PASS, 0L, false, false);
    }
    String account = resolveAccount(session);
    long ownerId = resolveOwnerId(session, account);
    long effectiveNow = Math.max(0L, nowMs);
    FairPlayEnforcementEngine engine =
        FairPlayRiskRegistry.engineFor(db, account, ownerId, policy);
    FairPlayEnforcementEngine.Decision decision = engine.assessMonotonic(ownerId, effectiveNow, signal);
    String remoteIp = L002GmRoleLookup.extractRemoteIp(session);
    long banId = 0L;
    boolean persisted = false;
    try {
      banId = FairPlayBanStore.enforceDecision(db, sessions, decision, account, remoteIp, enforceActive);
      persisted = true;
    } catch (Exception failure) {
      log.error(
          "[L002-FairPlay] enforceDecision failed op={} account={} err={}",
          formatOpcode(opcode),
          L002LogSanitizer.sanitizeMetadata(account),
          L002LogSanitizer.sanitizeMetadata(failure.getMessage()));
    }
    boolean disconnected = disconnectIfRequired(session, decision);
    logSanitizedAudit(account, ownerId, opcode, bodyLength, reason, sanitizedSummary, decision, disconnected);
    return new EnforcementReceipt(decision.score(), decision.grade(), banId, disconnected, persisted);
  }

  private boolean disconnectIfRequired(
      Session session, FairPlayEnforcementEngine.Decision decision) {
    if (!enforceActive || decision == null) {
      return false;
    }
    boolean escalate =
        decision.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
            || decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND;
    if (!escalate) {
      return false;
    }
    if (session != null) {
      session.revoke();
      if (session.channel() != null && session.channel().isOpen()) {
        session.channel().close();
      }
    }
    return true;
  }

  private void logSanitizedAudit(
      String account,
      long ownerId,
      int opcode,
      int bodyLength,
      String reason,
      String sanitizedSummary,
      FairPlayEnforcementEngine.Decision decision,
      boolean disconnected) {
    log.warn(
        "[L002-Guard] rejected op={} account={} owner={} len={} reason={} score={} grade={} kicked={} meta={}",
        formatOpcode(opcode),
        L002LogSanitizer.sanitizeMetadata(account),
        ownerId,
        bodyLength,
        L002LogSanitizer.sanitizeMetadata(reason),
        String.format(java.util.Locale.ROOT, "%.1f", decision.score()),
        decision.grade(),
        disconnected,
        L002LogSanitizer.sanitizeMetadata(sanitizedSummary));
  }

  private static String resolveAccount(Session session) {
    if (session != null && session.account() != null && !session.account().isBlank()) {
      return session.account().trim();
    }
    if (session != null && session.id() != null && !session.id().isBlank()) {
      return "anon:" + L002LogSanitizer.sanitizeMetadata(session.id());
    }
    return "anon:unknown";
  }

  private static long resolveOwnerId(Session session, String account) {
    if (session != null && session.characterId() > 0) {
      return session.characterId();
    }
    if (session != null && session.accountId() > 0L) {
      return session.accountId();
    }
    long hash = Math.abs((long) account.hashCode());
    return hash > 0L ? hash : 1L;
  }

  private static String formatOpcode(int opcode) {
    return String.format("0x%04X", opcode & 0xFFFF);
  }
}
