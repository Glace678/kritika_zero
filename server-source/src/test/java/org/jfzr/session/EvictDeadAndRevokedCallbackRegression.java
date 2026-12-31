// 【模块职责】验证死会话归一化账号驱逐与已吊销会话在通道关闭前阻断房间及练习场景延迟回调。
// 【上游入口与下游输出】驱动真实 SessionManager、StageRoom 与 AuthoredPracticeScene，使用 EmbeddedChannel 与双 LocalChannel EventLoop。
// 【线程模型与不变量】死会话驱逐复用 releaseAccountOwnership 且不误删新顶替会话；会话吊销后在通道关闭前即阻断可用性与回调执行。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在内存运行，结束后关闭 EventLoop；修改 SessionManager、StageRoom 或 AuthoredPracticeScene 后须复跑。
package org.jfzr.session;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.SkillCast.PaidPractice;
import org.jfzr.game.VerifiedPracticeEntry;
import org.jfzr.game.VerifiedPracticeEntry.Pose;
import org.jfzr.physics.authored.PracticeSceneBackend;
import org.jfzr.physics.authored.ScenePhysics.Outcome;

public final class EvictDeadAndRevokedCallbackRegression {
  private static int checks;

  private EvictDeadAndRevokedCallbackRegression() {}

  public static void main(String[] args) throws Exception {
    testMixedCaseEvictViaAll();
    testMixedCaseEvictViaByStage();
    testMixedCaseEvictViaSceneSerial();
    testEvictDeadPreservesReplacementOwner();
    testEvictDeadAfterAccountClearedReleasesBoundKey();
    testRevokedStageRoomAvailableAndCallbacksBlocked();
    testRevokedAuthoredPracticeSceneExpiresWithoutBackend();
    System.out.println("PASS EvictDeadAndRevokedCallbackRegression checks=" + checks);
  }

