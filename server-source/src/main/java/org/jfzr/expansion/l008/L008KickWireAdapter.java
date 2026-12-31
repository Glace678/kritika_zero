// 【模块职责】实现团本踢人双轨 Opcode 编解码适配与事务外广播门面，所有事务态校验与落库统一委派至 L008AntiKickPolicyEngine。
// 【上游入口与下游输出】L008RaidExpansionModule 派发 0x7227/0x7CF9/0x4701/0x97F0/0x723E；委派 L008AntiKickPolicyEngine 并经 L008RaidS2cBroadcaster 广播。
// 【线程模型与不变量】本类不含独立踢人/投票写库逻辑；严格校验 12 字节投票载荷与 u64 范围，杜绝 2 人秒踢与单字节错位误踢。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更解码或回包轨道后运行 L008KickOpcodeAndBroadcastTest 与 L008AntiKickAndVoteGuardTest。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008AntiKickPolicyEngine.KickPolicyOutcome;
import org.jfzr.expansion.l008.L008KickVoteStore.KickVoteRow;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

public final class L008KickWireAdapter {
  public static final int OP_STD_KICK_MEMBER = 0x7227;
  public static final int OP_STD_ANSWER_KICK = 0x7CF9;
  public static final int OP_LEGACY_KICK_MEMBER = RaidInstanceService.OP_KICK_MEMBER;
  public static final int OP_LEGACY_ANSWER_KICK = RaidInstanceService.OP_ANSWER_KICK;
  public static final int OP_CANCEL_KICK = RaidInstanceService.OP_CANCEL_KICK;

  public static final int S2C_STD_KICK_MEMBER = 0x609B;
  public static final int S2C_STD_ANSWER_KICK = 0x93A4;
  public static final int S2C_LEGACY_KICK_MEMBER = 0x322B;
  public static final int S2C_LEGACY_ANSWER_KICK = 0x16CA;
  public static final int S2C_LEGACY_CANCEL_KICK = 0x538C;

