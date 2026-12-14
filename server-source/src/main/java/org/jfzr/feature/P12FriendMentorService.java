package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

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
    int opcode = packet.opcode();
    if (handleBestFriend(stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    if (handleMentor(stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    handleCoreFriendAndBlock(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static void handleCoreFriendAndBlock(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_UPDATE_FRIEND_OPTION && packet.bodyLength() >= 1) {
      boolean deny = (packet.body()[0] & 0xFF) != 0;
      stateDao.putPreference(characterId, "friend_apply_deny", Boolean.toString(deny));
      return;
    }
    if (opcode == OP_RESPONSE_ADD_FRIEND) {
      handleResponseAddFriend(stateDao, characterId, packet, overrides);
      return;
    }
    String targetName = tryReadWideStringAt(packet.body(), 0);
    if (targetName.isEmpty()) {
      return;
    }
    populateFriendIdentity(characterId, targetName, overrides);
    if (opcode == OP_ADD_FRIEND) {
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", "");
      return;
    }
    if (opcode == OP_ADD_BLOCKING) {
      String memo = tryReadWideStringAt(packet.body(), nextWideStringOffset(packet.body(), 0));
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, targetName, "BLOCKED", memo);
      return;
    }
    if (opcode == OP_CHANGE_BLOCKING) {
      int secondOff = nextWideStringOffset(packet.body(), 0);
      String changeType = tryReadWideStringAt(packet.body(), secondOff);
      int thirdOff = nextWideStringOffset(packet.body(), secondOff);
      String changeValue = tryReadWideStringAt(packet.body(), thirdOff);
      overrides.put("ChangeType", changeType);
      overrides.put("Memo", changeValue);
      stateDao.upsertFriendRelation(characterId, targetName, "BLOCKED", changeValue);
      return;
    }
    handleFriendMutationTail(stateDao, characterId, clientSession, opcode, packet, targetName, overrides);
  }

  private static void handleFriendMutationTail(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      String targetName,
      Map<String, Object> overrides) {
    String actor = clientSession.account() == null ? "" : clientSession.account();
    if (opcode == OP_DELETE_FRIEND || opcode == OP_DELETE_BLOCKING || opcode == OP_CANCEL_ADD_FRIEND) {
      stateDao.deleteFriendRelation(characterId, targetName);
      return;
    }
    if (opcode == OP_CHANGE_MEMO) {
      String memo = tryReadWideStringAt(packet.body(), nextWideStringOffset(packet.body(), 0));
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", memo);
      return;
    }
    if (opcode == OP_SEND_PRESENT || opcode == OP_RECEIVE_PRESENT) {
      stateDao.incrementEventProgress(characterId, "friend_presents", 1);
      overrides.put("SenderPlayerId", actor);
      overrides.put("ReceiverPlayerId", actor);
      overrides.put("CanSend", true);
    }
  }

  private static void handleResponseAddFriend(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body();
    int responseType = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    overrides.put("Type", responseType);
    String targetName = tryReadWideStringAt(body, 4);
    if (targetName.isEmpty()) {
      return;
    }
    populateFriendIdentity(characterId, targetName, overrides);
    if (responseType == 0) {
      stateDao.deleteFriendRelation(characterId, targetName);
    } else {
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", "");
    }
  }

  private static boolean handleBestFriend(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    String actor = clientSession.account() == null ? "" : clientSession.account();
    if (opcode == OP_RESP_ADD_BEST_FRIEND) {
      return handleResponseAddBestFriend(stateDao, characterId, actor, packet.body(), overrides);
    }
    if (opcode == OP_ADD_BEST_FRIEND
        || opcode == OP_CANCEL_BEST_FRIEND
        || opcode == OP_SEARCH_ACCOUNT) {
      byte[] body = packet.body();
      String target = tryReadWideStringAt(body, 0);
      String safeTarget = target.isEmpty() ? "BestAlly" : target;
      int oidOff = nextWideStringOffset(body, 0);
      long targetOid =
          opcode == OP_ADD_BEST_FRIEND && oidOff > 0 && oidOff + 8 <= body.length
              ? readLongAt(body, oidOff)
              : (safeTarget.hashCode() & 0x7FFFFFFFL);
      overrides.put("TargetAccountId", safeTarget);
      overrides.put("TargetOidAccount", targetOid);
      overrides.put("RequesterAccountId", actor);
      overrides.put("RequesterOidAccount", (long) Math.max(1, characterId));
      if (opcode == OP_CANCEL_BEST_FRIEND) {
        stateDao.deleteFriendRelation(characterId, safeTarget);
      } else if (opcode == OP_ADD_BEST_FRIEND) {
        stateDao.upsertFriendRelation(characterId, safeTarget, "BEST_FRIEND", "");
      }
      return true;
    }
    return handleBestFriendMemoAndPresents(stateDao, characterId, actor, opcode, packet, overrides);
  }

  private static boolean handleResponseAddBestFriend(
      P12WaveStateDao stateDao,
      int characterId,
      String actor,
      byte[] body,
      Map<String, Object> overrides) {
    int acceptType = body != null && body.length >= 4 ? readIntAt(body, 0) : 1;
    long targetOid = body != null && body.length >= 12 ? readLongAt(body, 4) : 0L;
    String target = tryReadWideStringAt(body, 12);
    String safeTarget = target.isEmpty() ? "BestAlly" : target;
    long resolvedOid = targetOid != 0L ? targetOid : (safeTarget.hashCode() & 0x7FFFFFFFL);
    overrides.put("AcceptType", acceptType);
    overrides.put("TargetAccountId", safeTarget);
    overrides.put("TargetOidAccount", resolvedOid);
    overrides.put("RequesterAccountId", actor);
    overrides.put("RequesterOidAccount", (long) Math.max(1, characterId));
    if (acceptType == 0) {
      stateDao.deleteFriendRelation(characterId, safeTarget);
    } else {
      stateDao.upsertFriendRelation(characterId, safeTarget, "BEST_FRIEND", "");
    }
    return true;
  }

  private static boolean handleBestFriendMemoAndPresents(
      P12WaveStateDao stateDao,
      int characterId,
      String actor,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_UPDATE_BEST_MEMO) {
      String target = tryReadWideStringAt(packet.body(), 0);
      String memo = tryReadWideStringAt(packet.body(), nextWideStringOffset(packet.body(), 0));
      String safeTarget = target.isEmpty() ? "BestAlly" : target;
      overrides.put("TargetAccountId", safeTarget);
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, safeTarget, "BEST_FRIEND", memo);
      return true;
    }
    if (opcode == OP_SEND_BEST_PRESENT || opcode == OP_RECV_BEST_PRESENT) {
      String target =
          opcode == OP_RECV_BEST_PRESENT ? tryReadWideStringAt(packet.body(), 0) : "";
      int gifts = stateDao.incrementEventProgress(characterId, "best_friend_gifts", 1);
      overrides.put("TargetAccountId", target.isEmpty() ? "BestAlly" : target);
      overrides.put("RequesterAccountId", actor);
      overrides.put("GiftCount", gifts);
      return true;
    }
    if (opcode == OP_BEST_STACK_INFO || opcode == OP_BEST_STACK_COMPLETE) {
      byte[] body = packet.body();
      String eventId = tryReadWideStringAt(body, 0);
      int countOff = nextWideStringOffset(body, 0);
      int requestedStack =
          opcode == OP_BEST_STACK_COMPLETE && countOff > 0 && countOff + 4 <= body.length
              ? readIntAt(body, countOff)
              : 0;
      String key = eventId.isEmpty() ? "best_friend_stack" : "best_friend_stack:" + eventId;
      int stackCount = stateDao.incrementEventProgress(characterId, key, 1);
      overrides.put("BestFriendStackCount", stackCount);
      overrides.put("RewardStackCount", requestedStack > 0 ? requestedStack : stackCount);
      return true;
    }
    return false;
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

  private static void populateFriendIdentity(
      int characterId, String targetName, Map<String, Object> overrides) {
    long stableId = targetName.hashCode() & 0x7FFFFFFFL;
    overrides.put("TargetPlayerId", targetName);
    overrides.put("CharacterName", targetName);
    overrides.put("ClassName", "Warrior");
    overrides.put("Level", 1L);
    overrides.put("OidFriend_Apply", stableId);
    overrides.put("OidFriend_Block", stableId);
    overrides.put("OidAccount", (long) Math.max(1, characterId));
    overrides.put("OnLine", true);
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
