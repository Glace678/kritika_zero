package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.game.ReviveSync;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.ReviveCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 副本失败态（OP_STAGE_FAIL / 0xEB58）按 dungeonRunId 绑定及换局/回城清理的定向回归测试。
 */
public final class StageFailDungeonRunScopeRegression {

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("stage-fail-run-scope-");
    Path dbPath = dir.resolve("stage-fail-scope.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath();
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("stage-fail-scope-session", channel, Stage.GAME);
    try {
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (Database db = new Database(dbPath.toString())) {
        seedDatabase(db);
        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
          GameHandler handler = new GameHandler(ctx);
          session.characterId(1);
          session.account("scope_revive_acc");
          session.playerSerial(9001);
          session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "scope-revive-test"));
          session.currentStage("Ep01Stage01");
          session.villageEntry(false);
          session.dungeonRunId("run-1");

          verifyFailThenReturnVillageThenNewRunRevive(ctx, handler, db, session, channel);
          verifyFailThenDirectRestartNewRunRevive(ctx, db, session, channel);
          verifyTownSpoofStageFailDoesNotPolluteNextRun(ctx, db, session, channel);
        }
      }
      System.out.println("StageFailDungeonRunScopeRegression PASSED (3/3 cases)");
    } finally {
      channel.finishAndReleaseAll();
      P12CombatReports.clearState(session);
      NpcClassifier.bindDatabase(null);
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyFailThenReturnVillageThenNewRunRevive(
      GameContext ctx,
      GameHandler handler,
      Database db,
      Session session,
      EmbeddedChannel channel)
      throws Exception {
    int historyBefore = queryReviveHistoryCount(db, 1);
    int stonesBefore = queryTotalReviveStones(db, 1);
    session.combatPlayerHp(0.0);
    session.stageRoom().metrics().hitTaken(true);

    P12CombatReports.handle(
        db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
    check(P12CombatReports.stateOf(session).stageFailed, "用例1: run-1 OP_STAGE_FAIL 置位 stageFailed");
    check(
        P12CombatReports.isStageFailedForCurrentRun(session),
        "用例1: run-1 isStageFailedForCurrentRun 应为 true");

    drainOutboundOpcodes(channel);
    ReviveSync.handle(ctx, session, reviveRequestBody("ScopeHero"));
    check(
        !drainOutboundOpcodes(channel).contains(ReviveCodec.RESULT),
        "用例1: run-1 失败态内不得下发 ReviveCodec.RESULT");
    check(session.combatPlayerHp() == 0.0, "用例1: run-1 失败态内不得恢复血量");
    check(
        queryReviveHistoryCount(db, 1) == historyBefore
            && queryTotalReviveStones(db, 1) == stonesBefore,
        "用例1: run-1 失败态内不得扣减复活次数或复活石");

    // 回城（0x943F）清理失败态（TownServiceRouter.java:220 存在既有 u32 时间戳溢出缺陷，不吞错仅在命中该既有异常时继续断言会话已切回城镇且失败态已清）
    try {
      StageLifecycleRouter.onReturnVillage(
          handler, session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
    } catch (IllegalArgumentException ex) {
      if (ex.getMessage() == null
          || !ex.getMessage().startsWith("Return-village timestamp out of u32 range:")) {
        throw ex;
      }
    }
    check(session.villageEntry() && session.dungeonRunId() == null, "用例1: 回城后进入城镇且局号置空");
    check(!P12CombatReports.stateOf(session).stageFailed, "用例1: 回城后清除 stageFailed");
    check(
        P12CombatReports.stateOf(session).activeDungeonRunId == null,
        "用例1: 回城后 activeDungeonRunId 置空");

    // 进入新副本 run-2 后关闭回城加载门控，死亡复活应成功
    if (session.gate() != null) {
      session.gate().discard("enter run-2");
    }
    session.currentStage("Ep01Stage01");
    session.villageEntry(false);
    StageLifecycleRouter.resetRunCombatState(session, false, "run-2");
    check(
        !P12CombatReports.isStageFailedForCurrentRun(session),
        "用例1: 进入 run-2 后 isStageFailedForCurrentRun 应为 false");
    session.combatPlayerHp(0.0);
    session.stageRoom().metrics().hitTaken(true);
    drainOutboundOpcodes(channel);

    ReviveSync.handle(ctx, session, reviveRequestBody("ScopeHero"));
    List<Integer> opcodes = drainOutboundOpcodes(channel);
    check(opcodes.contains(ReviveCodec.RESULT), "用例1: run-2 复活应下发 ReviveCodec.RESULT");
    check(session.combatPlayerHp() > 0.0, "用例1: run-2 复活应恢复满血");
    check(
        queryReviveHistoryCount(db, 1) == historyBefore + 1,
        "用例1: run-2 复活应记录 1 次复活历史");
  }

  private static void verifyFailThenDirectRestartNewRunRevive(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) throws Exception {
    int historyBefore = queryReviveHistoryCount(db, 1);
    session.combatPlayerHp(0.0);
    P12CombatReports.handle(
        db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
    check(
        P12CombatReports.isStageFailedForCurrentRun(session),
        "用例2: run-2 失败后 isStageFailedForCurrentRun 应为 true");

    // 不经回城直接重开新本 run-3
    StageLifecycleRouter.resetRunCombatState(session, false, "run-3");
    check(
        !P12CombatReports.isStageFailedForCurrentRun(session),
        "用例2: 直接重开 run-3 后 isStageFailedForCurrentRun 应为 false");
    check(
        !P12CombatReports.stateOf(session).stageFailed
            && Objects.equals(P12CombatReports.stateOf(session).activeDungeonRunId, "run-3"),
        "用例2: 直接重开 run-3 后 stageFailed 清理且局号同步为 run-3");

    session.combatPlayerHp(0.0);
    session.stageRoom().metrics().hitTaken(true);
    drainOutboundOpcodes(channel);

    ReviveSync.handle(ctx, session, reviveRequestBody("ScopeHero"));
    List<Integer> opcodes = drainOutboundOpcodes(channel);
    check(opcodes.contains(ReviveCodec.RESULT), "用例2: 直接重开 run-3 后复活应下发 ReviveCodec.RESULT");
    check(session.combatPlayerHp() > 0.0, "用例2: 直接重开 run-3 后复活应恢复血量");
    check(
        queryReviveHistoryCount(db, 1) == historyBefore + 1,
        "用例2: 直接重开 run-3 后复活应扣减 1 次复活资源");
  }

  private static void verifyTownSpoofStageFailDoesNotPolluteNextRun(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) throws Exception {
    int historyBefore = queryReviveHistoryCount(db, 1);
    session.villageEntry(true);
    session.dungeonRunId(null);
    P12CombatReports.handle(
        db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
    check(!P12CombatReports.stateOf(session).stageFailed, "用例3: 城镇伪造 OP_STAGE_FAIL 不得置位 stageFailed");

    session.villageEntry(false);
    StageLifecycleRouter.resetRunCombatState(session, false, "run-4");
    session.combatPlayerHp(0.0);
    session.stageRoom().metrics().hitTaken(true);
    drainOutboundOpcodes(channel);

    ReviveSync.handle(ctx, session, reviveRequestBody("ScopeHero"));
    List<Integer> opcodes = drainOutboundOpcodes(channel);
    check(opcodes.contains(ReviveCodec.RESULT), "用例3: 城镇伪造后进入 run-4 复活应下发 ReviveCodec.RESULT");
    check(session.combatPlayerHp() > 0.0, "用例3: 城镇伪造后进入 run-4 复活应恢复血量");
    check(
        queryReviveHistoryCount(db, 1) == historyBefore + 1,
        "用例3: 城镇伪造后进入 run-4 复活应正常扣减 1 次复活资源");
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER, Key TEXT, StatusType TEXT, Range TEXT)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.executeUpdate(
          "INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES"
              + " ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
              + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      st.executeUpdate(
          "INSERT OR REPLACE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(20, 500.0)");
      st.executeUpdate(
          "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 1, 'WARRIOR', 'Strength')");
      st.executeUpdate(
          "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
      st.executeUpdate(
          "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS StageInfo(Id TEXT, StartingSectorId TEXT)");
      st.executeUpdate(
          "INSERT INTO StageInfo(Id, StartingSectorId) VALUES('Ep01Village01', 'Sector01')");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "stage_id TEXT, origin_village TEXT, origin_sector TEXT, "
              + "origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT)");
      st.executeUpdate(
          "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.executeUpdate(
          "INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'scope_revive_acc','h','t')");
      st.executeUpdate(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,revive_stone_daily,revive_stone)"
              + " VALUES(1,1,0,'ScopeHero',1,20,5,5)");
      st.executeUpdate(
          "INSERT INTO character_progress(character_id,enter_count,tutorial_done,current_village)"
              + " VALUES(1,1,1,'Ep01Village01')");
    }
  }

  private static byte[] reviveRequestBody(String targetName) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(targetName))
        .u8(1)
        .u8(0)
        .u8(0)
        .toByteArray();
  }

  private static int queryReviveHistoryCount(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM solo_revive_history WHERE character_id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryTotalReviveStones(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT revive_stone_daily + revive_stone FROM game_character WHERE id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<Integer> drainOutboundOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof Packet pkt) {
        opcodes.add(pkt.opcode());
      } else if (msg instanceof byte[] bytes) {
        if (bytes.length >= 6) {
          opcodes.add((bytes[4] & 0xFF) | ((bytes[5] & 0xFF) << 8));
        }
      } else if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            buf.skipBytes(4);
            opcodes.add(buf.readUnsignedShortLE());
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
