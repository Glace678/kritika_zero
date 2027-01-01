// 【模块职责】提供账号分片串行锁与单调会话代际防线，消除顶号切换与在途包分发/选角间的跨线程 TOCTOU 竞态。
// 【上游入口与下游输出】供 GameHandler.claimAccountSession / dispatchTarget 与 RoleSelection.onSelectPlayer 接线调用；零外部存储副作用。
// 【线程模型与不变量】同规范化账号的所有权接管与受保护业务执行共用分片锁；旧会话清理与关通道严格在锁外异步投递至其所属 EventLoop，防止跨线程锁反转死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L053_SessionEvictionToctouRaceTest 验收。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L053_SessionEvictionGuard {
  private static final Logger log = LoggerFactory.getLogger(L053_SessionEvictionGuard.class);
  public static final int DEFAULT_STRIPE_COUNT = 256;
  public static final int DEFAULT_MAX_PENDING_FRAMES = 16;
  public static final int OP_SWITCH_CHANNEL = 46725;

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

  public static boolean shouldDrainOnOwnerEventLoop(Session oldSession) {
    if (oldSession == null) {
      return false;
    }
    Channel channel = oldSession.channel();
    if (channel == null || !channel.isRegistered()) {
      return false;
    }
    EventLoop loop = channel.eventLoop();
    return loop != null && !loop.isShuttingDown() && !loop.inEventLoop();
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

  public enum BufferStatus {
    NOT_PENDING,
    BUFFERED,
    REJECTED_DUPLICATE_SWITCH,
    REJECTED_OVERFLOW,
    REJECTED_INACTIVE
  }

  public static final class PendingHandoverBuffer {
    private final int maxFramesPerSession;
    private final ConcurrentHashMap<Session, PendingQueue> queues = new ConcurrentHashMap<>();

    private static final class PendingQueue {
      private final Deque<Packet> frames = new ArrayDeque<>();
      private boolean completed;
      private boolean aborted;
    }

    public PendingHandoverBuffer() {
      this(DEFAULT_MAX_PENDING_FRAMES);
    }

    public PendingHandoverBuffer(int maxFramesPerSession) {
      if (maxFramesPerSession <= 0) {
        throw new IllegalArgumentException("maxFramesPerSession must be positive");
      }
      this.maxFramesPerSession = maxFramesPerSession;
    }

    public boolean beginHandover(Session session) {
      if (session == null || session.isRevoked()) {
        return false;
      }
      this.queues.put(session, new PendingQueue());
      return true;
    }

    public boolean isPending(Session session) {
      return session != null && this.queues.containsKey(session);
    }

    public BufferStatus offer(Session session, Packet packet) {
      PendingQueue queue = session == null ? null : this.queues.get(session);
      if (queue == null) {
        return BufferStatus.NOT_PENDING;
      }
      if (packet == null) {
        return BufferStatus.REJECTED_INACTIVE;
      }
      BufferStatus status;
      synchronized (queue) {
        status = offerLocked(session, queue, packet);
      }
      if (status == BufferStatus.REJECTED_DUPLICATE_SWITCH
          || status == BufferStatus.REJECTED_OVERFLOW) {
        session.revoke();
        closeChannelQuietly(session);
      }
      return status;
    }

    private BufferStatus offerLocked(Session session, PendingQueue queue, Packet packet) {
      if (queue.aborted || session.isRevoked()) {
        return BufferStatus.REJECTED_INACTIVE;
      }
      if (queue.completed) {
        return BufferStatus.NOT_PENDING;
      }
      if (packet.opcode() == OP_SWITCH_CHANNEL) {
        return abortQueueLocked(session, queue, BufferStatus.REJECTED_DUPLICATE_SWITCH);
      }
      if (queue.frames.size() >= this.maxFramesPerSession) {
        return abortQueueLocked(session, queue, BufferStatus.REJECTED_OVERFLOW);
      }
      queue.frames.addLast(packet);
      return BufferStatus.BUFFERED;
    }

    private BufferStatus abortQueueLocked(Session session, PendingQueue queue, BufferStatus reason) {
      queue.aborted = true;
      queue.frames.clear();
      this.queues.remove(session, queue);
      return reason;
    }

    public List<Packet> completeAndDrain(Session session) {
      PendingQueue queue = session == null ? null : this.queues.remove(session);
      if (queue == null) {
        return List.of();
      }
      synchronized (queue) {
        if (queue.aborted || queue.completed) {
          queue.frames.clear();
          return List.of();
        }
        queue.completed = true;
        List<Packet> drained = List.copyOf(queue.frames);
        queue.frames.clear();
        return drained;
      }
    }

    public boolean completeAndReplay(
        Session session,
        Runnable postActivateHook,
        Consumer<Packet> dispatcher,
        Runnable onRollback) {
      List<Packet> drained = completeAndDrain(session);
      if (session == null || session.isRevoked() || !runPostActivateHook(session, postActivateHook)) {
        rollbackHandover(session, onRollback);
        return false;
      }
      if (dispatcher == null) {
        return !session.isRevoked();
      }
      for (Packet packet : drained) {
        if (session.isRevoked()) {
          return false;
        }
        dispatcher.accept(packet);
      }
      return !session.isRevoked();
    }

    public int abort(Session session) {
      PendingQueue queue = session == null ? null : this.queues.remove(session);
      if (queue == null) {
        return 0;
      }
      synchronized (queue) {
        queue.aborted = true;
        int discarded = queue.frames.size();
        queue.frames.clear();
        return discarded;
      }
    }

    public int pendingCount(Session session) {
      PendingQueue queue = session == null ? null : this.queues.get(session);
      if (queue == null) {
        return 0;
      }
      synchronized (queue) {
        return queue.frames.size();
      }
    }

    private static boolean runPostActivateHook(Session session, Runnable postActivateHook) {
      if (postActivateHook == null) {
        return true;
      }
      try {
        postActivateHook.run();
        return true;
      } catch (RuntimeException failure) {
        log.warn("[L053] handover hook failed session={} error={}", session.id(), failure.getMessage());
        return false;
      }
    }

    private static void rollbackHandover(Session session, Runnable onRollback) {
      if (session != null) {
        session.revoke();
      }
      if (onRollback != null) {
        onRollback.run();
      }
      closeChannelQuietly(session);
    }
  }
}
