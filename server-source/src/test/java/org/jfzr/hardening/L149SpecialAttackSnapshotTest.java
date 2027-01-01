/* 【模块职责】验证双参数 SpecialAttackStateService.loadSnapshot 为纯只读快照查询，不因墙钟覆写历史时钟激活会话。
 * 【上游入口与下游输出】独立命令行回归入口，基于临时 SQLite 库与 P12WaveStateDao 校验 2 参只读与 3 参显式时钟过期收敛。
 * 【线程模型与不变量】单线程临时库隔离执行；2 参 loadSnapshot 禁止产生写副作用，3 参 loadSnapshot 按传入 nowMs 持久化收敛 IDLE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SpecialAttackStateService.loadSnapshot 或过期收敛逻辑后重新运行本测试。
 */

package org.jfzr.hardening;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.SpecialAttackStateService.SessionSnapshot;
import org.jfzr.feature.SpecialAttackStateService.State;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;

public final class L149SpecialAttackSnapshotTest {
  private static final int CHAR_ID = 7149;
  private static final int MISSING_CHAR_ID = 7150;
  private static final int PLAYER_SERIAL = 7001;
  private static final int MONSTER_SERIAL = 41001;
  private static final long HISTORICAL_T0 = 1_700_005_000_000L;
  private static final String RUN_ID = "run-l149-snap-1";
  private static int assertions;

  private L149SpecialAttackSnapshotTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l149-special-attack-snapshot-");
    Path dbPath = tempDir.resolve("l149_snapshot.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      try {
        verifyArgumentValidation(stateDao);
        verifyMissingCharacterReadHasNoWriteSideEffect(db, stateDao);
        verifyTwoArgReadOnlyAndThreeArgExpiry(db, stateDao);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("PASS L149SpecialAttackSnapshotTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void verifyArgumentValidation(P12WaveStateDao stateDao) {
    expectIllegalArg(() -> SpecialAttackStateService.loadSnapshot(null, CHAR_ID), "null stateDao");
    expectIllegalArg(() -> SpecialAttackStateService.loadSnapshot(stateDao, 0), "characterId == 0");
    expectIllegalArg(() -> SpecialAttackStateService.loadSnapshot(stateDao, -5), "characterId < 0");
  }

  private static void verifyMissingCharacterReadHasNoWriteSideEffect(
      Database db, P12WaveStateDao stateDao) throws Exception {
    SessionSnapshot missing = SpecialAttackStateService.loadSnapshot(stateDao, MISSING_CHAR_ID);
    check(missing.state() == State.IDLE, "未建档角色 2 参快照应返回 IDLE");
    check(missing.targetSerial() == 0, "未建档角色 targetSerial 应为 0");
    check(missing.boundRunId().isEmpty(), "未建档角色 boundRunId 应为空");
    check(countSessionRows(db, MISSING_CHAR_ID) == 0, "2 参只读查询不得为不存在角色写入数据库行");
  }

  private static void verifyTwoArgReadOnlyAndThreeArgExpiry(
      Database db, P12WaveStateDao stateDao) throws Exception {
    Session session = boundSession(CHAR_ID, PLAYER_SERIAL, MONSTER_SERIAL);
    session.dungeonRunId(RUN_ID);
    session.combatPlayerHp(1000.0);

    SpecialAttackStateService.setAwakened(stateDao, CHAR_ID, true);
    SpecialAttackStateService.chargeGauge(stateDao, CHAR_ID, 400, HISTORICAL_T0);
    SpecialAttackStateService.handle(
        stateDao,
        CHAR_ID,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        HISTORICAL_T0);

    long expectedExpiresAt = HISTORICAL_T0 + SpecialAttackStateService.ACTIVE_DURATION_MS;

    // 1) 历史时钟激活后调用 2 参 loadSnapshot：必须纯只读，不被当前墙钟清空
    SessionSnapshot snap1 = SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID);
    check(snap1.state() == State.ACTIVATED, "历史时钟激活后 2 参 loadSnapshot 应保持 ACTIVATED");
    check(RUN_ID.equals(snap1.boundRunId()), "2 参 loadSnapshot 应保持 bound_run_id 不被清空");
    check(snap1.targetSerial() == MONSTER_SERIAL, "2 参 loadSnapshot 应保持 targetSerial");
    check(snap1.expiresAtMs() == expectedExpiresAt, "2 参 loadSnapshot 应保持 expiresAtMs");

    // 重复调用 2 参 loadSnapshot 与直查数据库确认无隐式写回
    SessionSnapshot snap2 = SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID);
    check(snap2.state() == State.ACTIVATED && RUN_ID.equals(snap2.boundRunId()),
        "连续调用 2 参 loadSnapshot 仍保持 ACTIVATED 与 bound_run_id");
    check("ACTIVATED".equals(queryStateColumn(db, CHAR_ID)), "数据库状态行未被 2 参只读查询篡改");

