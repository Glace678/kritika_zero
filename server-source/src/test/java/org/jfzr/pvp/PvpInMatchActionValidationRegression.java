/* 【模块职责】验证 OP_CREATE_PVP_ITEM(0x0B5B) 与 OP_SLOW_DESTROY(0xA928) 的 PLAYING 参战态校验及未知路由 fail-closed。
 * 【上游入口与下游输出】通过 PvpMatchService.handlePacket 与 PvpPacketHandler.handle 驱动临时 SQLite 库，校验 Result 返回码。
 * 【线程模型与不变量】单线程隔离临时库；场外/WAITING/观战/SETTLED/非法倍率均返回 Result=1，仅 PLAYING 参战者合法请求返回 Result=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 PvpPacketHandler 对局内动作路由或兜底回包后必须运行本回归。
 */
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpInMatchActionValidationRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpInMatchActionValidationRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-in-match-action-");
    Path dbPath = dir.resolve("pvp_in_match_action.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyUnmatchedFallbackFailClosed(dao);
      verifyPlayingParticipantValidation(dao);
      verifySlowDestroyRatioValidation(dao);
    } finally {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "PASS: PvpInMatchActionValidationRegression (0x0B5B/0xA928 PLAYING guards, ratio checks, fail-closed)");
  }

  private static void verifyUnmatchedFallbackFailClosed(P12WaveStateDao dao) {
    Session session = makeSession(7001, "UnknownOp7001");
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpPacketHandler.handle(dao, 7001, session, new Packet(0xFFFF, EMPTY), overrides);
    check(Integer.valueOf(1).equals(overrides.get("Result")),
        "未知 opcode 兜底必须 fail-closed 返回 Result=1: " + overrides);
  }

  private static void verifyPlayingParticipantValidation(P12WaveStateDao dao) {
    int host = 7101;
    int guest = 7102;
    int spectator = 7103;
    int outsider = 7104;

    // 1. 缺表/空库与非法 characterId 均返回 Result=1
    assertBothRejected(dao, 0, "InvalidZero", "characterId=0 必须被拒绝");
    assertBothRejected(dao, -1, "InvalidNeg", "characterId<0 必须被拒绝");
    assertBothRejected(dao, outsider, "Outsider7104", "场外角色必须被拒绝");

    // 2. WAITING 态房主、客人、观战者均返回 Result=1
    int room = PvpMatchService.createRoom(
        dao, host, "Host7101", "ActionGuard", "1V1", "Arena01", 2, 3, false);
    check(room > 0, "测试房间创建失败");
    check(PvpMatchService.joinRoom(dao, room, guest, "Guest7102", 2), "参战者入房失败");
    joinAsSpectator(dao, room, spectator, "Spec7103");

    assertBothRejected(dao, host, "Host7101", "WAITING 态房主必须被拒绝");
    assertBothRejected(dao, guest, "Guest7102", "WAITING 态参战者必须被拒绝");
    assertBothRejected(dao, spectator, "Spec7103", "WAITING 态观战者必须被拒绝");
    assertBothRejected(dao, outsider, "Outsider7104", "WAITING 阶段场外角色必须被拒绝");

    // 3. 开战进入 PLAYING 态：参战者(list_type=0) 返回 Result=0，观战者(list_type=1)与场外角色仍返回 Result=1
    send(dao, guest, "Guest7102", PvpMatchService.OP_READY, EMPTY);
    check(PvpMatchService.startRoom(dao, host).started(), "开战进入 PLAYING 态失败");

    assertBothAccepted(dao, host, "Host7101", "PLAYING 态红队参战者应放行");
    assertBothAccepted(dao, guest, "Guest7102", "PLAYING 态蓝队参战者应放行");
    assertBothRejected(dao, spectator, "Spec7103", "PLAYING 态观战者(list_type=1)必须被拒绝");
    assertBothRejected(dao, outsider, "Outsider7104", "PLAYING 阶段场外角色必须被拒绝");

    // 4. 结算进入 SETTLED 态后，原参战者再次发送必须被拒绝
    Map<String, Object> forfeit = send(dao, guest, "Guest7102", PvpMatchService.OP_GIVE_UP, EMPTY);
    check(Integer.valueOf(0).equals(forfeit.get("Result")), "认输结算失败: " + forfeit);
    assertBothRejected(dao, host, "Host7101", "SETTLED 态原房主必须被拒绝");
    assertBothRejected(dao, guest, "Guest7102", "SETTLED 态原参战者必须被拒绝");
  }

  private static void verifySlowDestroyRatioValidation(P12WaveStateDao dao) {
    int host = 7201;
    int guest = 7202;
    int room = PvpMatchService.createRoom(
        dao, host, "Host7201", "SlowDestroyGuard", "1V1", "Arena01", 2, 3, false);
    check(room > 0, "倍率测试房间创建失败");
    check(PvpMatchService.joinRoom(dao, room, guest, "Guest7202", 2), "倍率测试蓝队入房失败");
    send(dao, guest, "Guest7202", PvpMatchService.OP_READY, EMPTY);
    check(PvpMatchService.startRoom(dao, host).started(), "倍率测试开战失败");

    // 合法空包与合理范围浮点倍率 -> Result=0
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, EMPTY, 0, "空包应放行");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(0.0F), 0, "0.0f 应放行");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(0.5F), 0, "0.5f 应放行");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(1.0F), 0, "1.0f 应放行");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(10.0F), 0, "上限 10.0f 应放行");

    // 非法浮点倍率与截断包 -> Result=1
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(Float.NaN), 1, "NaN 必须拒绝");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(Float.POSITIVE_INFINITY), 1,
        "+Infinity 必须拒绝");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(Float.NEGATIVE_INFINITY), 1,
        "-Infinity 必须拒绝");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(-0.01F), 1, "负倍率必须拒绝");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, encodeFloat(10.01F), 1, "超上限倍率必须拒绝");
    checkResult(dao, host, "Host7201", PvpMatchService.OP_SLOW_DESTROY, new byte[] {1, 2}, 1, "截断浮点包必须拒绝");
  }

  private static void joinAsSpectator(
      P12WaveStateDao dao, int room, int spectatorId, String account) {
    byte[] watchJoin = new PacketWriter()
        .u32(room).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
    Map<String, Object> res = send(dao, spectatorId, account, PvpMatchService.OP_JOIN_ROOM, watchJoin);
    check("OK".equals(res.get("Result")), "观战者入房失败: " + res);
  }

  private static void assertBothRejected(
      P12WaveStateDao dao, int characterId, String account, String reason) {
    checkResult(dao, characterId, account, PvpMatchService.OP_CREATE_PVP_ITEM, EMPTY, 1,
        "0x0B5B " + reason);
    checkResult(dao, characterId, account, PvpMatchService.OP_SLOW_DESTROY, encodeFloat(0.5F), 1,
        "0xA928 " + reason);
  }

  private static void assertBothAccepted(
      P12WaveStateDao dao, int characterId, String account, String reason) {
    checkResult(dao, characterId, account, PvpMatchService.OP_CREATE_PVP_ITEM, EMPTY, 0,
        "0x0B5B " + reason);
    checkResult(dao, characterId, account, PvpMatchService.OP_SLOW_DESTROY, encodeFloat(0.5F), 0,
        "0xA928 " + reason);
  }

  private static void checkResult(
      P12WaveStateDao dao, int characterId, String account, int opcode, byte[] body,
      int expectedResult, String message) {
    Map<String, Object> overrides = send(dao, characterId, account, opcode, body);
    check(Integer.valueOf(expectedResult).equals(overrides.get("Result")),
        message + " (expected=" + expectedResult + ", got=" + overrides + ")");
  }

  private static Map<String, Object> send(
      P12WaveStateDao dao, int characterId, String account, int opcode, byte[] body) {
    Session session = makeSession(characterId, account);
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, characterId, session, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("test-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static byte[] encodeFloat(float value) {
    int bits = Float.floatToRawIntBits(value);
    return new PacketWriter().u32(Integer.toUnsignedLong(bits)).toByteArray();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
