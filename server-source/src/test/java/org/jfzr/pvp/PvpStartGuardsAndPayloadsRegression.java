/* 【模块职责】验证 StartPvp、CountdownEnd 与 RequestTeamBattleRoundStart 的独立状态守卫、开战载荷与倒计时聚合。
 * 【上游入口与下游输出】通过 P12WaveRouter 与 PvpMatchService 驱动临时 SQLite 库，校验在线/离线二进制回包。
 * 【线程模型与不变量】单线程隔离临时库执行；非法态拒绝并抑制无 Result 回包，倒计时幂等且掉线/退房自动重算不卡死。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更开战载荷、倒计时聚合或团队战出生坐标后必须运行本回归。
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
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PvpStartGuardsAndPayloadsRegression {
  private static final byte[] EMPTY = new byte[0];
  private static final int S2C_ALL_COUNTDOWN_END = 0x24C5;

  private PvpStartGuardsAndPayloadsRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-start-guards-");
    Path dbPath = dir.resolve("pvp_start_guards.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyCustomRoomStartCountdownAndRoundStart(db, dao);
      verifyCountdownRecalculationOnDisconnectAndLeave(dao);
      verifyRankedEnqueueDirectPlayingFlow(db, dao);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpStartGuardsAndPayloadsRegression (guards, payloads, countdown sync, leave recalc)");
  }

  private static void verifyCustomRoomStartCountdownAndRoundStart(Database db, P12WaveStateDao dao) {
    int host = 5101;
    int guest = 5102;
    int room = PvpMatchService.createRoom(dao, host, "Host5101", "GuardArena", "1V1", "Arena01", 2, 3, false);
    check(room > 0, "房间创建失败");
    check(PvpMatchService.joinRoom(dao, room, guest, "Guest5102", 2), "蓝队成员入房失败");

    // WAITING 态非法请求必须被拒绝，且在线模式抑制无 Result 回包
    verifyRejectedInWaitingState(db, dao, host, guest);

    // 准备后非房主仍不能 StartPvp，房主 StartPvp 成功并携带非零 StageHash 与 TimeStamp
    sendDirect(dao, guest, "Guest5102", PvpMatchService.OP_READY);
    Map<String, Object> nonHostStart = sendDirect(dao, guest, "Guest5102", PvpMatchService.OP_START_PVP);
    check(Integer.valueOf(1).equals(nonHostStart.get("Result")), "非房主 StartPvp 必须被拒绝");

    List<Packet> startReplies = sendOnline(db, host, "Host5101", PvpMatchService.OP_START_PVP);
    check(startReplies.size() == 1, "房主 StartPvp 应返回 1 个回包");
    Map<String, Object> startDecoded = decodeReply(PvpMatchService.OP_START_PVP, startReplies.getFirst());
    long expectedHash = Integer.toUnsignedLong(ItemHash.of("Arena01"));
    check(asLong(startDecoded, "Result") == 0L, "房主 StartPvp Result 应为 0: " + startDecoded);
    check(asLong(startDecoded, "StageHash") == expectedHash && expectedHash != 0L,
        "StartPvp StageHash 应为确定性非零地图哈希: " + startDecoded);
    check(asLong(startDecoded, "TimeStamp") > 0L, "StartPvp TimeStamp 应为非零秒级时间戳: " + startDecoded);
    check(asLong(startDecoded, "SpecialStageType") == 0L, "非排位 SpecialStageType 应为 0: " + startDecoded);

    // 重复 StartPvp 必须被拒绝
    Map<String, Object> dupStart = sendDirect(dao, host, "Host5101", PvpMatchService.OP_START_PVP);
    check(Integer.valueOf(1).equals(dupStart.get("Result")), "PLAYING 态重复 StartPvp 必须被拒绝");

    // 倒计时阶段：非房主先完成、重复上报幂等、房主最后完成触发 AllCountdownEnd (0x24C5)
    verifyCountdownSequence(db, dao, room, host, guest);

    // 团队战回合启动：返回有效红蓝队 ID 与非零出生位置/朝向向量
    List<Packet> roundReplies = sendOnline(db, guest, "Guest5102", PvpMatchService.OP_TEAM_ROUND_START);
    check(roundReplies.size() == 1, "PLAYING 态 RequestTeamBattleRoundStart 应返回回包");
    Map<String, Object> roundDecoded = decodeReply(PvpMatchService.OP_TEAM_ROUND_START, roundReplies.getFirst());
    check(asLong(roundDecoded, "RedTeamPlayerId") == host, "RedTeamPlayerId 应为红队房主: " + roundDecoded);
    check(asLong(roundDecoded, "BlueTeamPlayerId") == guest, "BlueTeamPlayerId 应为蓝队成员: " + roundDecoded);
    verifyNonZeroOppositeVectors(roundDecoded);
  }

  private static void verifyRejectedInWaitingState(
      Database db, P12WaveStateDao dao, int host, int guest) {
    Map<String, Object> waitCountdown = sendDirect(dao, host, "Host5101", PvpMatchService.OP_COUNTDOWN_END);
    check(Integer.valueOf(1).equals(waitCountdown.get("Result")), "WAITING 态 CountdownEnd 应返回 Result=1");
    check(Boolean.TRUE.equals(waitCountdown.get("zenith.suppressUnresolvedReply")),
        "WAITING 态 CountdownEnd 应抑制无 Result 回包");
    check(sendOnline(db, host, "Host5101", PvpMatchService.OP_COUNTDOWN_END).isEmpty(),
        "WAITING 态在线 CountdownEnd 不得下发 AllCountdownEnd");

    Map<String, Object> waitRound = sendDirect(dao, guest, "Guest5102", PvpMatchService.OP_TEAM_ROUND_START);
    check(Integer.valueOf(1).equals(waitRound.get("Result")), "WAITING 态 RoundStart 应返回 Result=1");
    check(sendOnline(db, guest, "Guest5102", PvpMatchService.OP_TEAM_ROUND_START).isEmpty(),
        "WAITING 态在线 RoundStart 不得下发 TeamBattleRoundStart");

    Map<String, Object> unreadyStart = sendDirect(dao, host, "Host5101", PvpMatchService.OP_START_PVP);
    check(Integer.valueOf(1).equals(unreadyStart.get("Result")), "对手未准备时 StartPvp 必须被拒绝");
  }

  private static void verifyCountdownSequence(
      Database db, P12WaveStateDao dao, int room, int host, int guest) {
    List<Packet> guestFirst = sendOnline(db, guest, "Guest5102", PvpMatchService.OP_COUNTDOWN_END);
    check(guestFirst.isEmpty(), "仅一人完成倒计时时在线模式不应提前下发 AllCountdownEnd");
    check(!PvpMatchService.isCountdownCompleted(dao, room), "仅一人完成时房间不应进入全员完成态");

    // 同一成员重复发送 CountdownEnd 幂等不报错且不重复计数
    PvpMatchService.CountdownResult dupCountdown = PvpMatchService.completeCountdown(dao, guest);
    check(dupCountdown.accepted() && !dupCountdown.allCompleted()
            && dupCountdown.completedCount() == 1 && dupCountdown.activeCount() == 2,
        "重复 CountdownEnd 必须幂等且不重复计数: " + dupCountdown);

    List<Packet> hostFinish = sendOnline(db, host, "Host5101", PvpMatchService.OP_COUNTDOWN_END);
    check(hostFinish.size() == 1 && hostFinish.getFirst().opcode() == S2C_ALL_COUNTDOWN_END,
        "全员完成倒计时后应下发 AllCountdownEnd (0x24C5)");
    check(PvpMatchService.isCountdownCompleted(dao, room), "全员完成后房间应标记为倒计时完成态");
  }

  private static void verifyCountdownRecalculationOnDisconnectAndLeave(P12WaveStateDao dao) {
    // 场景 1：3 人房（红 2 蓝 1）倒计时期间掉线重算
    int roomA = PvpMatchService.createRoom(dao, 5201, "RedA", "TeamDc", "PARTY", "Arena02", 4, 3, false);
    check(roomA > 0, "3 人房创建失败");
    check(PvpMatchService.joinRoom(dao, roomA, 5202, "RedB", 1), "红队队友入房失败");
    check(PvpMatchService.joinRoom(dao, roomA, 5203, "BlueC", 2), "蓝队成员入房失败");
    sendDirect(dao, 5202, "RedB", PvpMatchService.OP_READY);
    sendDirect(dao, 5203, "BlueC", PvpMatchService.OP_READY);
    check(PvpMatchService.startRoom(dao, 5201).started(), "3 人房开战失败");

    PvpMatchService.CountdownResult c1 = PvpMatchService.completeCountdown(dao, 5201);
    PvpMatchService.CountdownResult c2 = PvpMatchService.completeCountdown(dao, 5203);
    check(c1.accepted() && c2.accepted() && !c2.allCompleted() && c2.activeCount() == 3,
        "2/3 完成时不应提前结束倒计时: " + c2);
    PvpMatchService.onDisconnect(dao, 5202);
    check(PvpMatchService.isCountdownCompleted(dao, roomA),
        "未完成倒计时成员掉线后应自动重算并触发全员完成态");

    // 场景 2：3 人房倒计时期间主动退房重算
    int roomB = PvpMatchService.createRoom(dao, 5301, "RedX", "TeamLeave", "PARTY", "Arena03", 4, 3, false);
    check(roomB > 0, "退房重算房间创建失败");
    check(PvpMatchService.joinRoom(dao, roomB, 5302, "RedY", 1), "红队队友入房失败");
    check(PvpMatchService.joinRoom(dao, roomB, 5303, "BlueZ", 2), "蓝队成员入房失败");
    sendDirect(dao, 5302, "RedY", PvpMatchService.OP_READY);
    sendDirect(dao, 5303, "BlueZ", PvpMatchService.OP_READY);
    check(PvpMatchService.startRoom(dao, 5301).started(), "退房重算房间开战失败");

    check(!PvpMatchService.completeCountdown(dao, 5302).allCompleted(), "1/3 未完成");
    check(!PvpMatchService.completeCountdown(dao, 5303).allCompleted(), "2/3 未完成");
    PvpMatchService.leaveRoom(dao, 5301);
    check(PvpMatchService.isCountdownCompleted(dao, roomB),
        "房主退房后应移交房主并自动重算倒计时完成态");
  }

  private static void verifyRankedEnqueueDirectPlayingFlow(Database db, P12WaveStateDao dao) {
    int p1 = 5401;
    int p2 = 5402;
    var q1 = PvpMatchService.enqueue(dao, p1, "RankA", "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, p2, "RankB", "RANKED_1V1");
    check(!q1.matched() && q2.matched() && q2.roomSerial() > 0, "排位匹配应直接生成 PLAYING 房间");

    check(sendOnline(db, p2, "RankB", PvpMatchService.OP_COUNTDOWN_END).isEmpty(),
        "排位房首位倒计时完成不应提前下发 0x24C5");
    List<Packet> done = sendOnline(db, p1, "RankA", PvpMatchService.OP_COUNTDOWN_END);
    check(done.size() == 1 && done.getFirst().opcode() == S2C_ALL_COUNTDOWN_END,
        "排位房全员倒计时完成应下发 0x24C5");

    List<Packet> round = sendOnline(db, p1, "RankA", PvpMatchService.OP_TEAM_ROUND_START);
    check(round.size() == 1, "排位房 RequestTeamBattleRoundStart 应返回回包");
    Map<String, Object> decoded = decodeReply(PvpMatchService.OP_TEAM_ROUND_START, round.getFirst());
    check(asLong(decoded, "RedTeamPlayerId") == p1 && asLong(decoded, "BlueTeamPlayerId") == p2,
        "排位房红蓝队 ID 应匹配队列双方: " + decoded);
  }

  private static void verifyNonZeroOppositeVectors(Map<String, Object> decoded) {
    List<Float> redPos = asVec3(decoded, "RedTeamPosition");
    List<Float> bluePos = asVec3(decoded, "BlueTeamPosition");
    List<Float> redDir = asVec3(decoded, "RedTeamDirection");
    List<Float> blueDir = asVec3(decoded, "BlueTeamDirection");
    check(vecNormSq(redPos) > 0.0F && vecNormSq(bluePos) > 0.0F,
        "红蓝队出生坐标必须为非零向量: red=" + redPos + " blue=" + bluePos);
    check(!redPos.equals(bluePos), "红蓝队出生坐标不得重合: " + redPos);
    check(vecNormSq(redDir) > 0.0F && vecNormSq(blueDir) > 0.0F,
        "红蓝队朝向必须为非零向量: red=" + redDir + " blue=" + blueDir);
    check(redDir.get(0) * blueDir.get(0) < 0.0F,
        "红蓝队初始朝向应相对: red=" + redDir + " blue=" + blueDir);
  }

  private static Map<String, Object> sendDirect(
      P12WaveStateDao dao, int characterId, String account, int opcode) {
    Session session = new Session("direct-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, characterId, session, new Packet(opcode, EMPTY), overrides);
    return overrides;
  }

  private static List<Packet> sendOnline(
      Database db, int characterId, String account, int opcode) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("online-" + characterId, channel, null);
      session.characterId(characterId);
      session.account(account);
      List<Packet> replies = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, session, new Packet(opcode, EMPTY), replies::add),
          "未命中 P12WaveRouter 路由: 0x" + Integer.toHexString(opcode));
      P12WaveRouter.flushBatchEngine(db);
      return replies;
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Map<String, Object> decodeReply(int c2sOpcode, Packet reply) {
    var route = P12BinaryWireCodec.route(c2sOpcode);
    check(route != null && reply.opcode() == route.s2cOpcode(),
        "回包 opcode 不匹配: expected=" + (route == null ? -1 : route.s2cOpcode()) + " got=" + reply.opcode());
    return P12BinaryWireCodec.decodeReply(route, reply.body());
  }

  private static long asLong(Map<String, Object> map, String key) {
    Object val = map.get(key);
    check(val instanceof Number, "缺少数值字段 " + key + ": " + map);
    return ((Number) val).longValue();
  }

  @SuppressWarnings("unchecked")
  private static List<Float> asVec3(Map<String, Object> map, String key) {
    Object val = map.get(key);
    check(val instanceof List<?> list && list.size() == 3, "缺少 vec3f 字段 " + key + ": " + map);
    return (List<Float>) val;
  }

  private static float vecNormSq(List<Float> v) {
    return v.get(0) * v.get(0) + v.get(1) * v.get(1) + v.get(2) * v.get(2);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
