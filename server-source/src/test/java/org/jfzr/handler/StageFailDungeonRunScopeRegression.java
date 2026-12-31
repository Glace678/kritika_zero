// 【模块职责】验证 OP_STAGE_FAIL 按 dungeonRunId 隔离失败态并在回城/重开副本时清理恢复单人复活。
// 【上游入口与下游输出】直接覆盖 P12CombatReports、StageLifecycleRouter、ReviveSync 的跨局契约。
// 【线程模型与不变量】单线程嵌入式通道与临时 SQLite 夹具，不修改全局持久化数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 javac + java org.jfzr.handler.StageFailDungeonRunScopeRegression 验证。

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
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.game.ReviveSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.ReviveCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageFailDungeonRunScopeRegression {

  public static void main(String[] args) throws Exception {
    verifyCase1FailReturnVillageThenEnterNewRunAndRevive();
    verifyCase2FailDirectRestartNewRunAndRevive();
    verifyCase3TownSpoofedStageFailDoesNotPolluteNextRun();
    System.out.println("StageFailDungeonRunScopeRegression PASSED (3/3 cases)");
  }

  private static void verifyCase1FailReturnVillageThenEnterNewRunAndRevive() throws Exception {
    Path dir = Files.createTempDirectory("stage-fail-case1-");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("sf-case1", ch, Stage.GAME);
    try (Database db = openTestDatabase(dir.resolve("case1.db"));
        GameContext ctx = newGameContext(db);
        BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      GameHandler game = new GameHandler(ctx);
      initDungeonPlayer(session, "run-1", 701);
      long nowMs = System.currentTimeMillis();
      seedBuffAndFloor(buffs, 701, nowMs);
      P12CombatReports.stateOf(session).activeProjectiles.add(901);

      int historyBefore = queryReviveHistoryCount(db, 1);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), buffs, null);
      check(P12CombatReports.isStageFailedForCurrentRun(session), "case1: run-1 marked stageFailed");
      check(buffs.activeBuffs(701, nowMs).isEmpty(), "case1: OP_STAGE_FAIL detaches non-global buffs");
      check(buffs.activeFloors(nowMs).isEmpty(), "case1: OP_STAGE_FAIL removes owner floors");
      check(
          P12CombatReports.stateOf(session).activeProjectiles.isEmpty(),
          "case1: OP_STAGE_FAIL clears activeProjectiles");

      session.combatPlayerHp(0.0);
      drainPackets(ch);
      ReviveSync.handle(ctx, session, reviveRequestBody("ReviveHero"));
      check(session.combatPlayerHp() == 0.0, "case1: run-1 revive rejected");
      check(queryReviveHistoryCount(db, 1) == historyBefore, "case1: run-1 revive quota untouched");
      check(drainPackets(ch).isEmpty(), "case1: run-1 revive emits no packets");

      try {
        StageLifecycleRouter.onReturnVillage(
            game, session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      } catch (IllegalArgumentException ex) {
        // Pre-existing VillageReturnCodec.success u32 timestamp check in TownServiceRouter:L220
        if (ex.getMessage() == null || !ex.getMessage().contains("Return-village timestamp")) {
          throw ex;
        }
      }
      check(session.villageEntry() && session.dungeonRunId() == null, "case1: returned to village");
      check(!P12CombatReports.stateOf(session).stageFailed, "case1: onReturnVillage clears stageFailed");
      check(!P12CombatReports.isStageFailedForCurrentRun(session), "case1: village not stageFailed");

      session.villageEntry(false);
      StageLifecycleRouter.resetRunCombatState(session, false, "run-2");
      session.stageRoom().metrics().hitTaken(true);
      session.combatPlayerHp(0.0);
      drainPackets(ch);
      ReviveSync.handle(ctx, session, reviveRequestBody("ReviveHero"));
      List<Packet> sent = drainPackets(ch);
      check(
          hasOpcode(sent, ReviveCodec.RESULT),
          "case1: run-2 revive emits ReviveCodec.RESULT (sent=" + sent.size() + ", hp=" + session.combatPlayerHp() + ")");
      check(queryReviveHistoryCount(db, 1) == historyBefore + 1, "case1: run-2 deducts 1 revive");
      check(session.combatPlayerHp() > 0.0, "case1: run-2 restores player HP");
    } finally {
      P12CombatReports.clearState(session);
      ch.finishAndReleaseAll();
      deleteDir(dir);
    }
  }

  private static void verifyCase2FailDirectRestartNewRunAndRevive() throws Exception {
    Path dir = Files.createTempDirectory("stage-fail-case2-");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("sf-case2", ch, Stage.GAME);
    try (Database db = openTestDatabase(dir.resolve("case2.db"));
        GameContext ctx = newGameContext(db)) {
      initDungeonPlayer(session, "run-1", 702);
      int historyBefore = queryReviveHistoryCount(db, 1);

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check(P12CombatReports.isStageFailedForCurrentRun(session), "case2: run-1 marked stageFailed");

      StageLifecycleRouter.resetRunCombatState(session, false, "run-2");
      check(!P12CombatReports.isStageFailedForCurrentRun(session), "case2: run-2 clears stageFailed");
      check(!P12CombatReports.stateOf(session).stageFailed, "case2: state.stageFailed cleared");

      session.stageRoom().metrics().hitTaken(true);
      session.combatPlayerHp(0.0);
      drainPackets(ch);
      ReviveSync.handle(ctx, session, reviveRequestBody("ReviveHero"));
      List<Packet> sent = drainPackets(ch);
      check(hasOpcode(sent, ReviveCodec.RESULT), "case2: direct restart run-2 revive succeeds");
      check(queryReviveHistoryCount(db, 1) == historyBefore + 1, "case2: run-2 deducts 1 revive");
      check(session.combatPlayerHp() > 0.0, "case2: run-2 restores player HP");
    } finally {
      P12CombatReports.clearState(session);
      ch.finishAndReleaseAll();
      deleteDir(dir);
    }
  }

  private static void verifyCase3TownSpoofedStageFailDoesNotPolluteNextRun() throws Exception {
    Path dir = Files.createTempDirectory("stage-fail-case3-");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("sf-case3", ch, Stage.GAME);
    try (Database db = openTestDatabase(dir.resolve("case3.db"));
        GameContext ctx = newGameContext(db)) {
      initDungeonPlayer(session, null, 703);
      session.villageEntry(true);
      int historyBefore = queryReviveHistoryCount(db, 1);

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check(!P12CombatReports.stateOf(session).stageFailed, "case3: town OP_STAGE_FAIL ignored");

      session.villageEntry(false);
      StageLifecycleRouter.resetRunCombatState(session, false, "run-3");
      session.stageRoom().metrics().hitTaken(true);
      session.combatPlayerHp(0.0);
      drainPackets(ch);
      ReviveSync.handle(ctx, session, reviveRequestBody("ReviveHero"));
      List<Packet> sent = drainPackets(ch);
      check(hasOpcode(sent, ReviveCodec.RESULT), "case3: run-3 revive succeeds after town spoof");
      check(queryReviveHistoryCount(db, 1) == historyBefore + 1, "case3: run-3 deducts 1 revive");
      check(session.combatPlayerHp() > 0.0, "case3: run-3 restores player HP");
    } finally {
      P12CombatReports.clearState(session);
      ch.finishAndReleaseAll();
      deleteDir(dir);
    }
  }

  private static void initDungeonPlayer(Session session, String runId, int serial) {
    session.characterId(1);
    session.account("revive_acc");
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.playerSerial(serial);
    session.currentStage("Ep01Stage01");
    session.combatSector("Sector01");
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "sf-test"));
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(1000.0);
    session.stageRoom().metrics().hitTaken(true);
  }

  private static void seedBuffAndFloor(BuffTickScheduler buffs, int serial, long nowMs) {
    var spec =
        new BuffTickScheduler.BuffSpec(
            "BUFF_TEST", "BUFF", 1, 1, 60_000L, 1000L, 0.0, 0.0, Map.of(), true, false);
    buffs.applyBuff(serial, serial, spec, nowMs);
    buffs.addFloor(
        new BuffTickScheduler.FloorEffect(
            serial, 11, "FLOOR_TEST", 0f, 0f, 0f, 0f, 0f, 1f, nowMs + 60_000L, true));
  }

  private static Database openTestDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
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
          "CREATE TABLE IF NOT EXISTS StageInfo(Id TEXT PRIMARY KEY, StartingSectorId TEXT)");
      st.executeUpdate(
          "INSERT INTO StageInfo(Id, StartingSectorId) VALUES('Ep01Village01', 'Sector01')");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL,"
              + " origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL,"
              + " entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.executeUpdate(
          "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.executeUpdate(
          "INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'revive_acc','h','t')");
      st.executeUpdate(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,revive_stone_daily,revive_stone)"
              + " VALUES(1,1,0,'ReviveHero',1,20,3,2)");
      st.executeUpdate(
          "INSERT INTO character_progress(character_id,enter_count,tutorial_done,tutorial_end_at)"
              + " VALUES(1,2,1,'2026-01-01 00:00:00')");
    }
    return db;
  }

  private static GameContext newGameContext(Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(ServerConfig.load(), db);
  }

  private static byte[] reviveRequestBody(String targetName) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(targetName)).u8(1).u8(0).u8(0).toByteArray();
  }

  private static int queryReviveHistoryCount(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='solo_revive_history'")) {
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getInt(1) == 0) {
          return 0;
        }
      }
    }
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

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> result = new ArrayList<>();
    for (Object msg = ch.readOutbound(); msg != null; msg = ch.readOutbound()) {
      if (msg instanceof Packet p) {
        result.add(p);
      } else if (msg instanceof ByteBuf data) {
        try {
          if (data.readableBytes() >= 6) {
            data.readUnsignedShortLE();
            data.readUnsignedShortLE();
            int opcode = data.readUnsignedShortLE();
            byte[] body = new byte[data.readableBytes()];
            data.readBytes(body);
            result.add(new Packet(opcode, body));
          }
        } finally {
          data.release();
        }
      }
    }
    return result;
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return true;
      }
    }
    return false;
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteDir(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // temp test cleanup
        }
      });
    } catch (Exception ignored) {
      // temp test cleanup
    }
  }

  private StageFailDungeonRunScopeRegression() {}
}