  public static final String ALLOW_LEGACY_1BYTE_PROP = "jfzr.l008.kick.allowLegacy1Byte";
  public static final String ERR_INVALID_PAYLOAD = "INVALID_PAYLOAD";

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_STD_KICK_MEMBER,
      OP_STD_ANSWER_KICK,
      OP_LEGACY_KICK_MEMBER,
      OP_LEGACY_ANSWER_KICK,
      OP_CANCEL_KICK);

  public record KickVotePayload(
      boolean valid, long oidPlayer, int voteResult, boolean approve, String errorCode) {
    static KickVotePayload invalid() {
      return new KickVotePayload(false, 0L, 0, false, ERR_INVALID_PAYLOAD);
    }
  }

  private record CancelOutcome(int targetId, List<Integer> notifyIds) {}

  private L008KickWireAdapter() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static boolean allowLegacy1Byte() {
    return Boolean.parseBoolean(System.getProperty(ALLOW_LEGACY_1BYTE_PROP, "false"));
  }

  public static KickVotePayload decodeKickVoteStrict(byte[] body) {
    return decodeKickVoteStrict(body, allowLegacy1Byte());
  }

  public static KickVotePayload decodeKickVoteStrict(byte[] body, boolean allowLegacy1Byte) {
    if (body == null || body.length == 0) {
      return KickVotePayload.invalid();
    }
    if (body.length >= 12) {
      PacketReader reader = new PacketReader(body);
      long oidPlayer = reader.u64();
      long rawVote = reader.u32();
      if (oidPlayer <= 0L || oidPlayer > Integer.MAX_VALUE || (rawVote != 0L && rawVote != 1L)) {
        return KickVotePayload.invalid();
      }
      int voteResult = (int) rawVote;
      return new KickVotePayload(true, oidPlayer, voteResult, voteResult == 1, "");
    }
    if (body.length == 1 && allowLegacy1Byte) {
      int raw = body[0] & 0xFF;
      if (raw != 0 && raw != 1) {
        return KickVotePayload.invalid();
      }
      return new KickVotePayload(true, 0L, raw, raw == 1, "");
    }
    return KickVotePayload.invalid();
  }

  public static Packet handlePacket(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySink) {
    if (dao == null || packet == null) {
      return null;
    }
    L008RaidS2cBroadcaster.bindDao(dao);
    if (session != null) {
      L008RaidS2cBroadcaster.registerSession(session);
    }
    int actorId = session == null ? 0 : session.characterId();
    int opcode = packet.opcode();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    Packet reply = switch (opcode) {
      case OP_STD_KICK_MEMBER, OP_LEGACY_KICK_MEMBER ->
          handleKickMember(dao, actorId, opcode, body);
      case OP_STD_ANSWER_KICK, OP_LEGACY_ANSWER_KICK ->
          handleAnswerKick(dao, actorId, opcode, body);
      case OP_CANCEL_KICK -> handleCancelKick(dao, actorId);
      default -> null;
    };
    if (replySink != null && reply != null) {
      replySink.accept(reply);
    }
    return reply;
  }

  private static Packet handleKickMember(
      P12WaveStateDao dao, int actorId, int c2sOpcode, byte[] body) {
    Consumer<Packet> noticeSink = pkt -> L008RaidS2cBroadcaster.deliverToMemberAsync(actorId, pkt);
    KickPolicyOutcome outcome = L008AntiKickPolicyEngine.executeKickInitiate(
        dao, actorId, body, noticeSink, System.currentTimeMillis());
    if (outcome.resultCode() != 0) {
      if (outcome.blockedNotice() == null) {
        L008RaidS2cBroadcaster.sendSystemMessageTo(actorId, outcome.resultCode(), "KICK_REJECTED");
      }
      return encodeKickReply(c2sOpcode, outcome.resultCode(), 0L);
    }
    if (!outcome.kicked()) {
      L008RaidS2cBroadcaster.broadcastSystemMessage(
          outcome.notifyIds(), 0, 0, "KICK_VOTE_STARTED:" + outcome.targetId());
    }
    return encodeKickReply(c2sOpcode, 0, outcome.targetId());
  }

  private static Packet handleAnswerKick(
      P12WaveStateDao dao, int voterId, int c2sOpcode, byte[] body) {
    KickVotePayload voteReq = decodeKickVoteStrict(body);
    if (voterId <= 0 || !voteReq.valid()) {
      L008RaidS2cBroadcaster.sendSystemMessageTo(voterId, 1, ERR_INVALID_PAYLOAD);
      return encodeAnswerKickReply(c2sOpcode, 1, 0, 0L);
    }
    Consumer<Packet> noticeSink = pkt -> L008RaidS2cBroadcaster.deliverToMemberAsync(voterId, pkt);
    KickPolicyOutcome outcome = L008AntiKickPolicyEngine.executeVoteAnswer(
        dao, voterId, body, noticeSink, System.currentTimeMillis());
    if (outcome.resultCode() != 0) {
      if (outcome.blockedNotice() == null) {
        L008RaidS2cBroadcaster.sendSystemMessageTo(voterId, outcome.resultCode(), "KICK_VOTE_REJECTED");
      }
      return encodeAnswerKickReply(c2sOpcode, outcome.resultCode(), 0, 0L);
    }
    if (!outcome.kicked()) {
      String tag = outcome.voteResult() == 2 ? "KICK_VOTE_FAILED:" : "KICK_VOTE_UPDATED:";
      L008RaidS2cBroadcaster.broadcastSystemMessage(
          outcome.notifyIds(), 0, 0, tag + outcome.targetId());
    }
    return encodeAnswerKickReply(c2sOpcode, 0, outcome.voteResult(), outcome.targetId());
  }

  private static Packet handleCancelKick(P12WaveStateDao dao, int actorId) {
    if (actorId <= 0) {
      return encodeCancelKickReply(1, 0L);
    }
    CancelOutcome outcome = dao.runAtomic(true, conn -> executeCancelKick(conn, actorId));
    if (outcome.targetId() <= 0) {
      L008RaidS2cBroadcaster.sendSystemMessageTo(actorId, 1, "KICK_CANCEL_REJECTED");
      return encodeCancelKickReply(1, 0L);
    }
    L008RaidS2cBroadcaster.broadcastSystemMessage(
        outcome.notifyIds(), 0, 0, "KICK_VOTE_CANCELED:" + outcome.targetId());
    return encodeCancelKickReply(0, outcome.targetId());
  }

  private static CancelOutcome executeCancelKick(Connection conn, int actorId) throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)
        || !PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      return new CancelOutcome(0, List.of());
    }
    int raidSerial = L008KickVoteStore.findActiveRaid(conn, actorId);
    if (raidSerial <= 0) {
      return new CancelOutcome(0, List.of());
    }
    int leaderId = L008KickVoteStore.loadLeaderId(conn, raidSerial);
    KickVoteRow vote = L008KickVoteStore.loadKickVote(conn, raidSerial);
    if (vote == null || (vote.initiatorId() != actorId && leaderId != actorId)) {
      return new CancelOutcome(0, List.of());
    }
    List<Integer> notifyIds = L008KickVoteStore.loadMemberIds(conn, raidSerial);
    L008KickVoteStore.deleteKickVote(conn, raidSerial);
    return new CancelOutcome(vote.targetId(), notifyIds);
  }

  public static Packet encodeKickReply(int c2sOpcode, int result, long oidPlayer) {
    if (c2sOpcode == OP_STD_KICK_MEMBER) {
      byte[] body = new PacketWriter().u32(result).u64(oidPlayer).toByteArray();
      return new Packet(S2C_STD_KICK_MEMBER, body);
    }
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", result);
    fields.put("OidPlayer", oidPlayer);
    return P12BinaryWireCodec.encodeS2c(S2C_LEGACY_KICK_MEMBER, fields);
  }

  public static Packet encodeAnswerKickReply(
      int c2sOpcode, int result, int voteResult, long oidPlayer) {
    if (c2sOpcode == OP_STD_ANSWER_KICK) {
      byte[] body = new PacketWriter().u32(result).u32(voteResult).u64(oidPlayer).toByteArray();
      return new Packet(S2C_STD_ANSWER_KICK, body);
    }
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", result);
    fields.put("VoteResult", voteResult);
    fields.put("OidPlayer", oidPlayer);
    return P12BinaryWireCodec.encodeS2c(S2C_LEGACY_ANSWER_KICK, fields);
  }

  public static Packet encodeCancelKickReply(int result, long oidPlayer) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", result);
    fields.put("OidPlayer", oidPlayer);
    return P12BinaryWireCodec.encodeS2c(S2C_LEGACY_CANCEL_KICK, fields);
  }
}
