/* 【模块职责】验证 PvpMatchService.onOnlineCombatKill 与 onOnlineRoundEnd 的单次 ScoreChanged (0xE131) 广播契约。
 * 【上游入口与下游输出】直接驱动 PvpMatchService 与隔离 SQLite，校验推送监听计数、收包角色范围与载荷比分字段。
 * 【线程模型与不变量】单 JVM 临时库隔离；同房每位在线参战者与观战者恰好收到 1 次 0xE131，房外/已吊销/关闭会话收到 0 次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 onOnlineCombatKill/onOnlineRoundEnd 或 emitCombatBroadcast 后必须运行本测试。
 */
package org.jfzr.pvp;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpOnlineScoreBroadcastRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpOnlineScoreBroadcastRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-online-score-broadcast-");
    Path dbPath = dir.resolve("pvp_online_score.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyTwoPlayerRoomSinglePush(dao);
      verifySpectatorRoomSinglePushAndOutsiderExclusion(dao);
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(List::of);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpOnlineScoreBroadcastRegression (2-player & spectator rooms)");
  }

  private static void verifyTwoPlayerRoomSinglePush(P12WaveStateDao dao) {
    int playerA = 7101;
    int playerB = 7102;
    int outsider = 7103;
    int room = PvpMatchService.createRoom(dao, playerA, "DuelA", "SinglePush1v1", "1V1", "Arena01", 2, 3, false);
    check(room > 0 && PvpMatchService.joinRoom(dao, room, playerB, "DuelB", 2), "2 人房建房/入房失败");
    sendDirect(dao, playerB, "DuelB", PvpMatchService.OP_READY, EMPTY);
    check(PvpMatchService.startRoom(dao, playerA).started(), "2 人房开战失败");

    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    Session sA = makeSession(playerA, "DuelA", chA);
    Session sB = makeSession(playerB, "DuelB", chB);
    Session sOut = makeSession(outsider, "Outside", null);
    Map<Integer, List<Packet>> pushed = new LinkedHashMap<>();
    PvpMatchService.setOnlineSessionSupplier(() -> List.of(sA, sB, sOut));
    PvpMatchService.setPushListenerForTest(
        (s, pkt) -> pushed.computeIfAbsent(s.characterId(), k -> new ArrayList<>()).add(pkt));
    try {
      long now = System.currentTimeMillis();
      var kill = PvpMatchService.onOnlineCombatKill(dao, playerA, playerB, List.of(), now);
      check(kill.accepted() && kill.redScore() == 1 && kill.blueScore() == 0, "onOnlineCombatKill 应记分 1:0");
      check(totalPushedCount(pushed) == 2,
          "2 人房单次 onOnlineCombatKill 推送总数必须严格等于 2: " + totalPushedCount(pushed));
      verifySingleScore(pushed.get(playerA), 1, 0, "DuelA-kill");
      verifySingleScore(pushed.get(playerB), 1, 0, "DuelB-kill");
      check(!pushed.containsKey(outsider), "房外角色不得收到 ScoreChanged");

      pushed.clear();
      var roundEnd = PvpMatchService.onOnlineRoundEnd(dao, playerA, now + 100L);
      check(roundEnd.accepted() && roundEnd.redScore() == 2 && roundEnd.blueScore() == 0,
          "onOnlineRoundEnd 应记分 2:0");
      check(totalPushedCount(pushed) == 2,
          "2 人房单次 onOnlineRoundEnd 推送总数必须严格等于 2: " + totalPushedCount(pushed));
      verifySingleScore(pushed.get(playerA), 2, 0, "DuelA-roundEnd");
      verifySingleScore(pushed.get(playerB), 2, 0, "DuelB-roundEnd");
      check(!pushed.containsKey(outsider), "房外角色不得收到 ScoreChanged");
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(List::of);
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void verifySpectatorRoomSinglePushAndOutsiderExclusion(P12WaveStateDao dao) {
    int playerA = 7201;
    int playerB = 7202;
    int spectatorC = 7203;
    int outsiderD = 7204;
    int room = PvpMatchService.createRoom(dao, playerA, "SpecA", "SinglePushSpec", "1V1", "Arena01", 2, 5, false);
    check(room > 0 && PvpMatchService.joinRoom(dao, room, playerB, "SpecB", 2), "含观战房建房/入房失败");
    byte[] watchJoin = new PacketWriter().u32(room).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
    Map<String, Object> watchRes = sendDirect(dao, spectatorC, "SpecC", PvpMatchService.OP_JOIN_ROOM, watchJoin);
    check("OK".equals(watchRes.get("Result")), "观战者入房失败: " + watchRes);
    sendDirect(dao, playerB, "SpecB", PvpMatchService.OP_READY, EMPTY);
    check(PvpMatchService.startRoom(dao, playerA).started(), "含观战房开战失败");

    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chC = new EmbeddedChannel();
    Session sA = makeSession(playerA, "SpecA", chA);
    Session sB = makeSession(playerB, "SpecB", chB);
    Session sC = makeSession(spectatorC, "SpecC", chC);
    Session sD = makeSession(outsiderD, "OutD", null);
    Map<Integer, List<Packet>> pushed = new LinkedHashMap<>();
    PvpMatchService.setOnlineSessionSupplier(() -> List.of(sA, sB, sC, sD));
    PvpMatchService.setPushListenerForTest(
        (s, pkt) -> pushed.computeIfAbsent(s.characterId(), k -> new ArrayList<>()).add(pkt));
    try {
      long now = System.currentTimeMillis();
      var kill = PvpMatchService.onOnlineCombatKill(dao, playerA, playerB, List.of(), now);
      check(kill.accepted() && kill.redScore() == 1 && kill.blueScore() == 0, "含观战房击杀应记分 1:0");
      check(totalPushedCount(pushed) == 3, "含观战 3 人房单次击杀推送总数必须为 3: " + totalPushedCount(pushed));
      verifyRoomPush(pushed, playerA, playerB, spectatorC, outsiderD, 1, 0);

      pushed.clear();
      var roundEnd = PvpMatchService.onOnlineRoundEnd(dao, playerA, now + 100L);
      check(roundEnd.accepted() && roundEnd.redScore() == 2 && roundEnd.blueScore() == 0, "含观战房回合结束应记分 2:0");
      check(totalPushedCount(pushed) == 3, "含观战 3 人房单次回合结束推送总数必须为 3: " + totalPushedCount(pushed));
      verifyRoomPush(pushed, playerA, playerB, spectatorC, outsiderD, 2, 0);
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(List::of);
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
      chC.finishAndReleaseAll();
    }
  }

  private static void verifyRoomPush(
      Map<Integer, List<Packet>> pushed, int playerA, int playerB, int spectatorC, int outsiderD,
      int red, int blue) {
    verifySingleScore(pushed.get(playerA), red, blue, "A");
    verifySingleScore(pushed.get(playerB), red, blue, "B");
    verifySingleScore(pushed.get(spectatorC), red, blue, "SpectatorC");
    check(!pushed.containsKey(outsiderD), "房外角色 D 不得收到 ScoreChanged");
  }

  private static void verifySingleScore(List<Packet> packets, int red, int blue, String label) {
    check(packets != null && packets.size() == 1
            && packets.getFirst().opcode() == PvpMatchService.OP_S2C_SCORE_CHANGED,
        label + " 应恰好收到 1 次 0xE131 推送: " + packets);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(
        PvpMatchService.OP_S2C_SCORE_CHANGED, packets.getFirst().body());
    check(((Number) decoded.get("RedTeamScore")).intValue() == red
            && ((Number) decoded.get("BlueTeamScore")).intValue() == blue,
        label + " ScoreChanged 比分不匹配: " + decoded);
  }

  private static int totalPushedCount(Map<Integer, List<Packet>> pushed) {
    int total = 0;
    for (List<Packet> packets : pushed.values()) {
      total += packets.size();
    }
    return total;
  }

  private static Session makeSession(int charId, String account, EmbeddedChannel ch) {
    Session session = new Session("online-score-test-" + charId, ch, null);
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
