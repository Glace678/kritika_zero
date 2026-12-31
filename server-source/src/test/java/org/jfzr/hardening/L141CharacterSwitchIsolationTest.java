// 【模块职责】无头验证角色切换全量复位闭环、连接级监听保留与装备视图并发可见性。
// 【上游入口与下游输出】依赖编译后的自有服务端与运行库，不依赖外部数据库或网络端口。
// 【线程模型与不变量】覆盖单线程切角与多线程并发读写，确保全部 11 项角色级状态归零且 equipmentWatchStarted 不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增角色级会话字段时同步补齐种子与复位断言。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L141CharacterSwitchIsolationTest {
  private static int checks;

  private L141CharacterSwitchIsolationTest() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static Session newSession() {
    Session session = new Session("l141-switch-test", null, Stage.GAME);
    session.account("l141-tester");
    session.accountId(9001L);
    return session;
  }

  private static CharacterDao.Character role(long id, int slot, String name) {
    return new CharacterDao.Character(
        id, 9001L, slot, name, 1, 60, 0L, 1000L, 50L, new int[7], new int[7]);
  }

  private static void seedAllCharacterState(Session session, long characterId) {
    session.equipmentWatchStarted(true);
    session.pendingInventoryRestore(3);
    session.playerSelected(true);
    session.equipmentSnapshot(new EquipmentSnapshot(characterId, List.of(), "equip-rev-" + characterId));
    session.equipmentPublishedRevision("equip-pub-" + characterId);
    session.actorStatusPublishedRevision("status-pub-" + characterId);
    session.actorStatusValues(Map.of("MaxHp", 12500.0, "TierAttackPower", 8800.0));
    session.equipmentListRevisions().put(characterId, "list-rev-" + characterId);
    session.playerSerial(4096);
    session.sceneIdentity(
        new RoleBusinessFrames.Scene(
            4096, 1, 2, "PLAYER", 10.5f, 20.5f, 30.5f, 0.0f, 1.0f, 0.0f, 1f, 1f, 1f, 7, false, true));
    session.scenePosition(new float[] {11.0f, 22.0f, 33.0f});
    session.sceneDirection(new float[] {0.0f, 0.0f, 1.0f});
    session.identityFrameSent(true);
    session.enter151Pending(true);
    session.villageEntry(true);
    session.villageASent(true);
    session.villageCSent(true);
    StageLicenseDao.ReturnPoint p1 =
        new StageLicenseDao.ReturnPoint(characterId, "Village01", "Sector00", 1f, 2f, 3f);
    StageLicenseDao.ReturnPoint p2 =
        new StageLicenseDao.ReturnPoint(characterId, "Village01", "Sector00", 4f, 5f, 6f);
    session.pendingVillageReturn(p1);
    session.recordVillagePosition(p1);
    session.recordVillagePosition(p2);
    session.captureVillageGateReturn();
    session.combatHits(27);
  }

  private static void assertAllCharacterStateCleared(Session session, String label) {
    check(session.equipmentSnapshot() == null, label + ": equipmentSnapshot 未清零");
    check(session.equipmentPublishedRevision() == null, label + ": equipmentPublishedRevision 未清零");
    check(session.actorStatusPublishedRevision() == null, label + ": actorStatusPublishedRevision 未清零");
    check(session.actorStatusValues().isEmpty(), label + ": actorStatusValues 未清零");
    check(session.equipmentListRevisions().isEmpty(), label + ": equipmentListRevisions 未清零");
    check(!session.playerSelected(), label + ": playerSelected 未清零");
    check(session.pendingInventoryRestore() == 0, label + ": pendingInventoryRestore 未清零");
    check(session.sceneIdentity() == null, label + ": sceneIdentity 未清零");
    check(session.scenePosition() == null, label + ": scenePosition 未清零");
    check(session.sceneDirection() == null, label + ": sceneDirection 未清零");
    check(session.playerSerial() == 0, label + ": playerSerial 未清零");
    check(!session.identityFrameSent(), label + ": identityFrameSent 未清零");
    check(!session.enter151Pending(), label + ": enter151Pending 未清零");
    check(!session.villageEntry(), label + ": villageEntry 未清零");
    check(!session.villageASent(), label + ": villageASent 未清零");
    check(!session.villageCSent(), label + ": villageCSent 未清零");
    check(session.pendingVillageReturn() == null, label + ": pendingVillageReturn 未清零");
    check(!session.villageGateEntered(), label + ": villageGateEntered 未清零");
    check(session.gateReturnPoint() == null, label + ": gateReturnPoint 未清零");
    check(session.combatHits() == 0, label + ": combatHits 未清零");
    check(session.equipmentWatchStarted(), label + ": 连接级 equipmentWatchStarted 被错误重置");
  }

  private static void verifyCharacterIdSwitchResetsAll11States() {
    Session session = newSession();
    session.characterId(101);
    seedAllCharacterState(session, 101L);

    session.characterId(202);

    check(session.characterId() == 202, "characterId 切换后未更新为 202");
    assertAllCharacterStateCleared(session, "characterId(101)->characterId(202)");
  }

  private static void verifySelectCharacterSwitchResetsAll11States() {
    Session session = newSession();
    CharacterDao.Character roleA = role(101L, 0, "RoleA");
    CharacterDao.Character roleB = role(202L, 1, "RoleB");
    session.selectCharacter(roleA);
    seedAllCharacterState(session, 101L);

    session.selectCharacter(roleB);

    check(session.characterId() == 202, "selectCharacter(roleB) 后 characterId 未更新为 202");
    assertAllCharacterStateCleared(session, "selectCharacter(roleA)->selectCharacter(roleB)");
  }

  private static void verifySameCharacterIdIsIdempotent() {
    Session session = newSession();
    session.characterId(101);
    seedAllCharacterState(session, 101L);

    session.characterId(101);

    check(session.equipmentSnapshot() != null, "同角色赋值不应清空 equipmentSnapshot");
    check("equip-pub-101".equals(session.equipmentPublishedRevision()), "同角色赋值不应清空 equipmentPublishedRevision");
    check("status-pub-101".equals(session.actorStatusPublishedRevision()), "同角色赋值不应清空 actorStatusPublishedRevision");
    check(session.actorStatusValues().get("MaxHp") == 12500.0, "同角色赋值不应清空 actorStatusValues");
    check("list-rev-101".equals(session.equipmentListRevisions().get(101L)), "同角色赋值不应清空 equipmentListRevisions");
    check(session.playerSelected(), "同角色赋值不应清空 playerSelected");
    check(session.playerSerial() == 4096, "同角色赋值不应清空 playerSerial");
    check(session.sceneIdentity() != null, "同角色赋值不应清空 sceneIdentity");
    check(session.scenePosition() != null, "同角色赋值不应清空 scenePosition");
    check(session.sceneDirection() != null, "同角色赋值不应清空 sceneDirection");
    check(session.identityFrameSent(), "同角色赋值不应清空 identityFrameSent");
    check(session.combatHits() == 27, "同角色赋值不应清空 combatHits");
    check(session.equipmentWatchStarted(), "同角色赋值不应清空 equipmentWatchStarted");
  }

  private static void verifyEquipmentViewVisibilityAndMapType() throws ReflectiveOperationException {
    Class<?> viewClass = Class.forName("org.jfzr.session.SessionEquipmentView");
    String[] volatileFields = {
      "pendingInventoryRestore",
      "playerSelected",
      "equipmentSnapshot",
      "equipmentPublishedRevision",
      "actorStatusPublishedRevision",
      "actorStatusValues",
      "equipmentWatchStarted"
    };
    for (String fieldName : volatileFields) {
      Field field = viewClass.getDeclaredField(fieldName);
      check(
          Modifier.isVolatile(field.getModifiers()),
          "SessionEquipmentView." + fieldName + " 必须声明为 volatile");
    }
    Session session = newSession();
    check(
        session.equipmentListRevisions() instanceof ConcurrentHashMap,
        "equipmentListRevisions 必须使用 ConcurrentHashMap");
  }

  private static void verifyConcurrentEquipmentViewAccess() throws Exception {
    Session session = newSession();
    session.characterId(101);
    session.equipmentWatchStarted(true);
    int threads = 4;
    int iterations = 1500;
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch doneGate = new CountDownLatch(threads);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      pool.submit(() -> runWriter(session, startGate, doneGate, failure, iterations));
      pool.submit(() -> runReader(session, startGate, doneGate, failure, iterations));
      pool.submit(() -> runReader(session, startGate, doneGate, failure, iterations));
      pool.submit(() -> runResetter(session, startGate, doneGate, failure, iterations));
      startGate.countDown();
      check(doneGate.await(15, TimeUnit.SECONDS), "并发读写验证超时");
      if (failure.get() != null) {
        throw new AssertionError("并发读写出现异常: " + failure.get(), failure.get());
      }
      check(session.equipmentWatchStarted(), "并发复位后 equipmentWatchStarted 不应被清空");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runWriter(
      Session session,
      CountDownLatch startGate,
      CountDownLatch doneGate,
      AtomicReference<Throwable> failure,
      int iterations) {
    try {
      startGate.await();
      for (int i = 0; i < iterations && failure.get() == null; i++) {
        session.actorStatusValues(Map.of("MaxHp", 1000.0 + i, "TierAttackPower", 500.0 + i));
        session.equipmentListRevisions().put((long) (i % 16), "rev-" + i);
      }
    } catch (Throwable error) {
      failure.compareAndSet(null, error);
    } finally {
      doneGate.countDown();
    }
  }

  private static void runReader(
      Session session,
      CountDownLatch startGate,
      CountDownLatch doneGate,
      AtomicReference<Throwable> failure,
      int iterations) {
    try {
      startGate.await();
      for (int i = 0; i < iterations && failure.get() == null; i++) {
        Map<String, Double> stats = session.actorStatusValues();
        stats.getOrDefault("MaxHp", 0.0);
        for (Map.Entry<Long, String> entry : session.equipmentListRevisions().entrySet()) {
          if (entry.getKey() == null || entry.getValue() == null) {
            throw new AssertionError("equipmentListRevisions 出现空键值");
          }
        }
      }
    } catch (Throwable error) {
      failure.compareAndSet(null, error);
    } finally {
      doneGate.countDown();
    }
  }

  private static void runResetter(
      Session session,
      CountDownLatch startGate,
      CountDownLatch doneGate,
      AtomicReference<Throwable> failure,
      int iterations) {
    try {
      startGate.await();
      for (int i = 0; i < iterations && failure.get() == null; i++) {
        session.resetCharacterRuntimeState();
      }
    } catch (Throwable error) {
      failure.compareAndSet(null, error);
    } finally {
      doneGate.countDown();
    }
  }

  public static void main(String[] args) throws Exception {
    verifyCharacterIdSwitchResetsAll11States();
    verifySelectCharacterSwitchResetsAll11States();
    verifySameCharacterIdIsIdempotent();
    verifyEquipmentViewVisibilityAndMapType();
    verifyConcurrentEquipmentViewAccess();
    System.out.println("L141CharacterSwitchIsolationTest PASS (" + checks + " checks)");
  }
}
