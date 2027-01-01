// 【模块职责】验证账号键大小写归一化、并发顶号与撤销原子性及改名孤儿键清理。
// 【上游入口与下游输出】直接构造 AccountRegistry、SessionManager 与 Session 执行无头并发压测。
// 【线程模型与不变量】任意时刻同账号活跃所有者严格 <= 1，已撤销会话永不复活，改名或清空后不留孤儿键。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 session 包索引或撤销协同逻辑后须复跑本用例。
package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L141AccountOwnershipTest {
  private static final int STRESS_THREADS = 32;
  private static final int STRESS_ROUNDS = 200;
  private static final String[] CASE_VARIANTS = {"Alice", "alice", "ALICE", "  Alice  "};
  private static int checks;

  private L141AccountOwnershipTest() {}

  public static void main(String[] args) throws Exception {
    testAccountRegistryCaseNormalization();
    testAccountRegistryConcurrentCaseIssue();
    testSessionManagerCaseInsensitiveOwnership();
    testSessionManagerClosedChannelRejected();
    testConcurrentClaimAndRevokeStress();
    testAccountRenameAndClearNoOrphanKey();
    testConcurrentClaimAndRenameNoOrphanKey();
    testMixedCaseLazyEvictionCleansOwnershipAndRoom();
    testRevokeAccountSessionsAndSingleRevokeCleanup();
    testGetAndSceneSerialRejectDeadSessions();
    System.out.println("PASS L141AccountOwnershipTest checks=" + checks);
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static void testAccountRegistryCaseNormalization() {
    AccountRegistry registry = new AccountRegistry();
    String firstToken = registry.issue("Ch1", "Alice");
    String secondToken = registry.issue("Ch1", "alice");
    check(!registry.claim("Ch1", "Alice", firstToken), "Alice token evicted by alice issue");
    check(!registry.claim("Ch1", "alice", firstToken), "evicted token cannot be claimed by alice");
    check(registry.claim("Ch1", "  ALICE ", secondToken), "latest token matches normalized account");
    check(!registry.claim("Ch1", "alice", secondToken), "claimed token cannot be reused");
    check(!registry.claim("Ch1", "   ", secondToken), "blank account rejected on claim");
  }

  private static void testAccountRegistryConcurrentCaseIssue() throws Exception {
    AccountRegistry registry = new AccountRegistry();
    int workers = 16;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      CyclicBarrier barrier = new CyclicBarrier(workers);
      List<Future<String>> futures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        String acct = CASE_VARIANTS[i % CASE_VARIANTS.length];
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  return registry.issue("Ch1", acct);
                }));
      }
      List<String> tokens = new ArrayList<>(workers);
      for (Future<String> future : futures) {
        tokens.add(future.get(5, TimeUnit.SECONDS));
      }
      int claimed = 0;
      for (String token : tokens) {
        if (registry.claim("Ch1", "alice", token)) {
          claimed++;
        }
      }
      check(claimed == 1, "concurrent case-variant issue keeps exactly 1 valid ticket");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testSessionManagerCaseInsensitiveOwnership() throws Exception {
    SessionManager manager = new SessionManager();
    Session s1 = new Session("s-upper", null, Stage.GAME);
    s1.account("Alice");
    Session s2 = new Session("s-lower", null, Stage.GAME);
    s2.account("alice");

    check(manager.claimAccountOwnership(s1) == null, "first claim under Alice returns null");
    check(manager.isActiveAccountOwner(s1), "s1 is active owner");
    check(manager.activeAccountOwner("ALICE") == s1, "activeAccountOwner normalizes lookup");

    Session displaced = manager.claimAccountOwnership(s2);
    check(displaced == s1, "alice claim displaces Alice owner");
    check(!manager.isActiveAccountOwner(s1), "old owner is no longer active");
    check(manager.isActiveAccountOwner(s2), "new owner is active");
    check(manager.activeAccountOwner("  Alice ") == s2, "normalized lookup points to s2");

    verifyConcurrentCaseOwnershipRace(manager);
  }

  private static void verifyConcurrentCaseOwnershipRace(SessionManager manager) throws Exception {
    int workers = 16;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      for (int round = 0; round < 50; round++) {
        CyclicBarrier barrier = new CyclicBarrier(workers);
        List<Session> sessions = new ArrayList<>(workers);
        List<Future<?>> futures = new ArrayList<>(workers);
        for (int i = 0; i < workers; i++) {
          Session s = new Session("race-" + round + "-" + i, null, Stage.GAME);
          s.account(CASE_VARIANTS[i % CASE_VARIANTS.length]);
          sessions.add(s);
          futures.add(
              pool.submit(
                  () -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    manager.claimAccountOwnership(s);
                    return null;
                  }));
        }
        for (Future<?> f : futures) {
          f.get(5, TimeUnit.SECONDS);
        }
        assertAtMostOneOwner(manager, sessions, "alice", "case-race-" + round, true);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testSessionManagerClosedChannelRejected() {
    SessionManager manager = new SessionManager();
    EmbeddedChannel openCh = new EmbeddedChannel();
    EmbeddedChannel closedCh = new EmbeddedChannel();
    closedCh.close();
    try {
      Session live = new Session("live-ch", openCh, Stage.GAME);
      live.account("ChannelUser");
      Session dead = new Session("dead-ch", closedCh, Stage.GAME);
      dead.account("channeluser");

      check(manager.claimAccountOwnership(live) == null, "live channel claims ownership");
      check(manager.claimAccountOwnership(dead) == null, "closed channel cannot displace owner");
      check(manager.activeAccountOwner("channeluser") == live, "live owner retained");
      check(!manager.isActiveAccountOwner(dead), "closed channel is not owner");
    } finally {
      openCh.finishAndReleaseAll();
      closedCh.finishAndReleaseAll();
    }
  }

  private static void testConcurrentClaimAndRevokeStress() throws Exception {
    SessionManager manager = new SessionManager();
    ExecutorService pool = Executors.newFixedThreadPool(STRESS_THREADS);
    try {
      for (int round = 0; round < STRESS_ROUNDS; round++) {
        runSingleStressRound(manager, pool, round);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runSingleStressRound(
      SessionManager manager, ExecutorService pool, int round) throws Exception {
    String base = "stress_" + (round % 4);
    String[] variants = {base, base.toUpperCase(java.util.Locale.ROOT), " " + base + " "};
    CyclicBarrier barrier = new CyclicBarrier(STRESS_THREADS);
    List<Session> sessions = new ArrayList<>(STRESS_THREADS);
    List<Future<?>> futures = new ArrayList<>(STRESS_THREADS);
    for (int i = 0; i < STRESS_THREADS; i++) {
      Session s = new Session("stress-" + round + "-" + i, null, Stage.GAME);
      s.account(variants[i % variants.length]);
      sessions.add(s);
    }
    for (int i = 0; i < STRESS_THREADS; i++) {
      final int idx = i;
      futures.add(
          pool.submit(
              () -> {
                Session self = sessions.get(idx);
                Session peer = sessions.get((idx + 1) % STRESS_THREADS);
                barrier.await(5, TimeUnit.SECONDS);
                int mode = ThreadLocalRandom.current().nextInt(4);
                if (mode == 0) {
                  self.revoke();
                  manager.claimAccountOwnership(self);
                } else if (mode == 1) {
                  Session prev = manager.claimAccountOwnership(self);
                  self.revoke();
                  if (prev != null) {
                    prev.revoke();
                  }
                } else if (mode == 2) {
                  peer.revoke();
                  manager.claimAccountOwnership(self);
                } else {
                  manager.claimAccountOwnership(self);
                }
                return null;
              }));
    }
    for (Future<?> f : futures) {
      f.get(5, TimeUnit.SECONDS);
    }
    assertAtMostOneOwner(manager, sessions, base, "stress-round-" + round, false);
    for (Session s : sessions) {
      manager.releaseAccountOwnership(s);
    }
  }

  private static void assertAtMostOneOwner(
      SessionManager manager,
      List<Session> sessions,
      String account,
      String label,
      boolean requireNonNull) {
    Session owner = manager.activeAccountOwner(account);
    if (requireNonNull) {
      check(owner != null, label + ": expected non-null owner");
    }
    check(owner == null || !owner.isRevoked(), label + ": revoked session resurrected as owner");
    check(
        manager.activeAccountOwner(account.toUpperCase(java.util.Locale.ROOT)) == owner,
        label + ": uppercase lookup mismatch");
    int activeCount = 0;
    for (Session s : sessions) {
      if (manager.isActiveAccountOwner(s)) {
        activeCount++;
        check(!s.isRevoked(), label + ": revoked session reports isActiveAccountOwner");
        check(s == owner, label + ": active session differs from activeAccountOwner");
      }
    }
    check(activeCount <= 1, label + ": multiple active owners=" + activeCount);
    if (owner != null) {
      check(activeCount == 1, label + ": owner not reflected in isActiveAccountOwner");
    }
  }

  private static void testAccountRenameAndClearNoOrphanKey() {
    SessionManager manager = new SessionManager();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new Session("rename-1", ch, Stage.GAME);
      manager.add(s);
      s.account("old_name");
      check(manager.claimAccountOwnership(s) == null, "claim old_name succeeds");
      check(manager.activeAccountOwner("OLD_NAME") == s, "old_name owned before rename");

      s.account("new_name");
      check(manager.activeAccountOwner("old_name") == null, "old_name released on rename");
      check(!manager.isActiveAccountOwner(s), "renamed session no longer owns old_name");
      manager.remove(s);
      check(manager.activeAccountOwner("old_name") == null, "old_name null after remove");
      check(manager.activeAccountOwner("new_name") == null, "new_name null after remove");
    } finally {
      ch.finishAndReleaseAll();
    }

    Session s2 = new Session("clear-1", null, Stage.GAME);
    s2.account("ClearMe");
    check(manager.claimAccountOwnership(s2) == null, "claim ClearMe succeeds");
    s2.account("");
    check(manager.activeAccountOwner("clearme") == null, "clearing account releases ownership");
  }

  private static void testConcurrentClaimAndRenameNoOrphanKey() throws Exception {
    SessionManager manager = new SessionManager();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 100; round++) {
        String newAccount = "NewAcct_" + round;
        Session s = new Session("cr-" + round, null, Stage.GAME);
        s.account("OldAcct_" + round);
        CyclicBarrier barrier = new CyclicBarrier(2);
        Future<?> f1 =
            pool.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  manager.claimAccountOwnership(s);
                  return null;
                });
        Future<?> f2 =
            pool.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  s.account(newAccount);
                  return null;
                });
        f1.get(5, TimeUnit.SECONDS);
        f2.get(5, TimeUnit.SECONDS);
        check(
            manager.activeAccountOwner("oldacct_" + round) == null,
            "concurrent claim+rename left no orphan key in round " + round);
        manager.releaseAccountOwnership(s);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static Map<?, ?> activeGameMap(SessionManager manager) throws Exception {
    Field f = SessionManager.class.getDeclaredField("activeGameByAccount");
    f.setAccessible(true);
    return (Map<?, ?>) f.get(manager);
  }

  private static Object sessionField(Session session, String name) throws Exception {
    Field f = Session.class.getDeclaredField(name);
    f.setAccessible(true);
    return f.get(session);
  }

  private static void testMixedCaseLazyEvictionCleansOwnershipAndRoom() throws Exception {
    assertMixedCaseEvictedBy("mc-all", m -> m.all());
    assertMixedCaseEvictedBy("mc-stage", m -> m.byStage(Stage.GAME));
    assertMixedCaseEvictedBy(
        "mc-serial",
        m -> {
          EmbeddedChannel peerCh = new EmbeddedChannel();
          try {
            Session peer = new Session("mc-peer", peerCh, Stage.GAME);
            m.add(peer);
            m.sceneSerial(peer);
            m.remove(peer);
          } finally {
            peerCh.finishAndReleaseAll();
          }
        });
  }

  private static void assertMixedCaseEvictedBy(
      String id, java.util.function.Consumer<SessionManager> trigger) throws Exception {
    SessionManager manager = new SessionManager();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session dead = new Session(id, ch, Stage.GAME);
      dead.account("Alice");
      StageRoom initialRoom = dead.stageRoom();
      manager.add(dead);
      check(manager.claimAccountOwnership(dead) == null, id + ": mixed-case Alice claims ownership");
      ch.close().syncUninterruptibly();

      trigger.accept(manager);
      check(manager.size() == 0, id + ": sessions map empty after eviction");
      check(activeGameMap(manager).isEmpty(), id + ": activeGameByAccount empty after eviction");
      check(sessionField(dead, "ownedManager") == null, id + ": ownedManager unbound on eviction");
      check(sessionField(dead, "ownedAccountKey") == null, id + ": ownedAccountKey unbound");
      check(initialRoom.waveSerials().isRetired(), id + ": StageRoom retired on eviction");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testRevokeAccountSessionsAndSingleRevokeCleanup() throws Exception {
    SessionManager manager = new SessionManager();
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    try {
      Session s1 = new Session("rev-acct-1", ch1, Stage.GAME);
      s1.account("Alice");
      StageRoom room1 = s1.stageRoom();
      manager.add(s1);
      manager.claimAccountOwnership(s1);

      int revoked = manager.revokeAccountSessions("Alice");
      check(revoked >= 1, "revokeAccountSessions returns >= 1");
      check(manager.size() == 0, "revokeAccountSessions removes session from sessions map");
      check(manager.get(s1.id()) == null, "get() returns null after revokeAccountSessions");
      check(activeGameMap(manager).isEmpty(), "activeGameByAccount empty after revokeAccountSessions");
      check(room1.waveSerials().isRetired(), "StageRoom retired by revokeAccountSessions");
      check(!ch1.isOpen(), "channel closed by revokeAccountSessions");

      Session s2 = new Session("rev-single-2", ch2, Stage.GAME);
      s2.account("Bob");
      StageRoom room2 = s2.stageRoom();
      s2.revoke();
      check(room2.waveSerials().isRetired(), "Session.revoke() retires StageRoom");
      s2.leaveStageRoom();
      check(room2.waveSerials().isRetired(), "repeated leaveStageRoom() remains idempotent");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testGetAndSceneSerialRejectDeadSessions() throws Exception {
    SessionManager manager = new SessionManager();
    EmbeddedChannel chClosed = new EmbeddedChannel();
    EmbeddedChannel chRevoked = new EmbeddedChannel();
    try {
      Session closed = new Session("dead-closed", chClosed, Stage.GAME);
      closed.account("Carol");
      StageRoom closedRoom = closed.stageRoom();
      manager.add(closed);
      manager.claimAccountOwnership(closed);
      chClosed.close().syncUninterruptibly();

      check(manager.get(closed.id()) == null, "get() filters closed-channel session");
      check(manager.size() == 0, "get() evicts closed-channel session");
      check(activeGameMap(manager).isEmpty(), "get() clears activeGameByAccount for dead session");
      check(closedRoom.waveSerials().isRetired(), "get() retires StageRoom of dead session");
      assertSceneSerialRejected(manager, closed, "closed-channel session");

      Session revoked = new Session("dead-revoked", chRevoked, Stage.GAME);
      revoked.account("Dave");
      manager.add(revoked);
      manager.claimAccountOwnership(revoked);
      revoked.revoke();

      check(manager.get(revoked.id()) == null, "get() filters revoked session");
      check(manager.size() == 0, "get() evicts revoked session");
      assertSceneSerialRejected(manager, revoked, "revoked session");
      assertSceneSerialRejected(manager, null, "null session");
    } finally {
      chClosed.finishAndReleaseAll();
      chRevoked.finishAndReleaseAll();
    }
  }

  private static void assertSceneSerialRejected(
      SessionManager manager, Session dead, String label) {
    boolean threw = false;
    try {
      manager.sceneSerial(dead);
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "sceneSerial() must reject " + label);
    if (dead != null) {
      check(dead.playerSerial() == 0, "rejected " + label + " must keep playerSerial == 0");
    }
  }
}
