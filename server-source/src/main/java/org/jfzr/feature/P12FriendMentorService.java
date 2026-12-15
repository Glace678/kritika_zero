/*
 * 【模块职责】区分角色好友与帐号挚友，保留师徒入口和既有跨模块字节读取方法。
 * 【上游入口与下游输出】P12SocialService 调用，0xD2A3 等转交 FriendRequests，0xE9B6 等走师徒流程。
 * 【线程模型与不变量】会话身份不用于猜测对方身份；好友写入走 DAO 的 WAL 事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改好友协议请同步核对 FriendRequests，运行 ZenithSocialRegression。
 */
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendRequests;
import org.jfzr.social.community.SocialBody;

/**
 * Wave 3 FriendSystem domain logic covering Friend, Blocking, BestFriend, Present, and Mentor
 * lifecycles (all 31 P12 FriendSystem routes).
 */
public final class P12FriendMentorService {
  public static final int OP_ADD_FRIEND = 0x0E4C;
  public static final int OP_DELETE_FRIEND = 0xD891;
  public static final int OP_CANCEL_ADD_FRIEND = 0xE61C;
  public static final int OP_ADD_BLOCKING = 0xF391;
  public static final int OP_CHANGE_BLOCKING = 0xD862;
  public static final int OP_DELETE_BLOCKING = 0x2A79;
  public static final int OP_CHANGE_MEMO = 0xE95A;
  public static final int OP_RESPONSE_ADD_FRIEND = 0xED55;
  public static final int OP_UPDATE_FRIEND_OPTION = 0x72DA;
  public static final int OP_SEND_PRESENT = 0xEDB6;
  public static final int OP_RECEIVE_PRESENT = 0xD10F;

  public static final int OP_ADD_BEST_FRIEND = 0xD2A3;
  public static final int OP_RESP_ADD_BEST_FRIEND = 0xA682;
  public static final int OP_CANCEL_BEST_FRIEND = 0x65EF;
  public static final int OP_UPDATE_BEST_MEMO = 0xC172;
  public static final int OP_SEND_BEST_PRESENT = 0x5CC9;
  public static final int OP_RECV_BEST_PRESENT = 0x4FB4;
  public static final int OP_BEST_STACK_INFO = 0x9BEC;
  public static final int OP_BEST_STACK_COMPLETE = 0x8344;
  public static final int OP_SEARCH_ACCOUNT = 0xD41F;

  public static final int OP_REGIST_MENTOR = 0xE9B6;
  public static final int OP_DELETE_MENTOR = 0x1190;
  public static final int OP_APPLY_MENTOR = 0x7663;
  public static final int OP_REPLY_MENTOR = 0xBF03;
  public static final int OP_BREAK_MENTOR = 0x1A76;
  public static final int OP_BREAK_MENTOR_AGREE = 0xA7D6;
  public static final int OP_MENTOR_BOARD_POST = 0x2D4D;
  public static final int OP_MENTOR_BOARD_REPLY = 0x97BE;
  public static final int OP_MENTOR_REGIST_LIST = 0xA2BE;
  public static final int OP_MENTOR_APPLY_LIST = 0xB2C2;
  public static final int OP_MENTOR_BOARD_LIST = 0xBF3E;

  private P12FriendMentorService() {}

  public static void handleFriendSystem(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!handleMentor(stateDao, characterId, clientSession, packet.opcode(), packet, overrides)) {
      try {
        Packet decoded = SocialBody.businessPacket(clientSession, packet);
        FriendRequests.apply(stateDao, characterId, clientSession, decoded, overrides);
      } catch (BusinessRejectionException rejected) {
        SocialBody.reject(packet, overrides);
      }
    }
  }

  private static boolean handleMentor(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    String actor = clientSession.account() == null ? "" : clientSession.account();
    long oid = Math.max(1L, characterId);
    if (opcode == OP_REGIST_MENTOR || opcode == OP_APPLY_MENTOR) {
      int level = stateDao.incrementProgressionLevel(characterId, "mentor_enrollments", actor, 1);
      overrides.put("OidRegist", oid);
      overrides.put("OidApply", oid + level);
      overrides.put("OidPlayer", oid);
      overrides.put("ClassType", 1);
      overrides.put("CharacterName", actor);
      return true;
    }
    if (opcode == OP_DELETE_MENTOR
        || opcode == OP_BREAK_MENTOR
        || opcode == OP_BREAK_MENTOR_AGREE
        || opcode == OP_REPLY_MENTOR) {
      stateDao.upsertProgressionState(characterId, "mentor_status", "UPDATED", 0);
      overrides.put("OidApply", oid);
      overrides.put("OidRegist", oid);
      overrides.put("RequestType", 1);
      return true;
    }
    if (opcode == OP_MENTOR_REGIST_LIST
        || opcode == OP_MENTOR_APPLY_LIST
        || opcode == OP_MENTOR_BOARD_LIST
        || opcode == OP_MENTOR_BOARD_POST
        || opcode == OP_MENTOR_BOARD_REPLY) {
      overrides.put("Page", 1);
      overrides.put("PageSize", 10);
      overrides.put("TotalPageCount", 1);
      if (opcode == OP_MENTOR_BOARD_POST || opcode == OP_MENTOR_BOARD_REPLY) {
        stateDao.incrementProgressionLevel(characterId, "mentor_board_posts", "POSTED", 1);
      }
      return true;
    }
    return false;
  }

  static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  static long readLongAt(byte[] body, int offset) {
    long lo = Integer.toUnsignedLong(readIntAt(body, offset));
    long hi = Integer.toUnsignedLong(readIntAt(body, offset + 4));
    return lo | (hi << 32);
  }

  static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }
}
