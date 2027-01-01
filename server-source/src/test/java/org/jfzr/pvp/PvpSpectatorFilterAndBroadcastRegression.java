/* 【模块职责】验证观战者 list_type=0 隔离、倒计时全房广播 AllCountdownEnd 与比分同房广播 ScoreChanged。
 * 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 驱动隔离 SQLite，校验推送监听、Netty 通道与落库状态。
 * 【线程模型与不变量】单 JVM 隔离临时库；观战者不阻塞开战/退房结算、不被选为房主或对手，且绝不向离线/跨房会话误推。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 PvpMatchStore/PvpCombatLedger/PvpMatchService 过滤与广播逻辑后必须运行本测试。
 */
package org.jfzr.pvp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpSpectatorFilterAndBroadcastRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpSpectatorFilterAndBroadcastRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-spec-broadcast-");
    Path dbPath = dir.resolve("pvp_spec_broadcast.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifySpectatorRoomCountdownCombatLeaveAndHostGuards(db, dao);
      verifyRankedRoomLeaveWithSpectatorAwardsCombatant(dao);
      verifyWaitingRoomHostLeaveDoesNotPromoteSpectator(dao);
      verifyPureDuelCountdownSuppressionAndScoreBroadcast(db, dao);
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(List::of);
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpSpectatorFilterAndBroadcastRegression (all 4 suites passed)");
  }

  private static void verifySpectatorRoomCountdownCombatLeaveAndHostGuards(
      Database db, P12WaveStateDao dao) throws Exception {
    int playerA = 6101;
    int playerB = 6102;
    int spectatorC = 6103;
    int outsiderD = 6104;
    int room = PvpMatchService.createRoom(dao, playerA, "Alpha6101", "SpecArena", "1V1", "Arena01", 2, 5, false);
    check(room > 0, "含观战者房间创建失败");
    check(PvpMatchService.joinRoom(dao, room, playerB, "Beta6102", 2), "参战者 B 入房失败");

    // 观战者 C 以 watch=true 加入房间（list_type=1, team=0）
    byte[] watchJoin = new PacketWriter()
        .u32(room).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
    Map<String, Object> watchRes = sendDirect(dao, spectatorC, "Spec6103", PvpMatchService.OP_JOIN_ROOM, watchJoin);
    check("OK".equals(watchRes.get("Result")), "观战者 C 入房失败: " + watchRes);
    check(queryInt(dao, "SELECT list_type FROM pvp_room_member WHERE room_serial=? AND character_id=?",
        room, spectatorC) == 1, "观战者 list_type 必须为 1");

    // 手动移交房主给观战者必须被拒绝
    Map<String, Object> badLeader = sendDirect(dao, playerA, "Alpha6101",
        PvpMatchService.OP_CHANGE_LEADER, RoleListBuilder.wstr("Spec6103"));
    check(Integer.valueOf(1).equals(badLeader.get("Result")), "禁止将房主移交给观战者");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=?", room) == playerA,
        "房主必须仍为参战者 A");

    sendDirect(dao, playerB, "Beta6102", PvpMatchService.OP_READY, EMPTY);
    check(PvpMatchService.startRoom(dao, playerA).started(), "含观战者房间应允许开战");

    verifySpectatorCountdownAndScorePushes(db, dao, room, playerA, playerB, spectatorC, outsiderD);

    // 参战者 B 中途退房后，即使观战者 C 仍在房内也必须立即 SETTLED
    sendDirect(dao, playerB, "Beta6102", PvpMatchService.OP_LEAVE_ROOM, EMPTY);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "含观战者房间在参战者 B 退房后必须立即结算为 SETTLED");
  }

  private static void verifySpectatorCountdownAndScorePushes(
      Database db, P12WaveStateDao dao, int room,
      int playerA, int playerB, int spectatorC, int outsiderD) {
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chC = new EmbeddedChannel();
    EmbeddedChannel closedCh = new EmbeddedChannel();
    closedCh.close();
    Session sA = makeSession(playerA, "Alpha6101", chA);
    Session sB = makeSession(playerB, "Beta6102", chB);
    Session sC = makeSession(spectatorC, "Spec6103", chC);
    Session sD = makeSession(outsiderD, "Outside6104", null);
    Session sRevoked = makeSession(playerA, "AlphaRevoked", null);
    sRevoked.revoke();
    Session sClosed = makeSession(spectatorC, "SpecClosed", closedCh);

    Map<Integer, List<Packet>> pushed = new LinkedHashMap<>();
    PvpMatchService.setOnlineSessionSupplier(() -> List.of(sRevoked, sClosed, sA, sB, sC, sD));
    PvpMatchService.setPushListenerForTest(
        (s, pkt) -> pushed.computeIfAbsent(s.characterId(), k -> new ArrayList<>()).add(pkt));
    try {
      // 观战者上报 CountdownEnd 被拒绝且不推进计数
      check(sendOnline(db, sC, PvpMatchService.OP_COUNTDOWN_END).isEmpty(), "观战者 CountdownEnd 不得下发回包");
      check(!PvpMatchService.isCountdownCompleted(dao, room), "观战者上报不得触发倒计时完成");

      // A 先完成倒计时 -> 被抑制，无广播
      check(sendOnline(db, sA, PvpMatchService.OP_COUNTDOWN_END).isEmpty(), "首位参战者应抑制初次回复");
      check(pushed.isEmpty(), "未全员完成时不得推送 AllCountdownEnd: " + pushed);

      // B 完成倒计时 -> B 收直回 9413，A 与观战者 C 收到广播 9413，B 不重复收推，D 不收推
      List<Packet> bReplies = sendOnline(db, sB, PvpMatchService.OP_COUNTDOWN_END);
      check(bReplies.size() == 1 && bReplies.getFirst().opcode() == PvpMatchService.OP_S2C_ALL_COUNTDOWN_END,
          "最后一名参战者 B 应直接收到 AllCountdownEnd (9413)");
      check(PvpMatchService.isCountdownCompleted(dao, room), "含观战者房间双方参战者完成后应立即进入完成态");
      check(countOpcode(pushed.get(playerA), PvpMatchService.OP_S2C_ALL_COUNTDOWN_END) == 1,
          "先完成倒计时的 A 应收到 1 次 AllCountdownEnd 广播: " + pushed);
      check(countOpcode(pushed.get(spectatorC), PvpMatchService.OP_S2C_ALL_COUNTDOWN_END) == 1,
          "观战者 C 应收到 1 次 AllCountdownEnd 广播: " + pushed);
      check(countOpcode(pushed.get(playerB), PvpMatchService.OP_S2C_ALL_COUNTDOWN_END) == 0,
          "触发者 B 不得重复收到 AllCountdownEnd 推送");
      check(!pushed.containsKey(outsiderD), "非本房间在线会话 D 不得收到广播");
      verifyNettyOutboundOpcode(chA, PvpMatchService.OP_S2C_ALL_COUNTDOWN_END);
      verifyNettyOutboundOpcode(chC, PvpMatchService.OP_S2C_ALL_COUNTDOWN_END);

      verifyCombatLedgerExcludesSpectatorAndBroadcastsScore(dao, room, playerA, playerB, spectatorC, outsiderD, pushed);
      verifyOnlineCombatScoreSingleBroadcast(dao, playerA, playerB, spectatorC, outsiderD, pushed);
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(List::of);
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
      chC.finishAndReleaseAll();
      closedCh.finishAndReleaseAll();
    }
  }

  private static void verifyCombatLedgerExcludesSpectatorAndBroadcastsScore(
      P12WaveStateDao dao, int room, int playerA, int playerB, int spectatorC, int outsiderD,
      Map<Integer, List<Packet>> pushed) {
    pushed.clear();
    long now = System.currentTimeMillis();
    check(!PvpMatchService.recordCombatKill(dao, room, spectatorC, playerB, List.of(), now).accepted(),
        "观战者不得作为击杀者记分");
    check(!PvpMatchService.recordCombatKill(dao, room, playerA, spectatorC, List.of(), now).accepted(),
        "观战者不得作为被击杀者记分");
    check(!PvpMatchService.recordCombatDamage(dao, room, spectatorC, playerB, 100L, now).accepted(),
        "观战者不得记录伤害");
    check(!PvpMatchService.recordAuthoritativeSubstageWin(dao, room, spectatorC, now).accepted(),
        "观战者不得记录小回合胜场");
    check(!PvpMatchService.requestRevive(dao, spectatorC, "Spec6103", now).revived(),
        "观战者不得触发复活");
    check(pushed.isEmpty(), "被拒绝的观战者战斗事件不得广播 ScoreChanged");

    // 伤害事件不改变比分，不应广播 ScoreChanged
    check(PvpMatchService.recordCombatDamage(dao, room, playerA, playerB, 500L, now).accepted(),
        "参战者伤害应被接受");
    check(pushed.isEmpty(), "未改变比分的伤害事件不应推送 ScoreChanged");

    // 小回合胜场：对手必须解析为参战者 B 而非观战者 C，并广播 ScoreChanged(1, 0)
    var sub = PvpMatchService.recordAuthoritativeSubstageWin(dao, room, playerA, now);
    check(sub.accepted() && sub.redScore() == 1 && sub.blueScore() == 0, "小回合胜场比分应为 1:0");
    verifyScorePushToRoom(pushed, playerA, playerB, spectatorC, outsiderD, 1, 0);

    // 权威击杀：广播 ScoreChanged(2, 0) 给 A、B、C，不给 D
    pushed.clear();
    var kill = PvpMatchService.recordCombatKill(dao, room, playerA, playerB, List.of(), now + 100L);
    check(kill.accepted() && kill.redScore() == 2 && kill.blueScore() == 0, "击杀后比分应为 2:0");
    verifyScorePushToRoom(pushed, playerA, playerB, spectatorC, outsiderD, 2, 0);
  }

  private static void verifyOnlineCombatScoreSingleBroadcast(
      P12WaveStateDao dao, int playerA, int playerB, int spectatorC, int outsiderD,
      Map<Integer, List<Packet>> pushed) {
    long now = System.currentTimeMillis() + 200L;
    // 在线击杀入口：A、B、观战者 C 各恰好收到 1 次 0xE131，房外 D 为 0 次（总推送数 3）
    pushed.clear();
    var onlineKill = PvpMatchService.onOnlineCombatKill(dao, playerA, playerB, List.of(), now);
    check(onlineKill.accepted() && onlineKill.redScore() == 3 && onlineKill.blueScore() == 0,
        "在线击杀后比分应为 3:0");
    check(totalPushedCount(pushed) == 3,
        "含观战者 3 人房单次 onOnlineCombatKill 推送总数必须为 3: " + totalPushedCount(pushed));
    verifyScorePushToRoom(pushed, playerA, playerB, spectatorC, outsiderD, 3, 0);

    // 在线回合结束入口：A、B、观战者 C 各恰好收到 1 次 0xE131，房外 D 为 0 次（总推送数 3）
    pushed.clear();
    var onlineRound = PvpMatchService.onOnlineRoundEnd(dao, playerA, now + 100L);
    check(onlineRound.accepted() && onlineRound.redScore() == 4 && onlineRound.blueScore() == 0,
        "在线回合结束后比分应为 4:0");
    check(totalPushedCount(pushed) == 3,
        "含观战者 3 人房单次 onOnlineRoundEnd 推送总数必须为 3: " + totalPushedCount(pushed));
    verifyScorePushToRoom(pushed, playerA, playerB, spectatorC, outsiderD, 4, 0);
  }

  private static void verifyRankedRoomLeaveWithSpectatorAwardsCombatant(P12WaveStateDao dao)
      throws Exception {
    int playerA = 6201;
    int playerB = 6202;
    int spectatorC = 6203;
    int room = PvpMatchService.createRoom(dao, playerA, "RankA", "RankedSpec", "1V1", "Arena01", 2, 3, true);
    check(room > 0 && PvpMatchService.joinRoom(dao, room, playerB, "RankB", 2), "排位房建房/入房失败");
    byte[] watchJoin = new PacketWriter().u32(room).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
    check("OK".equals(sendDirect(dao, spectatorC, "RankSpec", PvpMatchService.OP_JOIN_ROOM, watchJoin).get("Result")),
        "排位房观战入房失败");
    sendDirect(dao, playerB, "RankB", PvpMatchService.OP_READY, EMPTY);
    check(PvpMatchService.startRoom(dao, playerA).started(), "排位房开战失败");

    PvpMatchService.leaveRoom(dao, playerB);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "含观战者的排位房退房后必须立即 SETTLED");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=?", room) == playerA,
        "排位退房必须判定参战者 A 获胜而非观战者");
    check(queryInt(dao, "SELECT loser_id FROM pvp_match_history WHERE room_serial=?", room) == playerB,
        "排位退房败者必须为 B");
  }

  private static void verifyWaitingRoomHostLeaveDoesNotPromoteSpectator(P12WaveStateDao dao)
      throws Exception {
    int hostA = 6301;
    int spectatorC = 6302;
    int room = PvpMatchService.createRoom(dao, hostA, "WaitHost", "HostGuard", "1V1", "Arena01", 2, 3, false);
    byte[] watchJoin = new PacketWriter().u32(room).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
    check("OK".equals(sendDirect(dao, spectatorC, "WaitSpec", PvpMatchService.OP_JOIN_ROOM, watchJoin).get("Result")),
        "等待房观战者入房失败");

    PvpMatchService.leaveRoom(dao, hostA);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "仅剩观战者时房主退房必须关闭房间为 SETTLED");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=?", room) != spectatorC,
        "观战者绝不可被自动顺延为房主");
  }

  private static void verifyPureDuelCountdownSuppressionAndScoreBroadcast(
      Database db, P12WaveStateDao dao) {
    int playerA = 6401;
    int playerB = 6402;
    int room = PvpMatchService.createRoom(dao, playerA, "DuelA", "Pure1v1", "1V1", "Arena01", 2, 3, false);
    check(room > 0 && PvpMatchService.joinRoom(dao, room, playerB, "DuelB", 2), "1v1 房间创建失败");
    sendDirect(dao, playerB, "DuelB", PvpMatchService.OP_READY, EMPTY);
    check(PvpMatchService.startRoom(dao, playerA).started(), "1v1 房间开战失败");

    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    Session sA = makeSession(playerA, "DuelA", chA);
    Session sB = makeSession(playerB, "DuelB", chB);
    Map<Integer, List<Packet>> pushed = new LinkedHashMap<>();
    PvpMatchService.setOnlineSessionSupplier(() -> List.of(sA, sB));
    PvpMatchService.setPushListenerForTest(
        (s, pkt) -> pushed.computeIfAbsent(s.characterId(), k -> new ArrayList<>()).add(pkt));
    try {
      // A 先发 CountdownEnd -> 初次回复被抑制
      check(sendOnline(db, sA, PvpMatchService.OP_COUNTDOWN_END).isEmpty(), "A 初次 CountdownEnd 应被抑制");
      check(pushed.isEmpty(), "A 单方完成时不得提前广播");

      // B 后发 CountdownEnd -> B 得直回 9413，A 通过推送监听器收到 9413
      List<Packet> bDone = sendOnline(db, sB, PvpMatchService.OP_COUNTDOWN_END);
      check(bDone.size() == 1 && bDone.getFirst().opcode() == PvpMatchService.OP_S2C_ALL_COUNTDOWN_END,
          "B 完成倒计时应收到直回 AllCountdownEnd (9413)");
      check(countOpcode(pushed.get(playerA), PvpMatchService.OP_S2C_ALL_COUNTDOWN_END) == 1,
          "A 必须通过推送监听器收到 AllCountdownEnd (9413)");
      check(countOpcode(pushed.get(playerB), PvpMatchService.OP_S2C_ALL_COUNTDOWN_END) == 0,
          "B 不应重复收到推送 AllCountdownEnd");

      // 重复上报不再二次广播
      sendOnline(db, sB, PvpMatchService.OP_COUNTDOWN_END);
      check(countOpcode(pushed.get(playerA), PvpMatchService.OP_S2C_ALL_COUNTDOWN_END) == 1,
          "重复 CountdownEnd 不应再次向 A 广播");

      // 击杀后全房在线成员（A 与 B）均收到 ScoreChanged (57649)
      pushed.clear();
      var kill = PvpMatchService.recordCombatKill(dao, room, playerA, playerB, List.of(), System.currentTimeMillis());
      check(kill.accepted() && kill.redScore() == 1 && kill.blueScore() == 0, "1v1 击杀应记分 1:0");
      verifySingleScorePacket(pushed.get(playerA), 1, 0, "A");
      verifySingleScorePacket(pushed.get(playerB), 1, 0, "B");
      verifyPureDuelOnlineScorePushes(dao, playerA, playerB, pushed);
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(List::of);
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void verifyPureDuelOnlineScorePushes(
      P12WaveStateDao dao, int playerA, int playerB, Map<Integer, List<Packet>> pushed) {
    long now = System.currentTimeMillis() + 100L;
    pushed.clear();
    var onlineKill = PvpMatchService.onOnlineCombatKill(dao, playerA, playerB, List.of(), now);
    check(onlineKill.accepted() && onlineKill.redScore() == 2 && onlineKill.blueScore() == 0,
        "2 人房 onOnlineCombatKill 应记分 2:0");
    check(totalPushedCount(pushed) == 2,
        "2 人房单次 onOnlineCombatKill 推送计数必须严格等于 2: " + totalPushedCount(pushed));
    verifySingleScorePacket(pushed.get(playerA), 2, 0, "DuelA-onlineKill");
    verifySingleScorePacket(pushed.get(playerB), 2, 0, "DuelB-onlineKill");

    pushed.clear();
    var onlineRound = PvpMatchService.onOnlineRoundEnd(dao, playerA, now + 100L);
    check(onlineRound.accepted() && onlineRound.settled()
            && onlineRound.redScore() == 3 && onlineRound.blueScore() == 0,
        "2 人房 onOnlineRoundEnd 应记分 3:0 并触发结算");
    check(totalPushedCount(pushed) == 2,
        "2 人房单次 onOnlineRoundEnd 推送计数必须严格等于 2: " + totalPushedCount(pushed));
    verifySingleScorePacket(pushed.get(playerA), 3, 0, "DuelA-onlineRoundEnd");
    verifySingleScorePacket(pushed.get(playerB), 3, 0, "DuelB-onlineRoundEnd");
  }

  private static void verifyScorePushToRoom(
      Map<Integer, List<Packet>> pushed, int playerA, int playerB, int spectatorC, int outsiderD,
      int expectedRed, int expectedBlue) {
    verifySingleScorePacket(pushed.get(playerA), expectedRed, expectedBlue, "A");
    verifySingleScorePacket(pushed.get(playerB), expectedRed, expectedBlue, "B");
    verifySingleScorePacket(pushed.get(spectatorC), expectedRed, expectedBlue, "SpectatorC");
    check(!pushed.containsKey(outsiderD), "非本房会话 D 不得收到 ScoreChanged");
  }

  private static void verifySingleScorePacket(
      List<Packet> packets, int expectedRed, int expectedBlue, String label) {
    check(packets != null && packets.size() == 1
            && packets.getFirst().opcode() == PvpMatchService.OP_S2C_SCORE_CHANGED,
        label + " 应收到 1 个 ScoreChanged (57649) 推送: " + packets);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(
        PvpMatchService.OP_S2C_SCORE_CHANGED, packets.getFirst().body());
    check(((Number) decoded.get("RedTeamScore")).intValue() == expectedRed
            && ((Number) decoded.get("BlueTeamScore")).intValue() == expectedBlue,
        label + " ScoreChanged 字段不匹配: " + decoded);
  }

  private static void verifyNettyOutboundOpcode(EmbeddedChannel ch, int expectedOpcode) {
    ByteBuf out = ch.readOutbound();
    check(out != null, "在线 Netty 通道应收到推送帧");
    byte[] raw = new byte[out.readableBytes()];
    out.readBytes(raw);
    out.release();
    check(FrameCodec.peekOpcode(raw) == expectedOpcode,
        "Netty 推送帧 opcode 不匹配: " + FrameCodec.peekOpcode(raw));
  }

  private static int totalPushedCount(Map<Integer, List<Packet>> pushed) {
    int total = 0;
    for (List<Packet> packets : pushed.values()) {
      total += packets.size();
    }
    return total;
  }

  private static int countOpcode(List<Packet> packets, int opcode) {
    if (packets == null) {
      return 0;
    }
    int count = 0;
    for (Packet pkt : packets) {
      if (pkt.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  private static Session makeSession(int charId, String account, EmbeddedChannel ch) {
    Session session = new Session("spec-test-" + charId + "-" + account, ch, null);
    session.characterId(charId);
    session.account(account);
    return session;
  }

  private static Map<String, Object> sendDirect(
      P12WaveStateDao dao, int characterId, String account, int opcode, byte[] body) {
    Session session = makeSession(characterId, account, null);
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, characterId, session, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static List<Packet> sendOnline(Database db, Session session, int opcode) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, EMPTY), replies::add),
        "未命中 P12WaveRouter 路由: 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    return replies;
  }

  private static int queryInt(P12WaveStateDao dao, String sql, Object... args) throws Exception {
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql, Object... args) throws Exception {
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
