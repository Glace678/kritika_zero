// 【模块职责】实现团本踢人双轨 Opcode 适配、严格 12 字节投票解码与事务外全员 S2C 广播。
// 【上游入口与下游输出】L008RaidExpansionModule 派发 0x7227/0x7CF9/0x4701/0x97F0/0x723E；经 P12WaveStateDao.runAtomic 落库并回调广播器。
// 【线程模型与不变量】所有 SQLite 写入走 runAtomic；事务提交后再执行网络回包与广播，杜绝单字节错位误踢。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更解码或回包轨道后运行 L008KickOpcodeAndBroadcastTest 与 PhaseEPvpRaidRegression。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008KickVoteStore.KickVoteRow;
import org.jfzr.expansion.l008.L008RaidStateReader.RaidFullSnapshot;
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

  private record KickStartOutcome(
      int raidSerial, int mode, int targetId, List<Integer> notifyIds, RaidFullSnapshot snapshot) {}

  private record AnswerOutcome(
      boolean ok, int voteResult, int targetId, List<Integer> notifyIds, RaidFullSnapshot snapshot) {}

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
      int voteResult = (int) reader.u32();
      if (oidPlayer <= 0L || (voteResult != 0 && voteResult != 1)) {
        return KickVotePayload.invalid();
      }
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
    int targetId = decodeTargetId(body);
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      L008RaidS2cBroadcaster.sendSystemMessageTo(actorId, 1, "KICK_REJECTED");
      return encodeKickReply(c2sOpcode, 1, 0L);
    }
    KickStartOutcome outcome = dao.runAtomic(true, conn -> executeKickStart(conn, actorId, targetId));
    if (outcome.mode() == 0) {
      L008RaidS2cBroadcaster.sendSystemMessageTo(actorId, 1, "KICK_REJECTED");
      return encodeKickReply(c2sOpcode, 1, 0L);
    }
    if (outcome.mode() == 1) {
      L008RaidS2cBroadcaster.broadcastSystemMessage(
          outcome.notifyIds(), 0, 0, "KICK_EXECUTED:" + targetId);
      L008RaidS2cBroadcaster.broadcastRaidInfo(outcome.snapshot(), 0);
    } else {
      L008RaidS2cBroadcaster.broadcastSystemMessage(
          outcome.notifyIds(), 0, 0, "KICK_VOTE_STARTED:" + targetId);
    }
    return encodeKickReply(c2sOpcode, 0, targetId);
  }

  private static KickStartOutcome executeKickStart(Connection conn, int actorId, int targetId)
      throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)) {
      return new KickStartOutcome(0, 0, 0, List.of(), null);
    }
    int raidSerial = L008KickVoteStore.findActiveRaid(conn, actorId);
    if (raidSerial <= 0 || !L008KickVoteStore.isMember(conn, raidSerial, targetId)) {
      return new KickStartOutcome(0, 0, 0, List.of(), null);
    }
    int leaderId = L008KickVoteStore.loadLeaderId(conn, raidSerial);
    String state = L008KickVoteStore.loadRaidState(conn, raidSerial);
    if (leaderId <= 0 || leaderId == targetId) {
      return new KickStartOutcome(0, 0, 0, List.of(), null);
    }
    List<Integer> membersBefore = L008KickVoteStore.loadMemberIds(conn, raidSerial);
    if ("RECRUITING".equals(state)) {
      return executeRecruitingKick(conn, raidSerial, actorId, leaderId, targetId, membersBefore);
    }
    if (!"IN_PROGRESS".equals(state)) {
      return new KickStartOutcome(0, 0, 0, List.of(), null);
    }
    return executeInProgressKick(conn, raidSerial, actorId, targetId, membersBefore);
  }

  private static KickStartOutcome executeRecruitingKick(
      Connection conn, int raidSerial, int actorId, int leaderId,
      int targetId, List<Integer> membersBefore) throws SQLException {
    if (leaderId != actorId) {
      return new KickStartOutcome(0, 0, 0, List.of(), null);
    }
    L008KickVoteStore.removeMember(conn, raidSerial, targetId);
    RaidFullSnapshot snap = L008RaidStateReader.loadSnapshot(conn, raidSerial);
    return new KickStartOutcome(raidSerial, 1, targetId, membersBefore, snap);
  }

  private static KickStartOutcome executeInProgressKick(
      Connection conn, int raidSerial, int actorId, int targetId, List<Integer> membersBefore)
      throws SQLException {
    L008KickVoteStore.ensureKickVoteTable(conn);
    long now = System.currentTimeMillis();
    KickVoteRow existing = L008KickVoteStore.loadKickVote(conn, raidSerial);
    if (existing != null && existing.expiresAt() > now) {
      return new KickStartOutcome(0, 0, 0, List.of(), null);
    }
    if (existing != null) {
      L008KickVoteStore.deleteKickVote(conn, raidSerial);
    }
    int eligibleVoters = Math.max(1, membersBefore.size() - 1);
    if (2 > eligibleVoters) {
      L008KickVoteStore.removeMember(conn, raidSerial, targetId);
      RaidFullSnapshot snap = L008RaidStateReader.loadSnapshot(conn, raidSerial);
      return new KickStartOutcome(raidSerial, 1, targetId, membersBefore, snap);
    }
    L008KickVoteStore.upsertKickVote(
        conn, raidSerial, actorId, targetId, String.valueOf(actorId), "",
        now, now + RaidInstanceService.KICK_VOTE_TTL_MS);
    return new KickStartOutcome(raidSerial, 2, targetId, membersBefore, null);
  }

  private static Packet handleAnswerKick(
      P12WaveStateDao dao, int voterId, int c2sOpcode, byte[] body) {
    KickVotePayload voteReq = decodeKickVoteStrict(body);
    if (voterId <= 0 || !voteReq.valid()) {
      L008RaidS2cBroadcaster.sendSystemMessageTo(voterId, 1, ERR_INVALID_PAYLOAD);
      return encodeAnswerKickReply(c2sOpcode, 1, 0, 0L);
    }
    AnswerOutcome outcome = dao.runAtomic(true, conn -> executeAnswerKick(conn, voterId, voteReq));
    if (!outcome.ok()) {
      L008RaidS2cBroadcaster.sendSystemMessageTo(voterId, 1, "KICK_VOTE_REJECTED");
      return encodeAnswerKickReply(c2sOpcode, 1, 0, 0L);
    }
    broadcastAnswerOutcome(outcome);
    return encodeAnswerKickReply(c2sOpcode, 0, outcome.voteResult(), outcome.targetId());
  }

  private static AnswerOutcome executeAnswerKick(
      Connection conn, int voterId, KickVotePayload voteReq) throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)
        || !PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      return new AnswerOutcome(false, 0, 0, List.of(), null);
    }
    int raidSerial = L008KickVoteStore.findActiveRaid(conn, voterId);
    KickVoteRow vote = raidSerial > 0 ? L008KickVoteStore.loadKickVote(conn, raidSerial) : null;
    if (vote == null) {
      return new AnswerOutcome(false, 0, 0, List.of(), null);
    }
    long now = System.currentTimeMillis();
    if (vote.expiresAt() <= now) {
      L008KickVoteStore.deleteKickVote(conn, raidSerial);
      return new AnswerOutcome(false, 0, 0, List.of(), null);
    }
    if (voterId == vote.targetId()
        || (voteReq.oidPlayer() > 0L && voteReq.oidPlayer() != vote.targetId())) {
      return new AnswerOutcome(false, 0, 0, List.of(), null);
    }
    return applyVoteRecord(conn, raidSerial, voterId, voteReq.approve(), vote);
  }

  private static AnswerOutcome applyVoteRecord(
      Connection conn, int raidSerial, int voterId, boolean approve, KickVoteRow vote)
      throws SQLException {
    Set<Integer> yes = parseVoterIds(vote.yesVoters());
    Set<Integer> no = parseVoterIds(vote.noVoters());
    if (yes.contains(voterId) || no.contains(voterId)) {
      return new AnswerOutcome(false, 0, 0, List.of(), null);
    }
    if (approve) {
      yes.add(voterId);
    } else {
      no.add(voterId);
    }
    List<Integer> membersBefore = L008KickVoteStore.loadMemberIds(conn, raidSerial);
    int eligible = Math.max(1, membersBefore.size() - 1);
    if (yes.size() * 2 > eligible) {
      L008KickVoteStore.removeMember(conn, raidSerial, vote.targetId());
      L008KickVoteStore.deleteKickVote(conn, raidSerial);
      RaidFullSnapshot snap = L008RaidStateReader.loadSnapshot(conn, raidSerial);
      return new AnswerOutcome(true, 1, vote.targetId(), membersBefore, snap);
    }
    if (no.size() * 2 >= eligible) {
      L008KickVoteStore.deleteKickVote(conn, raidSerial);
      return new AnswerOutcome(true, 2, vote.targetId(), membersBefore, null);
    }
    L008KickVoteStore.upsertKickVote(
        conn, raidSerial, vote.initiatorId(), vote.targetId(),
        joinVoterIds(yes), joinVoterIds(no), vote.startedAt(), vote.expiresAt());
    return new AnswerOutcome(true, 0, vote.targetId(), membersBefore, null);
  }

  private static void broadcastAnswerOutcome(AnswerOutcome outcome) {
    if (outcome.voteResult() == 1) {
      L008RaidS2cBroadcaster.broadcastSystemMessage(
          outcome.notifyIds(), 0, 0, "KICK_EXECUTED:" + outcome.targetId());
      L008RaidS2cBroadcaster.broadcastRaidInfo(outcome.snapshot(), 0);
      return;
    }
    String tag = outcome.voteResult() == 2 ? "KICK_VOTE_FAILED:" : "KICK_VOTE_UPDATED:";
    L008RaidS2cBroadcaster.broadcastSystemMessage(
        outcome.notifyIds(), 0, 0, tag + outcome.targetId());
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

  private static int decodeTargetId(byte[] body) {
    if (body == null) {
      return 0;
    }
    if (body.length >= 8) {
      long raw = new PacketReader(body).u64();
      return raw > 0L && raw <= Integer.MAX_VALUE ? (int) raw : 0;
    }
    if (body.length == 4) {
      long raw = new PacketReader(body).u32();
      return raw > 0L && raw <= Integer.MAX_VALUE ? (int) raw : 0;
    }
    return 0;
  }

  private static Set<Integer> parseVoterIds(String csv) {
    Set<Integer> ids = new LinkedHashSet<>();
    if (csv == null || csv.isBlank()) {
      return ids;
    }
    for (String token : csv.split(",")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        ids.add(Integer.parseInt(trimmed));
      }
    }
    return ids;
  }

  private static String joinVoterIds(Set<Integer> ids) {
    StringBuilder sb = new StringBuilder();
    for (int id : ids) {
      if (sb.length() > 0) {
        sb.append(',');
      }
      sb.append(id);
    }
    return sb.toString();
  }
}