    // 2) 未过期时间点调用 3 参 loadSnapshot 仍保持 ACTIVATED
    SessionSnapshot beforeExpiry =
        SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, expectedExpiresAt - 1L);
    check(beforeExpiry.state() == State.ACTIVATED && RUN_ID.equals(beforeExpiry.boundRunId()),
        "过期前 1ms 的 3 参 loadSnapshot 应保持 ACTIVATED");

    // 3) 过期后调用 3 参 loadSnapshot 正确收敛并持久化为 IDLE
    SessionSnapshot expired =
        SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, expectedExpiresAt + 1L);
    check(expired.state() == State.IDLE, "过期后 3 参 loadSnapshot 应收敛为 IDLE");
    check(expired.targetSerial() == 0, "过期后 3 参 loadSnapshot 应清空 targetSerial");
    check(expired.boundRunId().isEmpty(), "过期后 3 参 loadSnapshot 应清空 bound_run_id");
    check(expired.expiresAtMs() == 0L, "过期后 3 参 loadSnapshot 应清零 expiresAtMs");

    // 4) 验证持久化结果：后续 2 参及早于过期点的 3 参查询均读到 IDLE
    SessionSnapshot afterPersistTwoArg = SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID);
    check(afterPersistTwoArg.state() == State.IDLE && afterPersistTwoArg.boundRunId().isEmpty(),
        "3 参过期收敛后 2 参 loadSnapshot 读到持久化 IDLE");
    SessionSnapshot afterPersistThreeArg =
        SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, HISTORICAL_T0 + 1_000L);
    check(afterPersistThreeArg.state() == State.IDLE,
        "3 参过期收敛已持久化写回数据库");
    check("IDLE".equals(queryStateColumn(db, CHAR_ID)), "数据库行已持久化更新为 IDLE");
  }

  private static Session boundSession(int characterId, int playerSerial, int monsterSerial) {
    Session session = new Session("l149-snapshot-" + characterId, null, null);
    session.characterId(characterId);
    session.account("L149Tester" + characterId);
    session.playerSerial(playerSerial);
    byte[] identityFrame =
        ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(playerSerial)
            .array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, identityFrame);

    WaveSpawner.WaveNpc npc =
        new WaveSpawner.WaveNpc(
            "GoblinFrontier_Soldier", 1, 0, 0, 0, 1, 1, "", 1, 1, 1, 10_000L);
    byte[] spawnFrame = WaveSpawner.buildCreateNpc(npc, monsterSerial, playerSerial);
    session.stageRoom().combat().noteFrame(session, 1, 0x6D54, spawnFrame);
    check(
        session.stageRoom().combat().playerSerial() == playerSerial
            && session.stageRoom().combat().monsterSerials().containsKey(monsterSerial),
        "测试战斗房间应成功绑定玩家与目标怪物");
    return session;
  }

  private static int countSessionRows(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p12_special_attack_session WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryStateColumn(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT state FROM p12_special_attack_session WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void expectIllegalArg(Runnable action, String context) {
    try {
      action.run();
      throw new AssertionError("FAIL: expected BusinessRejectionException for " + context);
    } catch (BusinessRejectionException expected) {
      check("invalid snapshot target".equals(expected.getMessage()), "异常消息匹配: " + context);
    }
  }

  private static byte[] u32(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
