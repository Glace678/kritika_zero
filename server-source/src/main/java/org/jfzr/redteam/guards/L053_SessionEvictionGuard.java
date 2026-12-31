// 【模块职责】提供账号分片串行锁与单调会话代际防线，消除顶号切换与在途包分发/选角间的跨线程 TOCTOU 竞态。
// 【上游入口与下游输出】供 GameHandler.claimAccountSession / dispatchTarget 与 RoleSelection.onSelectPlayer 接线调用；零外部存储副作用。
// 【线程模型与不变量】同规范化账号的所有权接管与受保护业务执行共用分片锁；旧会话清理与关通道严格在锁外异步投递至其所属 EventLoop，防止跨线程锁反转死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L053_SessionEvictionToctouRaceTest 验收。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L053_SessionEvictionGuard {
  private static final Logger log = LoggerFactory.getLogger(L053_SessionEvictionGuard.class);
  public static final int DEFAULT_STRIPE_COUNT = 256;

  private final Object[] accountLocks;
  private final ConcurrentHashMap<String, AccountSlot> slots = new ConcurrentHashMap<>();

  public record ClaimResult(boolean accepted, long epoch, List<Session> evictedSessions) {
    public static ClaimResult rejected(long currentEpoch) {
      return new ClaimResult(false, currentEpoch, List.of());
    }
  }

  private static final class AccountSlot {
    private volatile Session owner;
    private volatile long epoch;
  }

  public L053_SessionEvictionGuard() {
    this(DEFAULT_STRIPE_COUNT);
  }

  public L053_SessionEvictionGuard(int stripeCount) {
    if (stripeCount <= 0) {
      throw new IllegalArgumentException("stripeCount must be positive");
    }
    this.accountLocks = new Object[stripeCount];
    for (int i = 0; i < stripeCount; i++) {
      this.accountLocks[i] = new Object();
    }
  }

  public static String normalizeAccount(String account) {
    if (account == null) {
      return "";
    }
    return account.trim().toLowerCase(Locale.ROOT);
  }

  private Object lockFor(String normalizedAccount) {
    int stripe = Math.floorMod(normalizedAccount.hashCode(), this.accountLocks.length);
    return this.accountLocks[stripe];
  }

  public ClaimResult claimAndEvict(Session incoming) {
    return claimAndEvict(incoming, List.of(), null);
  }

  public ClaimResult claimAndEvict(Session incoming, Consumer<Session> onEvictCleanup) {
    return claimAndEvict(incoming, List.of(), onEvictCleanup);
  }

  public ClaimResult claimAndEvict(
      Session incoming,
      Collection<Session> extraCandidates,
      Consumer<Session> onEvictCleanup) {
    if (incoming == null) {
      return ClaimResult.rejected(0L);
    }
    String account = normalizeAccount(incoming.account());
    if (account.isEmpty()) {
      return ClaimResult.rejected(0L);
    }

    long assignedEpoch;
    List<Session> evictedList;
    synchronized (lockFor(account)) {
      AccountSlot slot = this.slots.computeIfAbsent(account, ignored -> new AccountSlot());
      if (incoming.isRevoked()) {
        return ClaimResult.rejected(slot.epoch);
      }
      Set<Session> evicted = collectEvictedLocked(account, incoming, slot.owner, extraCandidates);
      assignedEpoch = slot.epoch + 1L;
      slot.epoch = assignedEpoch;
      slot.owner = incoming;
      for (Session oldSession : evicted) {
        oldSession.revoke();
      }
      evictedList = Collections.unmodifiableList(new ArrayList<>(evicted));
    }

    dispatchEvictionsOutsideLock(evictedList, onEvictCleanup);
    return new ClaimResult(true, assignedEpoch, evictedList);
  }

  public boolean runIfActiveOwner(Session session, Runnable action) {
    if (session == null) {
      return false;
    }
    return runIfActiveOwner(session.account(), session, -1L, action);
  }

  public boolean runIfActiveOwner(String account, Session session, Runnable action) {
    return runIfActiveOwner(account, session, -1L, action);
  }

  public boolean runIfActiveOwner(
      String account, Session session, long expectedEpoch, Runnable action) {
    if (session == null || action == null) {
      return false;
    }
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty()) {
      return false;
    }
    synchronized (lockFor(normalized)) {
      if (!isActiveOwnerLocked(normalized, session, expectedEpoch)) {
        return false;
      }
      action.run();
      return true;
    }
  }

  public boolean runCharacterSelectIfOwner(Session session, Runnable selectAction) {
    if (session == null) {
      return false;
    }
    return runCharacterSelectIfOwner(session.account(), session, selectAction);
  }

  public boolean runCharacterSelectIfOwner(
      String account, Session session, Runnable selectAction) {
    return runIfActiveOwner(account, session, -1L, selectAction);
  }

  public boolean releaseOwnership(Session closing) {
    if (closing == null) {
      return false;
    }
    String normalized = normalizeAccount(closing.account());
    if (normalized.isEmpty()) {
      return false;
    }
    synchronized (lockFor(normalized)) {
      AccountSlot slot = this.slots.get(normalized);
      if (slot == null || slot.owner != closing) {
        return false;
      }
      slot.owner = null;
      return true;
    }
  }

  public boolean isCurrentOwner(String account, Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty()) {
      return false;
    }
    AccountSlot slot = this.slots.get(normalized);
    return slot != null && slot.owner == session;
  }

  public Session currentOwner(String account) {
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty()) {
      return null;
    }
    AccountSlot slot = this.slots.get(normalized);
    return slot == null ? null : slot.owner;
  }

  public long currentEpoch(String account) {
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty()) {
      return 0L;
    }
    AccountSlot slot = this.slots.get(normalized);
    return slot == null ? 0L : slot.epoch;
  }

  public static void closeChannelQuietly(Session session) {
    if (session != null && session.channel() != null) {
      session.channel().close();
    }
  }

  public static void dispatchToSessionEventLoop(Session session, Runnable task) {
    if (task == null) {
      return;
    }
    Channel channel = session == null ? null : session.channel();
    if (channel == null || !channel.isRegistered() || channel.eventLoop() == null) {
      task.run();
      return;
    }
    EventLoop loop = channel.eventLoop();
    if (loop.inEventLoop()) {
      task.run();
      return;
    }
    try {
      loop.execute(task);
    } catch (RejectedExecutionException closing) {
      log.warn("[L053] EventLoop rejected eviction task for session={}, running inline", session.id());
      task.run();
    }
  }

  private boolean isActiveOwnerLocked(String normalizedAccount, Session session, long expectedEpoch) {
    if (session.isRevoked()) {
      return false;
    }
    AccountSlot slot = this.slots.get(normalizedAccount);
    if (slot == null || slot.owner != session) {
      return false;
    }
    return expectedEpoch <= 0L || slot.epoch == expectedEpoch;
  }

  private static Set<Session> collectEvictedLocked(
      String normalizedAccount,
      Session incoming,
      Session currentOwner,
      Collection<Session> extraCandidates) {
    Set<Session> evicted = new LinkedHashSet<>();
    if (currentOwner != null && currentOwner != incoming) {
      evicted.add(currentOwner);
    }
    if (extraCandidates == null) {
      return evicted;
    }
    for (Session candidate : extraCandidates) {
      if (candidate == null || candidate == incoming) {
        continue;
      }
      if (normalizedAccount.equals(normalizeAccount(candidate.account()))) {
        evicted.add(candidate);
      }
    }
    return evicted;
  }

  private static void dispatchEvictionsOutsideLock(
      List<Session> evictedList, Consumer<Session> onEvictCleanup) {
    for (Session oldSession : evictedList) {
      Runnable evictTask = () -> runEvictTask(oldSession, onEvictCleanup);
      dispatchToSessionEventLoop(oldSession, evictTask);
    }
  }

  private static void runEvictTask(Session oldSession, Consumer<Session> onEvictCleanup) {
    try {
      if (onEvictCleanup != null) {
        onEvictCleanup.accept(oldSession);
      }
    } catch (RuntimeException failure) {
      log.warn(
          "[L053] eviction cleanup failed session={} error={}",
          oldSession.id(),
          failure.getMessage());
    } finally {
      closeChannelQuietly(oldSession);
    }
  }
}
