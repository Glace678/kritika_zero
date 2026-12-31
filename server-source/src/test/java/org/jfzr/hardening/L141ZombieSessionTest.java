// 【模块职责】无头验证会话单调活动时钟、活性过滤、惰性剔除与显式僵尸清扫契约。
// 【上游入口与下游输出】依赖编译后的服务端 JAR 与 Netty EmbeddedChannel，不依赖外部数据库。
// 【线程模型与不变量】通过虚拟单调时钟推进验证 1000 轮断连/半开回收后僵尸会话与孤儿 sceneSerial 占用归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 Session/SessionManager 活性与回收逻辑后须运行本测试回归。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L141ZombieSessionTest {
  private static int checks;

  private L141ZombieSessionTest() {}

  public static void main(String[] args) throws Exception {
    testMonotonicActivityClock();
    testWrapAroundMonotonicClock();
    testLivenessAndNullChannelCompatibility();
    testLazyEvictionOnRevoke();
    testLazyEvictionOnChannelClose();
    testReapInactiveHalfOpenAndGuardrails();
    testThousandRoundsZeroZombieAndZeroOrphanSerial();
    System.out.println("PASS: L141ZombieSessionTest (" + checks + " checks)");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static SessionManager newBoundedManager(int maxSceneSerial) throws Exception {
    Constructor<SessionManager> ctor =
        SessionManager.class.getDeclaredConstructor(int.class);
    ctor.setAccessible(true);
    return ctor.newInstance(maxSceneSerial);
  }

  private static void testMonotonicActivityClock() {
    AtomicLong clock = new AtomicLong(10_000L);
    Session session = new Session("clk-1", null, Stage.GAME, clock::get);
    check(session.createdNanos() == 10_000L, "createdNanos 应等于构造时刻");
    check(session.lastRxNanos() == 10_000L, "初始 lastRxNanos 应等于构造时刻");
    check(session.lastTxNanos() == 10_000L, "初始 lastTxNanos 应等于构造时刻");
    check(session.lastActivityNanos() == 10_000L, "初始 lastActivityNanos 应等于构造时刻");
    check(session.idleNanos() == 0L, "刚创建会话静默时长应为 0");

    clock.set(15_000L);
    check(session.idleNanos() == 5_000L, "推进时钟后 idleNanos 应精确增加");
    check(session.idleNanos(20_000L) == 10_000L, "显式 nowNanos 应返回准确静默差值");
    check(session.idleNanos(5_000L) == 0L, "nowNanos 早于最近活动时静默时长不应为负");

    session.countRx(64);
    check(session.lastRxNanos() == 15_000L, "countRx 应刷新 lastRxNanos");
    check(session.lastTxNanos() == 10_000L, "countRx 不应修改 lastTxNanos");
    check(session.lastActivityNanos() == 15_000L, "lastActivityNanos 应取较新的 rx 时间");
    check(session.idleNanos() == 0L, "countRx 后静默时长应归零");

    clock.set(22_000L);
    session.countTx(32);
    check(session.lastTxNanos() == 22_000L, "countTx 应刷新 lastTxNanos");
    check(session.lastActivityNanos() == 22_000L, "lastActivityNanos 应取较新的 tx 时间");

    clock.set(30_000L);
    session.countRxFrame();
    check(session.lastRxNanos() == 30_000L, "countRxFrame 应刷新 lastRxNanos");

    clock.set(35_000L);
    session.countTxFrame();
    check(session.lastTxNanos() == 35_000L, "countTxFrame 应刷新 lastTxNanos");

    clock.set(50_000L);
    session.markActivity();
    check(session.lastRxNanos() == 50_000L, "markActivity 应刷新 lastRxNanos");
    check(session.lastTxNanos() == 50_000L, "markActivity 应刷新 lastTxNanos");
    check(session.idleNanos() == 0L, "markActivity 后静默时长应归零");
  }

  private static void testWrapAroundMonotonicClock() {
    AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 100L);
    Session session = new Session("wrap-1", null, Stage.GAME, clock::get);
    clock.addAndGet(250L);
    check(session.idleNanos() == 250L, "nanoTime 跨 Long.MAX_VALUE 回绕后 idleNanos 仍应准确");

    session.countRx(1);
    check(
        session.lastActivityNanos() == session.lastRxNanos(),
        "回绕后 lastActivityNanos 应通过差值比较选出最新 rx 时间戳");
    check(session.idleNanos() == 0L, "回绕后刷新活动时间应将静默时长归零");
  }

  private static void testLivenessAndNullChannelCompatibility() {
    SessionManager manager = new SessionManager();
    Session offline = new Session("offline-1", null, Stage.GAME);
    offline.account("offline-acc");
    manager.add(offline);
    manager.claimAccountOwnership(offline);

    check(offline.isLive(), "channel == null 的离线测试会话在未 revoke 前应保持存活");
    check("?".equals(offline.remote()), "channel == null 时 remote() 应安全返回占位符");
    check(manager.byStage(Stage.GAME).contains(offline), "byStage 不应误杀 channel == null 的存活会话");
    check(manager.activeAccountOwner("offline-acc") == offline, "activeAccountOwner 应保留离线存活会话");
    check(manager.isActiveAccountOwner(offline), "isActiveAccountOwner 应对离线存活会话返回 true");

    offline.revoke();
    check(!offline.isLive(), "离线会话 revoke 后应判定为失活");
    check(manager.activeAccountOwner("offline-acc") == null, "离线会话 revoke 后应被原子清理");
    check(manager.byStage(Stage.GAME).isEmpty(), "离线会话 revoke 后不应出现在 byStage 中");
    check(manager.size() == 0, "离线僵尸会话清理后 size 应归零");
  }

  private static void testLazyEvictionOnRevoke() throws Exception {
    SessionManager manager = newBoundedManager(1);
    EmbeddedChannel ch1 = new EmbeddedChannel();
    Session s1 = new Session("rev-1", ch1, Stage.GAME);
    s1.account("acc-rev");
    manager.add(s1);
    manager.claimAccountOwnership(s1);
    int serial1 = manager.sceneSerial(s1);
    check(serial1 == 1, "首个会话应分配到 serial 1");

    s1.revoke();
    check(!s1.isLive(), "已 revoke 会话 isLive 必须为 false");
    check(manager.byStage(Stage.GAME).isEmpty(), "已 revoke 会话不应出现在 byStage()");
    check(manager.all().isEmpty(), "已 revoke 会话不应出现在 all()");
    check(manager.activeAccountOwner("acc-rev") == null, "已 revoke 会话 activeAccountOwner 应返回 null");
    check(!manager.isActiveAccountOwner(s1), "已 revoke 会话 isActiveAccountOwner 应返回 false");

    EmbeddedChannel ch2 = new EmbeddedChannel();
    Session s2 = new Session("rev-2", ch2, Stage.GAME);
    s2.account("acc-rev");
    manager.add(s2);
    manager.claimAccountOwnership(s2);
    int serial2 = manager.sceneSerial(s2);
    check(serial2 == 1, "已 revoke 僵尸的 sceneSerial 应立即被新会话复用");
    check(manager.size() == 1, "清理僵尸后仅应保留新会话");
    ch1.close().syncUninterruptibly();
    ch2.close().syncUninterruptibly();
  }

  private static void testLazyEvictionOnChannelClose() throws Exception {
    SessionManager manager = newBoundedManager(1);
    EmbeddedChannel ch1 = new EmbeddedChannel();
    Session s1 = new Session("cls-1", ch1, Stage.GAME);
    s1.account("acc-cls");
    manager.add(s1);
    manager.claimAccountOwnership(s1);
    int serial1 = manager.sceneSerial(s1);
    check(serial1 == 1, "首个会话应分配到 serial 1");

    ch1.close().syncUninterruptibly();
    check(!s1.isLive(), "channel.close() 后 isLive 必须为 false");
    check(!manager.isActiveAccountOwner(s1), "断连会话 isActiveAccountOwner 应原子清理并返回 false");
    check(manager.activeAccountOwner("acc-cls") == null, "断连会话 activeAccountOwner 应返回 null");
    check(manager.byStage(Stage.GAME).isEmpty(), "断连会话不应出现在 byStage()");

    EmbeddedChannel ch2 = new EmbeddedChannel();
    Session s2 = new Session("cls-2", ch2, Stage.GAME);
    s2.account("acc-cls");
    manager.add(s2);
    manager.claimAccountOwnership(s2);
    int serial2 = manager.sceneSerial(s2);
    check(serial2 == 1, "断连僵尸的 sceneSerial 应立即被新会话复用");
    ch2.close().syncUninterruptibly();
  }

  private static void testReapInactiveHalfOpenAndGuardrails() {
    SessionManager manager = new SessionManager();
    verifyInvalidDurationRejected(manager, null);
    verifyInvalidDurationRejected(manager, Duration.ofSeconds(-1));

    AtomicLong clock = new AtomicLong(1_000_000_000L);
    EmbeddedChannel ch = new EmbeddedChannel();
    Session halfOpen = new Session("half-1", ch, Stage.GAME, clock::get);
    halfOpen.account("acc-half");
    StageRoom beforeRoom = halfOpen.stageRoom();
    manager.add(halfOpen);
    manager.claimAccountOwnership(halfOpen);

    Duration threshold = Duration.ofSeconds(30);
    clock.addAndGet(Duration.ofSeconds(29).toNanos());
    check(manager.reapInactive(threshold).isEmpty(), "未超过阈值不应回收存活半开会话");
    check(manager.size() == 1 && ch.isOpen(), "未超时会话应保持在 SessionManager 且通道打开");

    halfOpen.countRx(12);
    clock.addAndGet(Duration.ofSeconds(20).toNanos());
    check(manager.reapInactive(threshold).isEmpty(), "入站活动刷新时钟后 20 秒不应被回收");

    clock.addAndGet(Duration.ofSeconds(11).toNanos());
    List<Session> reaped = manager.reapInactive(threshold);
    check(reaped.size() == 1 && reaped.get(0) == halfOpen, "超过阈值后 reapInactive 应返回被回收会话");
    check(halfOpen.isRevoked(), "被回收会话必须已执行 revoke()");
    check(!halfOpen.isLive(), "被回收会话 isLive 应为 false");
    check(!ch.isOpen(), "被回收半开会话的通道应被关闭");
    check(halfOpen.stageRoom() != beforeRoom, "被回收会话必须执行 leaveStageRoom() 替换旧房间");
    check(manager.activeAccountOwner("acc-half") == null, "被回收会话应释放账号所有权");
    check(manager.size() == 0, "回收后 SessionManager.size() 应归零");
    check(manager.reapInactive(threshold).isEmpty(), "重复调用 reapInactive 应幂等返回空列表");
  }

  private static void verifyInvalidDurationRejected(SessionManager manager, Duration bad) {
    boolean threw = false;
    try {
      manager.reapInactive(bad);
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, "非法 maxIdle 应抛出 IllegalArgumentException: " + bad);
  }

  private static void testThousandRoundsZeroZombieAndZeroOrphanSerial() throws Exception {
    SessionManager manager = newBoundedManager(2);
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    Duration threshold = Duration.ofSeconds(60);

    for (int round = 0; round < 1000; round++) {
      EmbeddedChannel ch = new EmbeddedChannel();
      String account = "stress-acc-" + (round % 17);
      Session session = new Session("r-" + round, ch, Stage.GAME, clock::get);
      session.account(account);
      StageRoom initialRoom = session.stageRoom();
      manager.add(session);
      manager.claimAccountOwnership(session);
      int serial = manager.sceneSerial(session);
      check(serial == 1 || serial == 2, "第 " + round + " 轮应复用受限场景序号槽位");

      int mode = round % 3;
      if (mode == 0) {
        session.revoke();
        check(manager.byStage(Stage.GAME).isEmpty(), "revoke 后 byStage 应立即清零僵尸");
        check(manager.activeAccountOwner(account) == null, "revoke 后账号槽位应立即释放");
        ch.close().syncUninterruptibly();
      } else if (mode == 1) {
        ch.close().syncUninterruptibly();
        check(manager.activeAccountOwner(account) == null, "断连后账号槽位应立即释放");
        check(manager.byStage(Stage.GAME).isEmpty(), "断连后 byStage 应立即清零僵尸");
      } else {
        clock.addAndGet(threshold.plusSeconds(1).toNanos());
        List<Session> reaped = manager.reapInactive(threshold);
        check(reaped.size() == 1 && reaped.get(0) == session, "半开静默超时应被精确回收");
        check(session.isRevoked() && !ch.isOpen(), "半开回收后应撤销并关闭通道");
        check(session.stageRoom() != initialRoom, "半开回收后应完成离房清理");
      }
      check(manager.size() == 0, "第 " + round + " 轮结束后僵尸会话数必须为 0");
    }

    verifyNoOrphanSerialOccupancy(manager);
  }

  private static void verifyNoOrphanSerialOccupancy(SessionManager manager) {
    check(manager.size() == 0, "1000 轮后 SessionManager.size() 必须为 0");
    check(manager.all().isEmpty(), "1000 轮后 all() 必须为空");
    check(manager.byStage(Stage.GAME).isEmpty(), "1000 轮后 byStage(GAME) 必须为空");

    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    Session liveA = new Session("final-a", chA, Stage.GAME);
    Session liveB = new Session("final-b", chB, Stage.GAME);
    manager.add(liveA);
    manager.add(liveB);
    Set<Integer> allocated = new HashSet<>();
    allocated.add(manager.sceneSerial(liveA));
    allocated.add(manager.sceneSerial(liveB));
    check(allocated.equals(Set.of(1, 2)), "1000 轮后孤儿 sceneSerial 占用必须为 0，双槽位应完全可复用");
    chA.close().syncUninterruptibly();
    chB.close().syncUninterruptibly();
    check(manager.reapInactive(Duration.ofHours(1)).size() == 2, "收尾断连会话应全部回收");
    check(manager.size() == 0, "收尾后 SessionManager 应为空");
  }
}
