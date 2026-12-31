// 【模块职责】将未授权 DevEnvSystem 协议触碰桥接至 FairPlay 计分、append-only 取证与封禁断连闭环。
// 【上游入口与下游输出】DevEnvGuardRouter_PR975 调入；仅调用 FairPlayRiskRegistry、FairPlayEnforcementEngine 与 FairPlayBanStore 公开契约。
// 【线程模型与不变量】无共享可变会话状态；计分器按 Database 隔离，持久化失败时记录告警并回落观测，不中断网络事件循环。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持仅用公开 FairPlay API，禁止跳过证据链落库或吞错，改后跑 L002DevEnvCheatGuardTest。

package org.jfzr.expansion.l002;

import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridge connecting unauthorized {@code DevEnvSystem} probes/cheats to {@link FairPlayRiskRegistry}
 * scoring, append-only {@code p9_fairplay_evidence} journaling, and policy-driven ban/disconnect.
 */
public final class L002FairPlayBridge_PR975 {
  public static final String ENFORCE_PROP = "jfzr.p9.fairplayEnforce";
  public static final String PROBE_HARD_PROP = "jfzr.l002.probeHard";

  private static final Logger log = LoggerFactory.getLogger(L002FairPlayBridge_PR975.class);
  private static final int HARD_SIGNAL_WEIGHT = 100;
  private static final int SOFT_PROBE_WEIGHT = 90;
  private static final double DEFAULT_HALF_LIFE_MS = 30_000.0;

  public record EnforcementOutcome(
      FairPlayEnforcementEngine.Decision decision,
      long banId,
      boolean evidenceRecorded,
      boolean disconnected) {
    static EnforcementOutcome disconnectedOnly() {
      return new EnforcementOutcome(null, 0L, false, true);
    }
  }

  private L002FairPlayBridge_PR975() {}

  public static Signal buildSignal(int opcode) {
    if (opcode == L002DevEnvCodec.OP_C2S_CHEAT) {
      return new Signal(Signal.Kind.PHASE, HARD_SIGNAL_WEIGHT, opcode, 0, true);
    }
    boolean hardProbe = isProbeHardEnabled();
    int weight = hardProbe ? HARD_SIGNAL_WEIGHT : SOFT_PROBE_WEIGHT;
    return new Signal(Signal.Kind.PHASE, weight, opcode, 0, hardProbe);
  }

  public static boolean isProbeHardEnabled() {
    String raw = System.getProperty(PROBE_HARD_PROP, "true");
    return !"false".equalsIgnoreCase(raw.trim());
  }

  public static boolean isEnforceActive(Database db) {
    if (!Boolean.getBoolean(ENFORCE_PROP)) {
      return false;
    }
    if (db == null) {
      return true;
    }
    return ServerTuning.factor(db, "enforce") >= 0.5;
  }

  public static EnforcementOutcome reportAndEnforce(
      Database db, SessionManager sessions, Session session, int opcode) {
    return reportAndEnforce(db, sessions, session, opcode, isEnforceActive(db));
  }

  public static EnforcementOutcome reportAndEnforce(
      Database db, SessionManager sessions, Session session, int opcode, boolean enforceActive) {
    if (session == null) {
      return new EnforcementOutcome(null, 0L, false, false);
    }
    if (session.characterId() <= 0) {
      return handlePreCharacterViolation(db, sessions, session, opcode, enforceActive);
    }
    Signal signal = buildSignal(opcode);
    long owner = session.characterId();
    if (db == null) {
      return handleWithoutDatabase(session, owner, signal, enforceActive);
    }
    return persistAndEnforce(db, sessions, session, owner, signal, enforceActive);
  }

  static void revokeAndClose(Session session) {
    if (session == null) {
      return;
    }
    session.revoke();
    if (session.channel() != null) {
      session.channel().close();
    }
  }

  private static EnforcementOutcome handlePreCharacterViolation(
      Database db, SessionManager sessions, Session session, int opcode, boolean enforceActive) {
    String account = L002GmRoleLookup_PR975.normalizeAccount(session.account());
    if (db == null || account.isEmpty()) {
      revokeAndClose(session);
      return EnforcementOutcome.disconnectedOnly();
    }
    long fallbackOwner = session.accountId() > 0L ? session.accountId() : 1L;
    Signal signal = buildSignal(opcode);
    EnforcementOutcome outcome =
        persistAndEnforce(db, sessions, session, fallbackOwner, signal, enforceActive);
    revokeAndClose(session);
    return new EnforcementOutcome(
        outcome.decision(), outcome.banId(), outcome.evidenceRecorded(), true);
  }

  private static EnforcementOutcome handleWithoutDatabase(
      Session session, long owner, Signal signal, boolean enforceActive) {
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(owner, System.currentTimeMillis(), signal);
    SessionObservations.add(null, decision);
    boolean disconnect = enforceActive && isSevereGrade(decision.grade());
    if (disconnect) {
      revokeAndClose(session);
    }
    return new EnforcementOutcome(decision, 0L, false, disconnect);
  }

  private static EnforcementOutcome persistAndEnforce(
      Database db,
      SessionManager sessions,
      Session session,
      long owner,
      Signal signal,
      boolean enforceActive) {
    FairPlayEnforcementEngine.Policy policy = policyFor(db);
    String account = session.account() == null ? "" : session.account().trim();
    FairPlayEnforcementEngine engine = FairPlayRiskRegistry.engineFor(db, account, owner, policy);
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(owner, System.currentTimeMillis(), signal);
    String remoteIp = L002GmRoleLookup_PR975.extractRemoteIp(session);
    try {
      long banId =
          FairPlayBanStore.enforceDecision(
              db, sessions, decision, account, remoteIp, enforceActive);
      boolean disconnect = banId > 0L || (enforceActive && isSevereGrade(decision.grade()));
      if (disconnect) {
        revokeAndClose(session);
      }
      return new EnforcementOutcome(decision, banId, true, disconnect);
    } catch (Exception failure) {
      log.warn(
          "[L002] FairPlay enforceDecision failed, falling back to observation: {}",
          failure.getMessage());
      SessionObservations.add(db, decision);
      boolean disconnect = enforceActive && isSevereGrade(decision.grade());
      if (disconnect) {
        revokeAndClose(session);
      }
      return new EnforcementOutcome(decision, 0L, false, disconnect);
    }
  }

  private static FairPlayEnforcementEngine.Policy policyFor(Database db) {
    try {
      return new FairPlayEnforcementEngine.Policy(
          ServerTuning.factor(db, "observe"),
          ServerTuning.factor(db, "correct"),
          ServerTuning.factor(db, "quarantine"),
          ServerTuning.factor(db, "suspend"),
          DEFAULT_HALF_LIFE_MS);
    } catch (IllegalArgumentException invalid) {
      log.warn("[L002] Invalid ServerTuning FairPlay thresholds, using standard policy");
      return FairPlayEnforcementEngine.Policy.standard();
    }
  }

  private static boolean isSevereGrade(FairPlayEnforcementEngine.Grade grade) {
    return grade == FairPlayEnforcementEngine.Grade.QUARANTINE
        || grade == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND;
  }
}
