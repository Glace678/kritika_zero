// 【模块职责】封装 L090 选角后窗与角色创删恢复/列表互斥防线门面，受控快拒 R4 撤销态选角异常并提供突发帧逐段熔断。
// 【上游入口与下游输出】供 RoleSelection、CharacterLifecycle、SessionGatewayRouter 与红队压测调用；底层委托 L090_RoleSelectionBarrierGuard。
// 【线程模型与不变量】共享归一化账号互斥锁覆盖选角绑定至装备监听启动；突发帧在锁外逐段校验撤销态，非撤销异常原样上抛不吞错。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门面逻辑后运行 org.jfzr.redteam.race.L090_RoleSelectionPostBindRaceTest 验证 200 轮零泄漏。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L090_RoleLifecycleFacadeGuard {
  public static final int BURST_FRAME_START = 59;
  public static final int BURST_FRAME_END = 147;
  public static final int BURST_FRAME_SKIP = 146;
  private static final String R4_REVOKED_SELECT_MESSAGE = "Session has been revoked";
  private static final Logger log = LoggerFactory.getLogger(L090_RoleLifecycleFacadeGuard.class);

  private L090_RoleLifecycleFacadeGuard() {}

  public static boolean isEnabled() {
    return L090_RoleSelectionBarrierGuard.isEnabled();
  }

  public static String normalizeAccountKey(String account) {
    return L090_RoleSelectionBarrierGuard.normalizeAccountKey(account);
  }

  /**
   * 保护 RoleSelection.onSelectPlayer 选角全链路（unbind -> selectCharacter -> ensureInitialSkills ->
   * equipmentSnapshot -> startEquipmentWatch）与锁外突发帧下发。
   */
  public static boolean executeSelectPlayer(
      SessionManager sessions,
      Database db,
      Session session,
      Runnable postBindCriticalSection,
      Runnable postLockBurst) {
    if (session == null || postBindCriticalSection == null) {
      return false;
    }
    if (!isEnabled()) {
      return L090_RoleSelectionBarrierGuard.executeExclusiveRoleTransition(
          sessions, db, session, postBindCriticalSection, postLockBurst);
    }
    AtomicBoolean revokedAbort = new AtomicBoolean(false);
    Runnable guardedTransition =
        wrapRevokedFastReject("select-player", session, postBindCriticalSection, revokedAbort);
    Runnable guardedBurst =
        postLockBurst == null
            ? null
            : () -> {
              if (revokedAbort.get() || !canContinueBurstSegment(sessions, session)) {
                return;
              }
              postLockBurst.run();
            };
    boolean executed =
        L090_RoleSelectionBarrierGuard.executeExclusiveRoleTransition(
            sessions, db, session, guardedTransition, guardedBurst);
    return executed && !revokedAbort.get();
  }

  /** 逐帧校验撤销态并严格保留原版选角突发包帧序号（59..147，跳过 146）与锁外 IO 原则。 */
  public static int emitSelectedRoleBurstGuarded(
      SessionManager sessions, Session session, IntConsumer frameEmitter) {
    if (session == null || frameEmitter == null) {
      return 0;
    }
    boolean enabled = isEnabled();
    if (enabled && isAccountLockHeldByCurrentThread(session)) {
      throw new IllegalStateException("Selected role burst must run outside account lock");
    }
    int emitted = 0;
    for (int index = BURST_FRAME_START; index <= BURST_FRAME_END; index++) {
      if (index == BURST_FRAME_SKIP) {
        continue;
      }
      if (!emitSingleFrame(sessions, session, frameEmitter, index, enabled)) {
        break;
      }
      emitted++;
    }
    return emitted;
  }

  /** 为 sendSelectedRoleBurst 后续分段（偏好恢复、社交上线、库存恢复标记等）提供逐段撤销熔断检查。 */
  public static boolean runBurstSegment(
      SessionManager sessions, Session session, Runnable segment) {
    if (session == null || segment == null) {
      return false;
    }
    if (!isEnabled()) {
      segment.run();
      return true;
    }
    synchronized (session.detachLock()) {
      if (!canContinueBurstSegment(sessions, session)) {
        return false;
      }
      segment.run();
      return true;
    }
  }

  private static boolean emitSingleFrame(
      SessionManager sessions,
      Session session,
      IntConsumer frameEmitter,
      int index,
      boolean enabled) {
    if (!enabled) {
      frameEmitter.accept(index);
      return true;
    }
    synchronized (session.detachLock()) {
      if (!canContinueBurstSegment(sessions, session)) {
        return false;
      }
      frameEmitter.accept(index);
      return true;
    }
  }

  public static boolean canContinueBurstSegment(SessionManager sessions, Session session) {
    if (session == null) {
      return false;
    }
    if (!isEnabled()) {
      return true;
    }
    if (L090_RoleSelectionBarrierGuard.canEmitSelectedRoleBurst(sessions, session)) {
      return true;
    }
    closeStaleChannel(session);
    return false;
  }

  public static boolean guardCreatePlayer(
      SessionManager sessions, Database db, Session session, Runnable op) {
    return guardLifecycleEntry("create-player", sessions, db, session, op);
  }

  public static boolean guardDeletePlayer(
      SessionManager sessions, Database db, Session session, Runnable op) {
    return guardLifecycleEntry("delete-player", sessions, db, session, op);
  }

  public static boolean guardRestorePlayer(
      SessionManager sessions, Database db, Session session, Runnable op) {
    return guardLifecycleEntry("restore-player", sessions, db, session, op);
  }

  public static boolean guardListPlayers(
      SessionManager sessions, Database db, Session session, Runnable op) {
    return guardLifecycleEntry("list-players", sessions, db, session, op);
  }

  public static boolean executeAccountHandoff(
      SessionManager sessions, Database db, Session incoming, Runnable handoffBody) {
    return L090_RoleSelectionBarrierGuard.executeExclusiveAccountHandoff(
        sessions, db, incoming, handoffBody);
  }

  public static boolean isRevokedSelectException(Session session, IllegalStateException ex) {
    if (ex == null) {
      return false;
    }
    String message = ex.getMessage();
    if (R4_REVOKED_SELECT_MESSAGE.equals(message)) {
      return true;
    }
    return session != null && session.isRevoked() && message != null && message.contains("revoked");
  }

  private static boolean guardLifecycleEntry(
      String opName, SessionManager sessions, Database db, Session session, Runnable op) {
    if (session == null || op == null) {
      return false;
    }
    if (!isEnabled()) {
      return L090_RoleSelectionBarrierGuard.guardCharacterLifecycleOp(sessions, db, session, op);
    }
    AtomicBoolean revokedAbort = new AtomicBoolean(false);
    Runnable guardedOp = wrapRevokedFastReject(opName, session, op, revokedAbort);
    boolean executed =
        L090_RoleSelectionBarrierGuard.guardCharacterLifecycleOp(sessions, db, session, guardedOp);
    return executed && !revokedAbort.get();
  }

  private static Runnable wrapRevokedFastReject(
      String opName, Session session, Runnable body, AtomicBoolean revokedAbort) {
    return () -> {
      try {
        body.run();
      } catch (IllegalStateException ex) {
        if (!isRevokedSelectException(session, ex)) {
          throw ex;
        }
        revokedAbort.set(true);
        log.warn(
            "[L090] 受控快拒 R4 撤销态异常 op={} account={} session={} msg={}",
            opName,
            session.account(),
            session.id(),
            ex.getMessage());
        closeStaleChannel(session);
      }
    };
  }

  private static boolean isAccountLockHeldByCurrentThread(Session session) {
    String key = normalizeAccountKey(session.account());
    return !key.isEmpty() && L090_RoleSelectionBarrierGuard.accountLock(key).isHeldByCurrentThread();
  }

  private static void closeStaleChannel(Session session) {
    Channel channel = session.channel();
    if (channel != null && channel.isOpen()) {
      channel.close();
    }
  }
}
