/* 【模块职责】验证演练房模式锁定、自定义房模式白名单、房间信息变更防护及结算层 is_trial 纵深隔离。
 * 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 生产入口写入隔离临时 SQLite 并回读校验。
 * 【线程模型与不变量】OP_TRIAL 恒锁定 TRIAL 且对正式服经济、锦标赛与每日台账零外溢；自定义房禁止注入保留模式。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改建房白名单或 recordResult 演练隔离逻辑后运行本回归。
 */
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpTrialIsolationAndModeWhitelistRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpTrialIsolationAndModeWhitelistRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-trial-whitelist-");
    try {
      verifyProbe6TrialZeroLeakage(dir);
      verifyCustomRoomModeWhitelist(dir);
      verifyChangeRoomInfoGuards(dir);
      verifyLegacyDirtyTrialRoomSettlementIsolation(dir);
      verifyActiveSeasonPrelimSettlementConsistency(dir);
      System.out.println("PASS: PvpTrialIsolationAndModeWhitelistRegression");
    } finally {
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyProbe6TrialZeroLeakage(Path dir) throws Exception {
    Path dbFile = dir.resolve("probe6_trial_isolation.db");
    Database db = new Database(dbFile.toString());
    try {
      seedCharacters(db);
      Session attacker = session(1001, "AttackerA");
      Session helper = session(2001, "HelperB");

      Map<String, Object> applyA = sendRouted(db, attacker, PvpMatchService.OP_APPLY_TOURN, EMPTY);
      Map<String, Object> applyB = sendRouted(db, helper, PvpMatchService.OP_APPLY_TOURN, EMPTY);
      check(intField(applyA, "Result") == 0 && intField(applyB, "Result") == 0,
          "both accounts registered for tournament");

      byte[] forgedTrial = encodeCreateRoomBody(
          "TrialForge", "", false, PvpMatchService.MODE_TOURN_PRELIM, "Arena01", 3, 2, true);
      Map<String, Object> trialRes = sendRouted(db, attacker, PvpMatchService.OP_TRIAL, forgedTrial);
      check(intField(trialRes, "Result") == 0, "OP_TRIAL succeeded: " + trialRes);
      check(trialRes.containsKey("StageHash") && trialRes.containsKey("TimeStamp"),
          "OP_TRIAL keeps original protocol fields: " + trialRes);
      int roomSerial = intField(trialRes, "RoomSerial");
      check(roomSerial > 0, "OP_TRIAL created room");
      check(queryInt(db, "SELECT is_trial FROM pvp_room WHERE room_serial=?", roomSerial) == 1,
          "pvp_room.is_trial must be 1");
      check("TRIAL".equals(queryStr(db, "SELECT mode FROM pvp_room WHERE room_serial=?", roomSerial)),
          "OP_TRIAL must force mode=TRIAL");
      check("TRIAL".equals(queryStr(db, "SELECT battle_type FROM pvp_room WHERE room_serial=?", roomSerial)),
          "OP_TRIAL must force battle_type=TRIAL");

      byte[] joinBody = new PacketWriter().u32(roomSerial).bytes(RoleListBuilder.wstr("")).u8(0).toByteArray();
      Map<String, Object> joined = sendRouted(db, helper, PvpMatchService.OP_JOIN_ROOM, joinBody);
      check("OK".equals(joined.get("Result")), "helper joined trial room: " + joined);
      sendRouted(db, helper, PvpMatchService.OP_READY, EMPTY);
      Map<String, Object> started = sendRouted(db, attacker, PvpMatchService.OP_START_PVP, EMPTY);
      check(intField(started, "Result") == 0, "trial room started");

      sendRouted(db, helper, PvpMatchService.OP_GIVE_UP, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "trial room settled after helper forfeit");
      check(queryInt(db, "SELECT prelim_wins FROM pvp_tournament_entry WHERE character_id=1001") == 0,
          "trial forfeit must not increment prelim_wins");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_daily_reward_progress") == 0,
          "trial forfeit must not pollute pvp_daily_reward_progress");

      Map<String, Object> rewardRes = sendRouted(db, attacker, PvpMatchService.OP_TOURN_PART_REWARD, EMPTY);
      check(intField(rewardRes, "Result") == 1, "0xDEFA rejected without real prelim participation");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1001") == 0L,
          "live gold delta must be 0");
      check(queryLong(db, "SELECT dia FROM game_character WHERE id=1001") == 0L,
          "live dia delta must be 0");
    } finally {
      cleanup(db, dbFile);
    }
  }

  private static void verifyCustomRoomModeWhitelist(Path dir) throws Exception {
    Path dbFile = dir.resolve("custom_whitelist.db");
    Database db = new Database(dbFile.toString());
    try {
      seedCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hostA = session(1001, "HostA");
      Session hostB = session(2001, "HostB");
      Session hostC = session(3001, "HostC");

      Map<String, Object> rPrelim = sendRouted(db, hostA, PvpMatchService.OP_CREATE_ROOM,
          encodeCreateRoomBody("FakePrelim", "", false, PvpMatchService.MODE_TOURN_PRELIM, "Arena01", 3, 2, false));
      int serialA = intField(rPrelim, "RoomSerial");
      check("1V1".equals(queryStr(db, "SELECT mode FROM pvp_room WHERE room_serial=?", serialA)),
          "OP_CREATE_ROOM TOURNAMENT_PRELIM normalized to 1V1");
      check("1V1".equals(queryStr(db, "SELECT battle_type FROM pvp_room WHERE room_serial=?", serialA)),
          "OP_CREATE_ROOM battle_type normalized to 1V1");

      Map<String, Object> rFinals = sendRouted(db, hostB, PvpMatchService.OP_CREATE_ROOM,
          encodeCreateRoomBody("FakeFinals", "", false, PvpMatchService.MODE_TOURN_FINALS, "Arena01", 3, 2, false));
      int serialB = intField(rFinals, "RoomSerial");
      check("1V1".equals(queryStr(db, "SELECT mode FROM pvp_room WHERE room_serial=?", serialB)),
          "OP_CREATE_ROOM TOURNAMENT_FINALS normalized to 1V1");

      Map<String, Object> rValid = sendRouted(db, hostC, PvpMatchService.OP_CREATE_ROOM,
          encodeCreateRoomBody("TeamRoom", "", false, "DEATHMATCH", "Arena02", 5, 4, false));
      int serialC = intField(rValid, "RoomSerial");
      check("DEATHMATCH".equals(queryStr(db, "SELECT mode FROM pvp_room WHERE room_serial=?", serialC)),
          "whitelisted DEATHMATCH preserved");

      PvpMatchService.leaveRoom(dao, 1001);
      int apiRoom = PvpMatchService.createRoom(
          dao, 1001, "HostA", "ApiForge", "GUILD_SIEGE", "Arena01", 2, 3, false);
      check(apiRoom > 0, "createRoom API created room");
      check("1V1".equals(queryStr(db, "SELECT mode FROM pvp_room WHERE room_serial=?", apiRoom)),
          "createRoom API GUILD_SIEGE normalized to 1V1");
    } finally {
      cleanup(db, dbFile);
    }
  }

  private static void verifyChangeRoomInfoGuards(Path dir) throws Exception {
    Path dbFile = dir.resolve("change_room_info.db");
    Database db = new Database(dbFile.toString());
    try {
      seedCharacters(db);
      Session trialHost = session(1001, "TrialHost");
      Session customHost = session(2001, "CustomHost");

      Map<String, Object> trialRes = sendRouted(db, trialHost, PvpMatchService.OP_TRIAL,
          encodeCreateRoomBody("TrialRoom", "", false, "TRIAL", "Arena01", 3, 2, false));
      int trialSerial = intField(trialRes, "RoomSerial");

      byte[] changeBody = new PacketWriter()
          .u32(2) // DEATHMATCH
          .bytes(RoleListBuilder.wstr("Arena03"))
          .u32(5)
          .bytes(RoleListBuilder.wstr("TrialRenamed"))
          .toByteArray();
      Map<String, Object> changed = sendRouted(db, trialHost, PvpMatchService.OP_CHANGE_ROOM_INFO, changeBody);
      check(intField(changed, "Result") == 0, "trial room info update succeeded");
      check("TRIAL".equals(queryStr(db, "SELECT mode FROM pvp_room WHERE room_serial=?", trialSerial)),
          "trial room mode stays TRIAL after changeRoomInfo");
      check("TRIAL".equals(queryStr(db, "SELECT battle_type FROM pvp_room WHERE room_serial=?", trialSerial)),
          "trial room battle_type stays TRIAL after changeRoomInfo");

      Map<String, Object> customRes = sendRouted(db, customHost, PvpMatchService.OP_CREATE_ROOM,
          encodeCreateRoomBody("CustomRoom", "", false, "TEAM", "Arena01", 3, 4, false));
      int customSerial = intField(customRes, "RoomSerial");
      try (Connection conn = db.open()) {
        boolean ok = PvpMatchStore.updateRoomInfo(
            conn, customSerial, 2001, PvpMatchService.MODE_TOURN_PRELIM,
            "Arena02", 4, "CustomRoom2", null, null, System.currentTimeMillis());
        check(ok, "updateRoomInfo accepted other fields");
      }
      check("TEAM".equals(queryStr(db, "SELECT mode FROM pvp_room WHERE room_serial=?", customSerial)),
          "custom room mode never modified by updateRoomInfo");
      check("TEAM".equals(queryStr(db, "SELECT battle_type FROM pvp_room WHERE room_serial=?", customSerial)),
          "reserved battle_type ignored by updateRoomInfo");
    } finally {
      cleanup(db, dbFile);
    }
  }

  private static void verifyLegacyDirtyTrialRoomSettlementIsolation(Path dir) throws Exception {
    Path dbFile = dir.resolve("legacy_dirty_trial.db");
    Database db = new Database(dbFile.toString());
    try {
      seedCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      PvpMatchService.applyTournament(dao, PvpMatchService.DEFAULT_SEASON_ID, 1001, "Alpha");
      PvpMatchService.applyTournament(dao, PvpMatchService.DEFAULT_SEASON_ID, 2001, "Beta");

      long now = System.currentTimeMillis();
      int dirtyRoom;
      try (Connection conn = db.open()) {
        PvpMatchService.ensureSchema(conn);
        dirtyRoom = PvpMatchStore.insertRoom(conn, "LegacyDirtyTrial", 1001,
            PvpMatchService.MODE_TOURN_PRELIM, PvpMatchService.MODE_TOURN_PRELIM,
            "Arena01", 2, 3, false, true, "", false, true, "PVP_CH_1", now);
        PvpMatchStore.upsertRoomMember(conn, dirtyRoom, 1001, "Alpha", 1, 0, true);
        PvpMatchStore.upsertRoomMember(conn, dirtyRoom, 2001, "Beta", 2, 1, true);
        PvpMatchService.recordResult(conn, dirtyRoom, false, 1001, 2001, false, now);
      }

      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", dirtyRoom)),
          "dirty trial room marked SETTLED");
      check(queryInt(db, "SELECT prelim_wins FROM pvp_tournament_entry WHERE character_id=1001") == 0,
          "dirty trial room skipped applyPrelimSettlement");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_daily_reward_progress") == 0,
          "dirty trial room skipped recordDailyMatchProgress");
    } finally {
      cleanup(db, dbFile);
    }
  }

  private static void verifyActiveSeasonPrelimSettlementConsistency(Path dir) throws Exception {
    Path dbFile = dir.resolve("season2_prelim.db");
    Database db = new Database(dbFile.toString());
    try {
      seedCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var rotated = PvpMatchService.rotateSeason(dao, System.currentTimeMillis());
      check(rotated.rotated() && rotated.newSeasonId() == 2, "rotated to season 2");

      var a1 = PvpMatchService.applyTournament(dao, 2, 1001, "Alpha");
      var a2 = PvpMatchService.applyTournament(dao, 2, 2001, "Beta");
      check(a1.resultCode() == 0 && a2.resultCode() == 0, "registered in season 2");
      var j1 = PvpMatchService.joinTournamentPrelim(dao, 2, 1001, "Alpha");
      var j2 = PvpMatchService.joinTournamentPrelim(dao, 2, 2001, "Beta");
      check(j1.resultCode() == 0 && j2.resultCode() == 0 && j2.roomSerial() > 0, "matched season 2 prelim room");

      PvpMatchService.settleMatch(dao, j2.roomSerial(), 1001, 2001, false, System.currentTimeMillis());
      check(queryInt(db,
          "SELECT prelim_wins FROM pvp_tournament_entry WHERE season_id=2 AND character_id=1001") == 1,
          "season 2 prelim win recorded in season 2");
      check(queryInt(db,
          "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=1") == 0,
          "season 1 untouched by season 2 prelim settlement");
    } finally {
      cleanup(db, dbFile);
    }
  }

  private static byte[] encodeCreateRoomBody(
      String roomName, String password, boolean secret, String battleType,
      String mapId, int fightEndScore, int maxPlayers, boolean rankedFlag) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(roomName))
        .bytes(RoleListBuilder.wstr(password))
        .u8(secret ? 1 : 0)
        .bytes(RoleListBuilder.wstr(battleType))
        .bytes(RoleListBuilder.wstr(mapId))
        .u32(fightEndScore)
        .u32(maxPlayers)
        .u8(rankedFlag ? 1 : 0)
        .toByteArray();
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, gold, dia) VALUES "
          + "(1001, 100, 0, 0), (2001, 200, 0, 0), (3001, 300, 0, 0)");
    }
  }

  private static Session session(int characterId, String account) {
    Session s = new Session("trial-iso-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(characterId + 70000);
    s.account(account);
    return s;
  }

  private static Map<String, Object> sendRouted(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch handled 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    if (!route.emitsReply()) {
      return Map.of();
    }
    check(replies.size() == 1, "single reply for 0x" + Integer.toHexString(opcode));
    return PvpMatchService.decodeRoomReply(route, replies.getFirst().body());
  }

  private static int intField(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Number, "expected numeric field " + key + " in " + map);
    return ((Number) value).intValue();
  }

  private static int queryInt(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String queryStr(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void cleanup(Database db, Path dbFile) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    db.close();
    Files.deleteIfExists(dbFile);
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }
}
