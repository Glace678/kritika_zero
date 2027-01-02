/* 【模块职责】验证服务端权威 PVP 计分账本、ScoreBoard/MVP/Revive/RankList 载荷与防伪造报分。
 * 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 生产入口写入隔离 SQLite 并解码校验回包。
 * 【线程模型与不变量】单 JVM 隔离临时库；权威战斗事件达胜场分自动结算，伪造 OP_ADD_SCORE/OP_WIN_SUBSTAGE 返回 Result=1。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 PVP 计分、复活或榜单载荷后运行本回归与 PhaseEPvpRaidRegression。
 */
package org.jfzr.pvp.arena;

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
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.pvp.arena.PvpScoreBoardQueries.ScoreBoardEntry;
import org.jfzr.pvp.arena.PvpWirePayloads.PvpModeRecord;
import org.jfzr.session.Session;

public final class PvpScoringLedgerRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpScoringLedgerRegression() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("PvpScoringLedgerRegression FAILED: " + label);
    }
  }

  private static Session makeSession(int charId, String name) {
    Session s = new Session("pvp-ledger-" + charId, null, null);
    s.characterId(charId);
    s.playerSerial(charId + 50000);
    s.account(name);
    return s;
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch handled 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    if (!route.emitsReply()) {
      check(replies.isEmpty(), "state-only opcode must not emit reply: 0x" + Integer.toHexString(opcode));
      return null;
    }
    check(replies.size() == 1, "expected single reply for 0x" + Integer.toHexString(opcode));
    return replies.getFirst();
  }

  private static Map<String, Object> dispatchDecoded(Database db, Session session, int opcode) {
    Packet reply = dispatchRaw(db, session, opcode, EMPTY);
    check(reply != null, "reply required for 0x" + Integer.toHexString(opcode));
    if (opcode == PvpMatchService.OP_RANK_LIST) {
      return PvpWirePayloads.decodeRankListReply(reply.body());
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static List<ScoreBoardEntry> queryScoreBoard(Database db, Session session) {
    Packet reply = dispatchRaw(db, session, PvpMatchService.OP_SCORE_BOARD, EMPTY);
    check(reply != null, "ScoreBoard reply expected");
    return PvpWirePayloads.decodeScoreBoardReply(reply.body());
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

  @SuppressWarnings("unchecked")
  private static void verifyEmptyBoardAndRankList(Database db) throws Exception {
    Session ghost = makeSession(5999, "GhostUnranked");
    List<ScoreBoardEntry> emptyBoard = queryScoreBoard(db, ghost);
    check(emptyBoard.isEmpty(), "empty ScoreBoard must not return placeholder players");

    Map<String, Object> emptyRank = dispatchDecoded(db, ghost, PvpMatchService.OP_RANK_LIST);
    check(((List<PvpRankRow>) emptyRank.get("TopRankList")).isEmpty(), "empty TopRankList");
    check(((List<PvpRankRow>) emptyRank.get("MyRankList")).isEmpty(), "empty MyRankList");
    check(((Map<Integer, PvpModeRecord>) emptyRank.get("PvpRecordInfos")).isEmpty(),
        "empty PvpRecordInfos");
    check(((Number) emptyRank.get("ListCount")).intValue() == 0, "empty ListCount=0");
    check(((Number) emptyRank.get("PvpRankUpdataTime")).longValue() == 0L, "empty updateTime=0");
  }

  @SuppressWarnings("unchecked")
  private static void verifyRankedMatchFullLifecycle(Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_type INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, class_type) VALUES "
          + "(5101, 51010, 7), (5102, 51020, 12), (5103, 51030, 3)");
    }

    Session alpha = makeSession(5101, "AlphaHero");
    Session beta = makeSession(5102, "BetaRival");
    Session bystander = makeSession(5103, "BystanderUnranked");

    var q1 = PvpMatchService.enqueue(dao, 5101, "AlphaHero", "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, 5102, "BetaRival", "RANKED_1V1");
    check(!q1.matched() && q2.matched() && q2.roomSerial() > 0, "ranked match created");
    int room = q2.roomSerial();

    // Verify client forgery of OP_ADD_SCORE and OP_WIN_SUBSTAGE still rejected
    Map<String, Object> forgeAdd = new java.util.LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, 5101, alpha, new Packet(PvpMatchService.OP_ADD_SCORE, EMPTY), forgeAdd);
    check(Integer.valueOf(1).equals(forgeAdd.get("Result")), "forged OP_ADD_SCORE returns Result=1");
    Map<String, Object> forgeWin = new java.util.LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, 5101, alpha, new Packet(PvpMatchService.OP_WIN_SUBSTAGE, EMPTY), forgeWin);
    check(Integer.valueOf(1).equals(forgeWin.get("Result")), "forged OP_WIN_SUBSTAGE returns Result=1");
    check(queryInt(db, "SELECT score FROM pvp_room_member WHERE room_serial=? AND character_id=?", room, 5101) == 0,
        "forged score packets did not mutate score");

    // Alive player cannot revive
    Map<String, Object> reviveAlive = dispatchDecoded(db, beta, PvpMatchService.OP_REVIVE);
    check(((Number) reviveAlive.get("Result")).intValue() == 1, "alive player revive rejected");

    // Authoritative damage + kill 1 (at now - 1000ms so cooldown still active)
    long now = System.currentTimeMillis();
    var dmg1 = PvpMatchService.recordCombatDamage(dao, room, 5101, 5102, 12500L, now - 1200L);
    check(dmg1.accepted() && !dmg1.settled(), "damage 1 recorded");

    var kill1 = PvpMatchService.recordCombatKill(dao, room, 5101, 5102, List.of(), now - 1000L);
    check(kill1.accepted() && !kill1.settled() && kill1.redScore() == 1 && kill1.blueScore() == 0,
        "kill 1 updated redScore=1: " + kill1);
    check(kill1.scoreChangedPacket() != null
        && kill1.scoreChangedPacket().opcode() == PvpMatchService.OP_S2C_SCORE_CHANGED,
        "kill 1 emitted 0xE131 ScoreChanged packet");
    Map<String, Object> sc1 = P12BinaryWireCodec.decodeS2c(
        PvpMatchService.OP_S2C_SCORE_CHANGED, kill1.scoreChangedPacket().body());
    check(((Number) sc1.get("RedTeamScore")).intValue() == 1
        && ((Number) sc1.get("BlueTeamScore")).intValue() == 0, "ScoreChanged 1-0 decoded");

    // Revive while cooldown active -> rejected
    Map<String, Object> reviveEarly = dispatchDecoded(db, beta, PvpMatchService.OP_REVIVE);
    check(((Number) reviveEarly.get("Result")).intValue() == 1, "revive during cooldown rejected");

    // Kill 2 recorded with timestamp > 5s ago so cooldown is elapsed -> revive succeeds
    var dmg2 = PvpMatchService.recordCombatDamage(dao, room, 5101, 5102, 9500L, now - 7000L);
    check(dmg2.accepted(), "damage 2 recorded");
    var kill2 = PvpMatchService.recordCombatKill(dao, room, 5101, 5102, List.of(), now - 6000L);
    check(kill2.accepted() && !kill2.settled() && kill2.redScore() == 2, "kill 2 updated redScore=2");

    // Query live ScoreBoard before revive
    List<ScoreBoardEntry> liveBoard = queryScoreBoard(db, alpha);
    check(liveBoard.size() == 2, "ScoreBoard contains both real players: " + liveBoard.size());
    ScoreBoardEntry alphaRow = liveBoard.stream().filter(e -> e.characterId() == 5101).findFirst().orElseThrow();
    ScoreBoardEntry betaRow = liveBoard.stream().filter(e -> e.characterId() == 5102).findFirst().orElseThrow();
    check(alphaRow.kills() == 2 && alphaRow.deaths() == 0 && alphaRow.currentStreak() == 2
        && alphaRow.maxStreak() == 2 && alphaRow.damageDealt() == 22000L && alphaRow.score() == 2,
        "alpha live ScoreBoard stats accurate: " + alphaRow);
    check(betaRow.kills() == 0 && betaRow.deaths() == 2 && betaRow.dead() && betaRow.reviveCount() == 0,
        "beta live ScoreBoard stats accurate: " + betaRow);

    // Beta revives after cooldown elapsed
    Map<String, Object> reviveOk = dispatchDecoded(db, beta, PvpMatchService.OP_REVIVE);
    check(((Number) reviveOk.get("Result")).intValue() == 0, "revive after cooldown succeeded: " + reviveOk);
    check("BetaRival".equals(reviveOk.get("RevivePlayerId")), "RevivePlayerId matches: " + reviveOk);
    check(((Number) reviveOk.get("RevivePositionIndex")).intValue() >= 1, "valid RevivePositionIndex");

    // Duplicate revive immediately rejected
    Map<String, Object> reviveDup = dispatchDecoded(db, beta, PvpMatchService.OP_REVIVE);
    check(((Number) reviveDup.get("Result")).intValue() == 1, "duplicate revive rejected");

    // Kill 3 reaches fight_end_score (3) -> atomically settles match!
    var kill3 = PvpMatchService.recordCombatKill(dao, room, 5101, 5102, List.of(), now);
    check(kill3.accepted() && kill3.settled() && kill3.settlement() != null, "kill 3 auto-settled match");
    check(kill3.redScore() == 3 && kill3.mvpCharacterId() == 5101, "final score 3-0 and MVP=5101");
    check(kill3.settlement().winnerAfter() > kill3.settlement().winnerBefore(), "ranked winner gained points");
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "room state is SETTLED");
    check(queryInt(db, "SELECT winner_score FROM pvp_match_history WHERE room_serial=?", room) == 3,
        "history recorded winner_score=3");
    check(queryInt(db, "SELECT mvp_id FROM pvp_match_history WHERE room_serial=?", room) == 5101,
        "history recorded mvp_id=5101");

    // Post-settlement combat events rejected
    var postKill = PvpMatchService.recordCombatKill(dao, room, 5101, 5102, List.of(), now + 100L);
    check(!postKill.accepted(), "post-settlement kill rejected");

    // Query OP_MVP -> real MVP, class, streak, winCount, deltaPoint, isRankedGame
    Map<String, Object> mvpReply = dispatchDecoded(db, alpha, PvpMatchService.OP_MVP);
    long expectedDelta = kill3.settlement().winnerAfter() - kill3.settlement().winnerBefore();
    check(((Number) mvpReply.get("Result")).intValue() == 0, "OP_MVP Result=0");
    check("AlphaHero".equals(mvpReply.get("MvpId")), "OP_MVP MvpId=AlphaHero: " + mvpReply);
    check(((Number) mvpReply.get("ClassId")).intValue() == 7, "OP_MVP ClassId=7: " + mvpReply);
    check(((Number) mvpReply.get("WinningStreak")).intValue() == 1, "OP_MVP WinningStreak=1: " + mvpReply);
    check(((Number) mvpReply.get("WinCount")).intValue() == 1, "OP_MVP WinCount=1: " + mvpReply);
    check(((Number) mvpReply.get("DeltaPoint")).longValue() == expectedDelta,
        "OP_MVP DeltaPoint matches settlement: " + mvpReply);
    check(Boolean.TRUE.equals(mvpReply.get("IsRankedGame")), "OP_MVP IsRankedGame=true");

    // Query OP_RANK_LIST for Alpha -> populated TopRankList, MyRankList, PvpRecordInfos, UpdateTime
    Packet alphaRankPacket = dispatchRaw(db, alpha, PvpMatchService.OP_RANK_LIST, EMPTY);
    check(alphaRankPacket != null, "OP_RANK_LIST reply expected for Alpha");
    verifyRankListNativeWireContract(alphaRankPacket.body(), 2);
    Map<String, Object> alphaRank = PvpWirePayloads.decodeRankListReply(alphaRankPacket.body());
    List<PvpRankRow> topList = (List<PvpRankRow>) alphaRank.get("TopRankList");
    List<PvpRankRow> myList = (List<PvpRankRow>) alphaRank.get("MyRankList");
    Map<Integer, PvpModeRecord> recMap = (Map<Integer, PvpModeRecord>) alphaRank.get("PvpRecordInfos");
    int rankedKey = PvpWirePayloads.modeKeyFor("RANKED");
    int oneVOneKey = PvpWirePayloads.modeKeyFor("RANKED_1V1");
    check(topList.size() == 2 && topList.getFirst().characterId() == 5101
        && topList.getFirst().rank() == 1 && topList.getFirst().rating() == kill3.settlement().winnerAfter(),
        "TopRankList ordered with Alpha #1: " + topList);
    check(myList.size() == 1 && myList.getFirst().characterId() == 5101 && myList.getFirst().rank() == 1,
        "MyRankList contains Alpha #1: " + myList);
    check(recMap.containsKey(rankedKey) && recMap.get(rankedKey).wins() == 1
        && recMap.get(rankedKey).losses() == 0,
        "PvpRecordInfos contains accurate RANKED(0) stats: " + recMap);
    check(recMap.containsKey(oneVOneKey) && recMap.get(oneVOneKey).wins() == 1
        && recMap.get(oneVOneKey).losses() == 0,
        "PvpRecordInfos contains accurate RANKED_1V1(1) stats: " + recMap);
    check(((Number) alphaRank.get("ListCount")).intValue() == 2, "ListCount=2");
    check(((Number) alphaRank.get("PvpRankUpdataTime")).longValue() > 0L, "PvpRankUpdataTime > 0");

    // Query OP_RANK_LIST for unranked bystander -> TopRankList populated, MyRankList empty, NO row created
    Map<String, Object> bystanderRank = dispatchDecoded(db, bystander, PvpMatchService.OP_RANK_LIST);
    check(((List<PvpRankRow>) bystanderRank.get("TopRankList")).size() == 2, "bystander sees top 2");
    check(((List<PvpRankRow>) bystanderRank.get("MyRankList")).isEmpty(), "bystander MyRankList empty");
    check(((Map<Integer, PvpModeRecord>) bystanderRank.get("PvpRecordInfos")).isEmpty(),
        "bystander PvpRecordInfos empty");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id=?", 5103) == 0,
        "read-only OP_RANK_LIST did not create row for bystander");
  }

  private static void verifyTeamSubstageWinAndMvpSelection(Database db, P12WaveStateDao dao)
      throws Exception {
    int room = PvpMatchService.createRoom(dao, 5201, "RedLead", "Team2v2", "PARTY", "Arena02", 4, 2, false);
    check(room > 0, "team room created");
    check(PvpMatchService.joinRoom(dao, room, 5202, "RedCarry", 1), "RedCarry joined");
    check(PvpMatchService.joinRoom(dao, room, 5203, "BlueA", 2), "BlueA joined");
    check(PvpMatchService.joinRoom(dao, room, 5204, "BlueB", 2), "BlueB joined");
    dispatchRaw(db, makeSession(5202, "RedCarry"), PvpMatchService.OP_READY, EMPTY);
    dispatchRaw(db, makeSession(5203, "BlueA"), PvpMatchService.OP_READY, EMPTY);
    dispatchRaw(db, makeSession(5204, "BlueB"), PvpMatchService.OP_READY, EMPTY);
    Map<String, Object> start = dispatchDecoded(db, makeSession(5201, "RedLead"), PvpMatchService.OP_START_PVP);
    check(((Number) start.get("Result")).intValue() == 0, "2v2 room started");

    long now = System.currentTimeMillis();
    // RedCarry deals huge damage and gets kill 1 with RedLead assist
    PvpMatchService.recordCombatDamage(dao, room, 5202, 5203, 50000L, now - 500L);
    var k1 = PvpMatchService.recordCombatKill(dao, room, 5202, 5203, List.of(5201), now - 300L);
    check(k1.accepted() && !k1.settled() && k1.redScore() == 1, "2v2 kill 1 recorded");

    // RedLead scores authoritative substage win -> reaches fight_end_score=2 and settles!
    var subWin = PvpMatchService.recordAuthoritativeSubstageWin(dao, room, 5201, now);
    check(subWin.accepted() && subWin.settled() && subWin.redScore() == 2, "substage win settled 2v2");
    // RedCarry (5202) has higher contribution (50000 dmg + 1 kill) than RedLead (5201) -> MVP is 5202!
    check(subWin.mvpCharacterId() == 5202, "MVP selected highest contributor RedCarry (5202): " + subWin);

    Map<String, Object> mvpReply = dispatchDecoded(db, makeSession(5201, "RedLead"), PvpMatchService.OP_MVP);
    check("RedCarry".equals(mvpReply.get("MvpId")), "unranked 2v2 OP_MVP returned RedCarry: " + mvpReply);
    check(((Number) mvpReply.get("DeltaPoint")).longValue() == 0L, "unranked DeltaPoint=0");
    check(Boolean.FALSE.equals(mvpReply.get("IsRankedGame")), "unranked IsRankedGame=false");

    List<ScoreBoardEntry> board = queryScoreBoard(db, makeSession(5201, "RedLead"));
    ScoreBoardEntry lead = board.stream().filter(e -> e.characterId() == 5201).findFirst().orElseThrow();
    ScoreBoardEntry carry = board.stream().filter(e -> e.characterId() == 5202).findFirst().orElseThrow();
    check(lead.assists() == 1 && lead.roundWins() == 1 && lead.score() == 1, "RedLead assists+roundWins: " + lead);
    check(carry.kills() == 1 && carry.damageDealt() == 50000L && carry.score() == 1, "RedCarry stats: " + carry);
  }

  private static void verifySpectatorNotSelectedAsLoser(Database db, P12WaveStateDao dao)
      throws Exception {
    int room = PvpMatchService.createRoom(dao, 5301, "SpecWin", "SpecLedger", "1V1", "Arena01", 2, 1, false);
    check(room > 0, "custom spectator ledger room created");
    check(PvpMatchService.joinRoom(dao, room, 5302, "SpecLose", 2), "opponent joined");
    dispatchRaw(db, makeSession(5302, "SpecLose"), PvpMatchService.OP_READY, EMPTY);
    Map<String, Object> start = dispatchDecoded(db, makeSession(5301, "SpecWin"), PvpMatchService.OP_START_PVP);
    check(((Number) start.get("Result")).intValue() == 0, "custom spectator ledger room started");

    // Join a spectator whose character_id (100) is lower than the real opponent (5302).
    byte[] watchBody = new PacketWriter().u32(room).u16(0).u8(1).toByteArray();
    Packet watchReply = dispatchRaw(db, makeSession(100, "LowIdWatcher"), PvpMatchService.OP_JOIN_ROOM, watchBody);
    check(watchReply != null, "low-id spectator join reply received");
    check(queryInt(db, "SELECT list_type FROM pvp_room_member WHERE room_serial=? AND character_id=?",
        room, 100) == 1, "low-id spectator joined with list_type=1");

    long now = System.currentTimeMillis();
    var subWin = PvpMatchService.recordAuthoritativeSubstageWin(dao, room, 5301, now);
    check(subWin.accepted() && subWin.settled(), "substage win settled room with spectator");
    check(queryInt(db, "SELECT winner_id FROM pvp_match_history WHERE room_serial=?", room) == 5301,
        "history winner_id is 5301");
    check(queryInt(db, "SELECT loser_id FROM pvp_match_history WHERE room_serial=?", room) == 5302,
        "history loser_id must be real opponent 5302, not low-id spectator 100");
  }

  private static void skipRawRankArray(PacketReader reader, int expectedFieldTag, String label) {
    int fieldTag = reader.u16();
    int arrayType = reader.u16();
    check(fieldTag == expectedFieldTag && arrayType == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        label + " raw header mismatch: tag=" + fieldTag + " type=" + arrayType);
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      int itemTag = reader.u16();
      int itemType = reader.u16();
      check(itemTag == P12BinaryWireCodec.itemTag16(i)
          && itemType == PvpWirePayloads.PVP_RANK_INFO_TYPE16,
          label + "[" + i + "] raw item header mismatch");
      reader.u32(); // rank
      reader.u64(); // characterId
      skipWideString(reader); // playerName
      reader.u32(); // rating
      reader.u32(); // wins
      reader.u32(); // losses
      reader.u32(); // draws
      reader.u32(); // streak
      reader.u32(); // gradeNumber
      skipWideString(reader); // tier
    }
  }

  private static void skipWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= reader.remaining(), "valid raw wstr length");
    reader.bytes(codeUnits * 2);
  }

  private static void verifyRankListNativeWireContract(byte[] body, int expectedMinEntries) {
    int expectedType16 = OpcodeHash.hash16("Apple::PvpRecordInfo");
    check(expectedType16 == 34545, "hash16(Apple::PvpRecordInfo) must be 34545");
    PacketReader reader = new PacketReader(body);
    reader.u32(); // Result
    skipRawRankArray(reader, 21731, "TopRankList");
    skipRawRankArray(reader, 15353, "MyRankList");
    reader.u32(); // ListCount

    int fieldTag = reader.u16();
    int mapType = reader.u16();
    check(fieldTag == 53545, "PvpRecordInfos fieldTag must be 53545, got " + fieldTag);
    check(mapType == 52878, "PvpRecordInfos mapType must be 52878, got " + mapType);
    int count = (int) reader.u32();
    check(count >= expectedMinEntries,
        "PvpRecordInfos entry count must be >= " + expectedMinEntries + ", got " + count);
    verifyRecordMapEntries(reader, count, expectedType16);

    int gradeTag = reader.u16();
    int gradeType = reader.u16();
    check(gradeTag == 22172 && gradeType == 21432,
        "PvpGradeInfo header mismatch after PvpRecordInfos: " + gradeTag + ":" + gradeType);
    reader.u32(); // PvpGradeNumber
    reader.u32(); // BattlePoint
    reader.u32(); // BattlePointOnline

    int timeTag = reader.u16();
    int timeType = reader.u16();
    check(timeTag == 18285 && timeType == 30425,
        "PvpRankUpdataTime header mismatch: " + timeTag + ":" + timeType);
    reader.u64(); // timestamp
    check(reader.remaining() == 0,
        "OP_RANK_LIST trailing bytes after PvpRankUpdataTime: " + reader.remaining());
  }

  private static void verifyRecordMapEntries(PacketReader reader, int count, int expectedType16) {
    for (int i = 0; i < count; i++) {
      int beforeKey = reader.remaining();
      reader.u32(); // 4-byte i32 key
      int keyLen = beforeKey - reader.remaining();
      check(keyLen == 4, "PvpRecordInfos[" + i + "] keyLen must be 4, got " + keyLen);

      int valueTag = reader.u16();
      int valueType16 = reader.u16();
      check(valueTag == P12BinaryWireCodec.mapValueTag16(i),
          "PvpRecordInfos[" + i + "] valueTag mismatch: " + valueTag);
      check(valueType16 == 34545 && valueType16 == expectedType16,
          "PvpRecordInfos[" + i + "] valueType16 must be 34545, got " + valueType16);

      int beforeVal = reader.remaining();
      reader.u32(); // i32 WinCount
      reader.u32(); // i32 LoseCount
      int valLen = beforeVal - reader.remaining();
      check(valLen == 8, "PvpRecordInfos[" + i + "] valLen must be 8, got " + valLen);
    }
  }

  private static void verifyRecordMapDeduplication() {
    var payload = PvpWirePayloads.encodeRecordInfos(List.of(
        new PvpModeRecord(1, 2, 1),
        new PvpModeRecord(1, 3, 4),
        new PvpModeRecord(0, 5, 5)));
    check(payload.keyType16() == 0 && payload.valueType16() == 34545,
        "encodeRecordInfos must use scalar keyType16=0 and valueType16=34545");
    check(payload.mapEntries().size() == 2,
        "duplicate modeKey entries must be deduplicated: " + payload.mapEntries().size());
    Map.Entry<byte[], byte[]> first = payload.mapEntries().getFirst();
    check(first.getKey().length == 4 && first.getValue().length == 8,
        "encoded entry sizes must be 4-byte key and 8-byte value");
    PacketReader keyReader = new PacketReader(first.getKey());
    PacketReader valReader = new PacketReader(first.getValue());
    check((int) keyReader.u32() == 1 && (int) valReader.u32() == 5 && (int) valReader.u32() == 5,
        "duplicate modeKey=1 must aggregate wins=5, losses=5");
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

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-scoring-ledger-");
    Path dbPath = dir.resolve("ledger.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyRecordMapDeduplication();
      verifyEmptyBoardAndRankList(db);
      verifyRankedMatchFullLifecycle(db, dao);
      verifyTeamSubstageWinAndMvpSelection(db, dao);
      verifySpectatorNotSelectedAsLoser(db, dao);
      System.out.println("PASS: PvpScoringLedgerRegression (ledger, ScoreBoard, MVP, Revive, RankList, anti-cheat)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }
}