  private static void testMixedCaseEvictViaAll() throws Exception {
    var sm = new SessionManager();
    var ch = new EmbeddedChannel();
    try {
      Session dead = registerOwnedGameSession(sm, "dead-all", ch, "AliceMixed");
      ch.close().syncUninterruptibly();
      check(sm.all().isEmpty(), "all() evicts inactive mixed-case session");
      assertEvictedCleanly(sm, dead, "all()");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testMixedCaseEvictViaByStage() throws Exception {
    var sm = new SessionManager();
    var ch = new EmbeddedChannel();
    try {
      Session dead = registerOwnedGameSession(sm, "dead-stage", ch, "AliceMixed");
      ch.close().syncUninterruptibly();
      check(sm.byStage(Stage.GAME).isEmpty(), "byStage() evicts inactive mixed-case session");
      assertEvictedCleanly(sm, dead, "byStage()");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testMixedCaseEvictViaSceneSerial() throws Exception {
    var sm = new SessionManager();
    var deadCh = new EmbeddedChannel();
    var liveCh = new EmbeddedChannel();
    try {
      Session dead = registerOwnedGameSession(sm, "dead-serial", deadCh, "AliceMixed");
      Session live = new Session("live-serial", liveCh, Stage.GAME);
      sm.add(live);
      deadCh.close().syncUninterruptibly();
      check(sm.sceneSerial(live) > 0, "sceneSerial allocates serial while evicting dead session");
      assertEvictedCleanly(sm, dead, "sceneSerial()");
    } finally {
      deadCh.finishAndReleaseAll();
      liveCh.finishAndReleaseAll();
    }
  }

  private static void testEvictDeadPreservesReplacementOwner() throws Exception {
    var sm = new SessionManager();
    var oldCh = new EmbeddedChannel();
    var newCh = new EmbeddedChannel();
    try {
      Session oldSession = registerOwnedGameSession(sm, "old-owner", oldCh, "AliceMixed");
      Session newSession = registerOwnedGameSession(sm, "new-owner", newCh, "alicemixed");
      oldCh.close().syncUninterruptibly();
      check(sm.all().size() == 1, "all() keeps replacement session and evicts old dead session");
      check(sm.isActiveAccountOwner(newSession), "replacement session remains active owner");
      check(!sm.isActiveAccountOwner(oldSession), "old dead session is not active owner");
      check(activeGameMap(sm).get("alicemixed") == newSession, "map still points to replacement");
    } finally {
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static void testEvictDeadAfterAccountClearedReleasesBoundKey() throws Exception {
    var sm = new SessionManager();
    var ch = new EmbeddedChannel();
    try {
      Session dead = registerOwnedGameSession(sm, "dead-cleared", ch, "AliceMixed");
      dead.account("");
      ch.close().syncUninterruptibly();
      check(sm.all().isEmpty(), "all() evicts dead session whose account was cleared");
      assertEvictedCleanly(sm, dead, "cleared-account");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testRevokedStageRoomAvailableAndCallbacksBlocked() throws Exception {
    var serverGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ownerGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var callerGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("evict-revoked-room-" + System.nanoTime());
    Channel listener = null;
    Channel ownerCh = null;
    Channel callerCh = null;
    try {
      listener = bindLocalServer(serverGroup, address);
      ownerCh = connectLocal(ownerGroup, address);
      callerCh = connectLocal(callerGroup, address);
      var owner = new Session("revoked-room-owner", ownerCh, Stage.GAME);
      owner.dungeonRunId("run-revoked-1");
      owner.combatSector("Sector01");
      owner.villageEntry(false);
      StageRoom room = owner.stageRoom();
      check(invokeAvailable(room), "available() is true before revoke with active channel");

      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var queuedRuns = new AtomicInteger();
      var blocker = ownerCh.eventLoop().submit(() -> {
        entered.countDown();
        await(release);
      });
      await(entered);
      callerCh.eventLoop().submit(() -> room.runOnOwner(queuedRuns::incrementAndGet))
          .syncUninterruptibly();
      owner.revoke();
      check(ownerCh.isActive(), "channel remains active immediately after cross-thread revoke()");
      check(!invokeAvailable(room), "available() returns false immediately after revoke()");
      release.countDown();
      blocker.syncUninterruptibly();

      ownerCh.eventLoop().submit(() -> {
        room.runOnOwner(queuedRuns::incrementAndGet);
        check(queuedRuns.get() == 0, "pre-queued and post-revoke runOnOwner callbacks skipped");
      }).syncUninterruptibly();

      room.retireDeparting();
      check(isRetired(room), "retireDeparting still retires room when owner is revoked");
    } finally {
      closeQuietly(ownerCh);
      closeQuietly(callerCh);
      closeQuietly(listener);
      ownerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      callerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      serverGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testRevokedAuthoredPracticeSceneExpiresWithoutBackend() throws Exception {
    var serverGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ownerGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("evict-revoked-practice-" + System.nanoTime());
    Channel listener = null;
    Channel ownerCh = null;
    try {
      listener = bindLocalServer(serverGroup, address);
      ownerCh = connectLocal(ownerGroup, address);
      Session owner = preparePracticeSession(ownerCh);
      StageRoom room = owner.stageRoom();
      var scene = new AuthoredPracticeScene(room, owner);
      var pose = new Pose(1.0f, 2.0f, 3.0f, 0.0f, 0.0f, 1.0f);
      ownerCh.eventLoop().submit(() -> bindPracticeProof(owner, pose)).syncUninterruptibly();

      long now = System.nanoTime();
      var cast = new PaidPractice(42L, now - 1_000_000L, now + TimeUnit.SECONDS.toNanos(5));
      Object ticket = newTicket(room.combat().settlementEpoch(), owner.dungeonRunId(), pose, cast);
      setField(scene, "pending", ticket);
      setField(scene, "observed", ticket);
      setField(scene, "view", new AuthoredPracticeScene.View(42L, pose, null));
      ownerCh.eventLoop().submit(() -> {
        check(invokeSameRoom(scene, ticket), "sameRoom is true before revoke");
      }).syncUninterruptibly();

      owner.revoke();
      check(ownerCh.isActive(), "practice channel remains active immediately after revoke()");
      ownerCh.eventLoop().submit(() -> {
        check(!invokeSameRoom(scene, ticket), "sameRoom returns false after revoke");
        invokeActivated(scene, null, ticket, 0);
        check(getField(scene, "pending") == null, "activated expires pending without backend.queue");
        setField(scene, "pending", ticket);
        invokePublish(scene, null, ticket, new Outcome(java.util.List.of(), java.util.List.of()));
        check(getField(scene, "pending") == null, "publish expires pending without backend.observe");
        check(scene.view() == null, "view returns null and clears observed after revoke");
        check(getField(scene, "observed") == null, "observed cleared after revoke");
      }).syncUninterruptibly();
    } finally {
      closeQuietly(ownerCh);
      closeQuietly(listener);
      ownerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      serverGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static Session registerOwnedGameSession(
      SessionManager sm, String id, EmbeddedChannel ch, String account) {
    var session = new Session(id, ch, Stage.GAME);
    session.account(account);
    sm.add(session);
    sm.claimAccountOwnership(session);
    check(sm.isActiveAccountOwner(session), id + " claimed ownership");
    return session;
  }

  private static void assertEvictedCleanly(SessionManager sm, Session dead, String source)
      throws Exception {
    Map<String, Session> map = activeGameMap(sm);
    check(map.isEmpty(), source + " leaves activeGameByAccount empty, keys=" + map.keySet());
    check(!sm.isActiveAccountOwner(dead), source + " clears isActiveAccountOwner");
    check(sm.get(dead.id()) == null, source + " removes session from sessions map");
    check(dead.detachOwnedKey(sm) == null, source + " detached owned key on dead session");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Session> activeGameMap(SessionManager sm) throws Exception {
    Field field = SessionManager.class.getDeclaredField("activeGameByAccount");
    field.setAccessible(true);
    return (Map<String, Session>) field.get(sm);
  }

  private static Session preparePracticeSession(Channel ownerCh) {
    var owner = new Session("revoked-practice-owner", ownerCh, Stage.GAME);
    owner.accountId(101L);
    owner.characterId(7);
    owner.dungeonRunId("practice-run-1");
    owner.dungeonDifficulty(1);
    owner.villageEntry(false);
    owner.currentStage("RgEvent_Training02");
    owner.combatSector("Sector01");
    return owner;
  }

  private static void bindPracticeProof(Session owner, Pose pose) {
    try {
      Constructor<VerifiedPracticeEntry.RoomProof> ctor =
          VerifiedPracticeEntry.RoomProof.class.getDeclaredConstructor(Session.class, Pose.class);
      ctor.setAccessible(true);
      owner.stageRoom().bindPractice(ctor.newInstance(owner, pose));
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Failed to bind practice proof", failure);
    }
  }

  private static Object newTicket(long epoch, String run, Pose pose, PaidPractice cast)
      throws Exception {
    Class<?> ticketClass = Class.forName("org.jfzr.session.AuthoredPracticeScene$Ticket");
    Constructor<?> ctor =
        ticketClass.getDeclaredConstructor(long.class, String.class, Pose.class, PaidPractice.class);
    ctor.setAccessible(true);
    return ctor.newInstance(epoch, run, pose, cast);
  }

  private static boolean invokeAvailable(StageRoom room) throws Exception {
    Method method = StageRoom.class.getDeclaredMethod("available");
    method.setAccessible(true);
    return (boolean) method.invoke(room);
  }

  private static boolean isRetired(StageRoom room) throws Exception {
    Field field = StageRoom.class.getDeclaredField("retired");
    field.setAccessible(true);
    return ((java.util.concurrent.atomic.AtomicBoolean) field.get(room)).get();
  }

  private static boolean invokeSameRoom(AuthoredPracticeScene scene, Object ticket) {
    try {
      Method method = AuthoredPracticeScene.class.getDeclaredMethod("sameRoom", ticket.getClass());
      method.setAccessible(true);
      return (boolean) method.invoke(scene, ticket);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static void invokeActivated(
      AuthoredPracticeScene scene, PracticeSceneBackend backend, Object ticket, int reschedules) {
    try {
      Method method = AuthoredPracticeScene.class.getDeclaredMethod(
          "activated", PracticeSceneBackend.class, ticket.getClass(), int.class);
      method.setAccessible(true);
      method.invoke(scene, backend, ticket, reschedules);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static void invokePublish(
      AuthoredPracticeScene scene, PracticeSceneBackend backend, Object ticket, Outcome result) {
    try {
      Method method = AuthoredPracticeScene.class.getDeclaredMethod(
          "publish", PracticeSceneBackend.class, ticket.getClass(), Outcome.class);
      method.setAccessible(true);
      method.invoke(scene, backend, ticket, result);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static void setField(Object target, String name, Object value) {
    try {
      Field field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      field.set(target, value);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static Object getField(Object target, String name) {
    try {
      Field field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(target);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static Channel bindLocalServer(
      MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new ServerBootstrap()
        .group(group)
        .channel(LocalServerChannel.class)
        .childHandler(
            new ChannelInitializer<LocalChannel>() {
              @Override
              protected void initChannel(LocalChannel child) {
                child.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
            })
        .bind(address)
        .syncUninterruptibly()
        .channel();
  }

  private static Channel connectLocal(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap()
        .group(group)
        .channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(address)
        .syncUninterruptibly()
        .channel();
  }

  private static void closeQuietly(Channel channel) {
    if (channel != null && channel.isOpen()) {
      channel.close().syncUninterruptibly();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      check(latch.await(10, TimeUnit.SECONDS), "latch timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAIL: " + detail);
    }
    checks++;
  }
}
