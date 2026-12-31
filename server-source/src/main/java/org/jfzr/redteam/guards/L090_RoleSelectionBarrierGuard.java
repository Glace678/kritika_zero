// 【模块职责】提供账号级选角与角色生命周期原子互斥栅栏、双检所有权及前置批写落盘能力。
// 【上游入口与下游输出】供 RoleSelection、CharacterLifecycle、SessionGatewayRouter 与红队回归接线调用；协作 SessionManager 与 P12WaveRouter。
// 【线程模型与不变量】按归一化账号键加锁，锁内禁止阻塞网络发送；撤销或失权会话不得执行选角绑定、装备轮询或角色变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改栅栏语义后运行 org.jfzr.redteam.race.L090_RoleSelectionToctouRaceTest 验证零泄漏与降级开关。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.data.Database;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L090_RoleSelectionBarrierGuard {
  public static final String ENABLED_PROPERTY = "jfzr.l090.roleBarrier";
  private static final Logger log = LoggerFactory.getLogger(L090_RoleSelectionBarrierGuard.class);
  private static final ConcurrentHashMap<String, ReentrantLock> ACCOUNT_LOCKS =
      new ConcurrentHashMap<>();

  private L090_RoleSelectionBarrierGuard() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  /** 与 L090_InflightWriteDrainGuard 共享同一归一化账号键规则。 */
  public static String normalizeAccountKey(String account) {
    if (account == null) {
      return "";
    }
    String trimmed = account.trim();
    return trimmed.isEmpty() ? "" : trimmed.toLowerCase(Locale.ROOT);
  }

  public static ReentrantLock accountLock(String account) {
    String key = normalizeAccountKey(account);
    if (key.isEmpty()) {
      throw new IllegalArgumentException("account key must not be blank");
    }
    return ACCOUNT_LOCKS.computeIfAbsent(key, ignored -> new ReentrantLock());
  }

  public static boolean executeExclusiveRoleTransition(
      SessionManager sessions, Database db, Session session, Runnable transitionBody) {
    return executeExclusiveRoleTransition(sessions, db, session, transitionBody, null);
  }

  public static boolean executeExclusiveRoleTransition(
      SessionManager sessions,
      Database db,
      Session session,
      Runnable transitionBody,
      Runnable postLockBurst) {
    if (session == null || transitionBody == null) {
      return false;
    }
    if (!isEnabled()) {
      transitionBody.run();
      if (postLockBurst != null) {
        postLockBurst.run();
      }
      return true;
    }
    if (sessions == null) {
      return false;
    }
    String accountKey = normalizeAccountKey(session.account());
    if (accountKey.isEmpty()) {
      return false;
    }
    boolean committed = runGuardedTransition(sessions, db, session, accountKey, transitionBody);
    if (!committed) {
      return false;
    }
    if (postLockBurst == null) {
      return true;
    }
    if (!canEmitSelectedRoleBurst(sessions, session)) {
      closeStaleChannel(session);
      return false;
    }
    postLockBurst.run();
    return true;
  }

  public static boolean guardCharacterLifecycleOp(
      SessionManager sessions, Session session, Runnable op) {
    return guardCharacterLifecycleOp(sessions, null, session, op);
  }

  public static boolean guardCharacterLifecycleOp(
      SessionManager sessions, Database db, Session session, Runnable op) {
    if (session == null || op == null) {
      return false;
    }
    if (!isEnabled()) {
      op.run();
      return true;
    }
    if (sessions == null) {
      return false;
    }
    String accountKey = normalizeAccountKey(session.account());
    if (accountKey.isEmpty()) {
      return false;
    }
    ReentrantLock lock = ACCOUNT_LOCKS.computeIfAbsent(accountKey, ignored -> new ReentrantLock());
    lock.lock();
    try {
      awaitInflightExitAndFlush(sessions, db, accountKey, session);
      if (!isActiveUnrevokedOwner(sessions, session)) {
        logStaleReject("lifecycle", session);
        closeStaleChannel(session);
        return false;
      }
      op.run();
      return isActiveUnrevokedOwner(sessions, session);
    } finally {
      lock.unlock();
    }
  }

  public static boolean executeExclusiveAccountHandoff(
      SessionManager sessions, Database db, Session incoming, Runnable handoffBody) {
    if (incoming == null || handoffBody == null) {
      return false;
    }
    if (!isEnabled()) {
      handoffBody.run();
      return true;
    }
    String accountKey = normalizeAccountKey(incoming.account());
    if (accountKey.isEmpty()) {
      return false;
    }
    ReentrantLock lock = ACCOUNT_LOCKS.computeIfAbsent(accountKey, ignored -> new ReentrantLock());
    lock.lock();
    try {
      handoffBody.run();
      if (db != null) {
        P12WaveRouter.flushBatchEngine(db);
      }
      return true;
    } finally {
      lock.unlock();
    }
  }

  public static boolean canEmitSelectedRoleBurst(SessionManager sessions, Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    return sessions == null || sessions.isActiveAccountOwner(session);
  }

  private static boolean runGuardedTransition(
      SessionManager sessions,
      Database db,
      Session session,
      String accountKey,
      Runnable transitionBody) {
    ReentrantLock lock = ACCOUNT_LOCKS.computeIfAbsent(accountKey, ignored -> new ReentrantLock());
    lock.lock();
    try {
      awaitInflightExitAndFlush(sessions, db, accountKey, session);
      if (!isActiveUnrevokedOwner(sessions, session)) {
        logStaleReject("select-player", session);
        closeStaleChannel(session);
        return false;
      }
      transitionBody.run();
      return isActiveUnrevokedOwner(sessions, session);
    } finally {
      lock.unlock();
    }
  }

  private static void awaitInflightExitAndFlush(
      SessionManager sessions, Database db, String accountKey, Session currentSession) {
    for (Session other : sessions.all()) {
      if (other == null || other == currentSession) {
        continue;
      }
      if (!other.isRevoked()) {
        continue;
      }
      if (accountKey.equals(normalizeAccountKey(other.account()))) {
        synchronized (other.detachLock()) {
          // 等待在途旧会话退出临界区（detachCharacterRuntime / unbindActiveCharacter）完成
        }
      }
    }
    if (db != null) {
      P12WaveRouter.flushBatchEngine(db);
    }
  }

  private static boolean isActiveUnrevokedOwner(SessionManager sessions, Session session) {
    return !session.isRevoked() && sessions.isActiveAccountOwner(session);
  }

  private static void logStaleReject(String opName, Session session) {
    log.warn(
        "[L090] 拦截撤销/失权会话执行 {} account={} session={} revoked={}",
        opName,
        session.account(),
        session.id(),
        session.isRevoked());
  }

  private static void closeStaleChannel(Session session) {
    Channel channel = session.channel();
    if (channel != null && channel.isOpen()) {
      channel.close();
    }
  }
}
