// 【模块职责】定义 PartySystem 17 条上行与 22 条下行 opcode、组队数据模型与原生二进制编解码辅助。
// 【上游入口与下游输出】PartyRuntimeService 与 PartyDungeonSync 共用本类常量、状态快照与编解码方法。
// 【线程模型与不变量】所有 record 均为不可变快照；可变成员状态仅由服务锁内修改后再发布快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】增改字段须核对 p12_wire_schemas.tsv 与 p12_s2c_catalog.tsv 的标签和顺序。

package org.jfzr.party;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L074_SocialSanitizationGuard;

/** Verified PartySystem opcodes, immutable snapshots, and wire encoders/decoders. */
public final class PartyModels {
  public static final int MAX_PARTY_SIZE = 4;
  public static final int MAX_WARP_GATE_ID_LENGTH = 64;
  public static final int MAX_TITLE_LENGTH = 64;
  public static final int MAX_REGION_LENGTH = 64;
  public static final int MAX_PASSWORD_LENGTH = 32;
  public static final int MAX_WSTRING_CHARS = 512;
  public static final int MAX_LIST_PER_PAGE = 20;
  public static final int MAX_INVITE_CANDIDATES = 100;
  public static final int MAX_LIST_FRAME_BYTES = 60_000;
  public static final long INVITE_TTL_NS = 60_000_000_000L;
  public static final long JOIN_REQUEST_TTL_NS = 60_000_000_000L;
  public static final long ENTER_WAITING_TTL_NS = 60_000_000_000L;
  public static final long RUN_MAX_IDLE_TTL_NS = 30L * 60_000_000_000L;
  public static final long STALE_RUN_TTL_NS = 5L * 60_000_000_000L;
  public static final int MAX_PENDING_JOINS_PER_CHAR = 5;
  public static final int MAX_PENDING_JOINS_PER_PARTY = 20;
  public static final int TAG_DATETIME_FIELD = 38047;
  public static final int TAG_DATETIME_TYPE = 30425;
  public static final int TAG_ARRAY_TYPE = 14652;
  public static final int TAG_PARTY_INFO_FIELD = 38743;
  public static final int TAG_PARTY_INFO_TYPE = 4027;
  public static final int TAG_PARTY_MEMBERS_FIELD = 45331;
  // Derived from Apple::PartyMemberInfo (distinct from TAG_PARTY_INFO_TYPE=4027).
  public static final int TAG_PARTY_MEMBER_TYPE = OpcodeHash.hash16("Apple::PartyMemberInfo");
  public static final int TAG_PARTY_LIST_FIELD = 58183;
  public static final int TAG_PLAYER_LIST_FIELD = 62305;
  // Derived from Apple::PlayerInfoForInvite (CHAT_PARTY_AOI_ROUTING.md, distinct from 4027).
  public static final int TAG_PLAYER_INFO_FOR_INVITE_TYPE =
      OpcodeHash.hash16("Apple::PlayerInfoForInvite");
  public static final int TAG_BUFFS_FIELD = 27106;

  // All 17 ToServer::PartySystem opcodes (ClientUplinkTable.java:554-621).
  public static final int OP_C2S_REQUEST_CREATE_PARTY = 0x082F;
  public static final int OP_C2S_CHANGE_ENTER_WAITING_STATE = 0x22E3;
  public static final int OP_C2S_INVITE = 0x327F;
  public static final int OP_C2S_REQUEST_MY_PARTY_INFO = 0x4063;
  public static final int OP_C2S_START_ENTER_WAITING = 0x4247;
  public static final int OP_C2S_ACCEPT = 0x4350;
  public static final int OP_C2S_REQUEST_CHANGE_PARTY_INFO = 0x6ED8;
  public static final int OP_C2S_REQUEST_JOIN_PARTY = 0x6FCB;
  public static final int OP_C2S_ACCEPT_JOIN_PARTY = 0x77D2;
  public static final int OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE = 0x8192;
  public static final int OP_C2S_KICK = 0x8674;
  public static final int OP_C2S_CHANGE_LEADER = 0x8712;
  public static final int OP_C2S_CANCEL_ENTER_WAITING = 0xA12B;
  public static final int OP_C2S_REQUEST_PARTY_INFO_LIST = 0xC01A;
  public static final int OP_C2S_REQUEST_PARTY_INFO = 0xC3A1;
  public static final int OP_C2S_STEP_IN_WARP_GATE = 0xEA01;
  public static final int OP_C2S_LEAVE = 0xF0B6;

  public static final Set<Integer> PARTY_C2S_OPCODES =
      Set.of(
          OP_C2S_REQUEST_CREATE_PARTY,
          OP_C2S_CHANGE_ENTER_WAITING_STATE,
          OP_C2S_INVITE,
          OP_C2S_REQUEST_MY_PARTY_INFO,
          OP_C2S_START_ENTER_WAITING,
          OP_C2S_ACCEPT,
          OP_C2S_REQUEST_CHANGE_PARTY_INFO,
          OP_C2S_REQUEST_JOIN_PARTY,
          OP_C2S_ACCEPT_JOIN_PARTY,
          OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE,
          OP_C2S_KICK,
          OP_C2S_CHANGE_LEADER,
          OP_C2S_CANCEL_ENTER_WAITING,
          OP_C2S_REQUEST_PARTY_INFO_LIST,
          OP_C2S_REQUEST_PARTY_INFO,
          OP_C2S_STEP_IN_WARP_GATE,
          OP_C2S_LEAVE);

  // FromServer::PartySystem opcodes (p12_s2c_catalog.tsv).
  public static final int OP_S2C_MEMBER_SYNC_POSITION = 0x05C5;
  public static final int OP_S2C_PARTY_INFO_LIST_RESULT = 0x1691;
  public static final int OP_S2C_ACCEPT = 0x16FD;
  public static final int OP_S2C_JOIN_PARTY_RESULT = 0x1C29;
  public static final int OP_S2C_SET_LEADER = 0x3DD6;
  public static final int OP_S2C_ACCEPT_JOIN_PARTY_RESULT = 0x519F;
  public static final int OP_S2C_MEMBER_CHANGE_VILLAGE = 0x56A4;
  public static final int OP_S2C_CHANGE_ENTER_WAITING_STATE = 0x6C94;
  public static final int OP_S2C_CREATE_PARTY_RESULT = 0x6E21;
  public static final int OP_S2C_CANCEL_ENTER_WAITING = 0x79B2;
  public static final int OP_S2C_STEP_IN_WARP_GATE = 0x7B67;
  public static final int OP_S2C_CHANGE_PARTY_INFO_RESULT = 0x8175;
  public static final int OP_S2C_ON_JOIN_PARTY = 0x860F;
  public static final int OP_S2C_PARTY_INFO_RESULT = 0x901F;
  public static final int OP_S2C_LEAVE = 0xA060;
  public static final int OP_S2C_CANCEL = 0xAD82;
  public static final int OP_S2C_START_ENTER_WAITING = 0xBF48;
  public static final int OP_S2C_ON_ACCEPT_JOIN_PARTY = 0xC167;
  public static final int OP_S2C_COMPLETE_ENTER_WAITING = 0xD68F;
  public static final int OP_S2C_INVITE = 0xE1DD;
  public static final int OP_S2C_ADD = 0xF224;
  public static final int OP_S2C_PLAYER_LIST_FOR_INVITE_RESULT = 0xFE29;

  public enum LootRule {
    FREE_FOR_ALL,
    ROUND_ROBIN,
    LEADER_MASTER,
    RANDOM
  }

  public enum Status {
    OK,
    NOT_IN_PARTY,
    ALREADY_IN_PARTY,
    PARTY_NOT_FOUND,
    PARTY_FULL,
    LEADER_ONLY,
    INVALID_TARGET,
    TARGET_OFFLINE,
    WRONG_PASSWORD,
    NOT_READY,
    NO_PENDING_INVITE,
    NO_PENDING_JOIN,
    INVALID_STATE
  }

  public record MemberProfile(
      String name,
      int classType,
      int level,
      long hp,
      long maxHp,
      int mp,
      int maxMp,
      long dps,
      int tierAttackPower,
      int overPower,
      int fatigue,
      int benefitType,
      boolean isOvercome) {}

  public record MemberSnapshot(
      int characterId,
      int actorSerial,
      String name,
      int classType,
      int level,
      long hp,
      long maxHp,
      int mp,
      int maxMp,
      String villageId,
      boolean ready,
      boolean inWarpGate,
      String warpGateId,
      long dps,
      int overPower,
      int fatigue,
      int tierAttackPower,
      int benefitType,
      boolean isOvercome) {
    public MemberSnapshot(
        int characterId,
        int actorSerial,
        String name,
        int classType,
        int level,
        long hp,
        long maxHp,
        int mp,
        int maxMp,
        String villageId,
        boolean ready,
        boolean inWarpGate,
        String warpGateId,
        long dps,
        int overPower,
        int fatigue) {
      this(
          characterId, actorSerial, name, classType, level, hp, maxHp, mp, maxMp,
          villageId, ready, inWarpGate, warpGateId, dps, overPower, fatigue, 0, 0, false);
    }
  }

  public record PartySnapshot(
      int partySerial,
      String roomCode,
      String title,
      String region,
      int stageHash,
      String stageId,
      int difficulty,
      int maxMemberCount,
      boolean hasPassword,
      boolean autoAccept,
      LootRule lootRule,
      int leaderCharId,
      String leaderName,
      boolean enterWaiting,
      int parallelMazeStep,
      List<MemberSnapshot> members,
      String benefitType) {
    public PartySnapshot(
        int partySerial,
        String roomCode,
        String title,
        String region,
        int stageHash,
        String stageId,
        int difficulty,
        int maxMemberCount,
        boolean hasPassword,
        boolean autoAccept,
        LootRule lootRule,
        int leaderCharId,
        String leaderName,
        boolean enterWaiting,
        int parallelMazeStep,
        List<MemberSnapshot> members) {
      this(
          partySerial, roomCode, title, region, stageHash, stageId, difficulty, maxMemberCount,
          hasPassword, autoAccept, lootRule, leaderCharId, leaderName, enterWaiting,
          parallelMazeStep, members, "");
    }
  }

  public record InviteRecord(int partySerial, int inviterCharId, String inviterName, String inviteeName,
      long createdAtNs) {}

  public record JoinRequestRecord(int partySerial, int requesterCharId, String requesterName,
      long createdAtNs) {}

  public record ActionResult(Status status, int code, String message, PartySnapshot party) {}

  public static boolean isValidWarpGateId(String warpGateId) {
    if (warpGateId == null || warpGateId.isEmpty() || warpGateId.length() > MAX_WARP_GATE_ID_LENGTH) {
      return false;
    }
    for (int i = 0; i < warpGateId.length(); i++) {
      char c = warpGateId.charAt(i);
      boolean allowed =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '_' || c == '-' || c == '.' || c == ':' || c == '/';
      if (!allowed) {
        return false;
      }
    }
    return true;
  }

  public static int clampListPerPage(int perPage) {
    return Math.max(1, Math.min(MAX_LIST_PER_PAGE, perPage));
  }

  public static boolean containsForbiddenControlChar(String text) {
    if (text == null) {
      return false;
    }
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      if (L074_SocialSanitizationGuard.isForbiddenCodePoint(cp, false)) {
        return true;
      }
      i += Character.charCount(cp);
    }
    return false;
  }

  public static String sanitizePartyText(String text, int maxLength) {
    if (text == null) {
      return "";
    }
    return L074_SocialSanitizationGuard.sanitizeSingleLineText(text, maxLength);
  }

  public static boolean isValidPartyText(String text, int maxLength) {
    if (text == null) {
      return true;
    }
    try {
      L074_SocialSanitizationGuard.sanitizeSingleLineText(text, maxLength);
      return true;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  public static boolean isValidPartyInfo(
      String title, String region, String password, int difficulty) {
    return difficulty >= 0
        && isValidPartyText(title, MAX_TITLE_LENGTH)
        && isValidPartyText(region, MAX_REGION_LENGTH)
        && isValidPartyText(password, MAX_PASSWORD_LENGTH);
  }

  public static String readWString(PacketReader r) {
    int count = r.u16();
    if (count == 0 || count > MAX_WSTRING_CHARS + 1 || r.remaining() < count * 2) {
      throw new IllegalArgumentException("Invalid UTF-16LE wstring length");
    }
    byte[] raw = r.bytes(count * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      throw new IllegalArgumentException("Unterminated UTF-16LE wstring");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  public static void writeWString(PacketWriter w, String text) {
    String safe = text == null ? "" : text;
    if (safe.length() > MAX_WSTRING_CHARS) {
      int end = MAX_WSTRING_CHARS;
      if (Character.isHighSurrogate(safe.charAt(end - 1))) {
        end--;
      }
      safe = safe.substring(0, end);
    }
    w.u16(safe.length() + 1);
    w.bytes(safe.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
  }

  public static void writeDateTime(PacketWriter w, long ticks) {
    w.u16(TAG_DATETIME_FIELD).u16(TAG_DATETIME_TYPE).u64(ticks);
  }

  public static Packet encodePartyResultWithBlock(int opcode, int result, String reason, long ticks) {
    PacketWriter w = new PacketWriter();
    w.u32(result);
    writeWString(w, reason);
    writeDateTime(w, ticks);
    return new Packet(opcode, w.toByteArray());
  }

  public static Packet encodeInvite(PartySnapshot p, MemberSnapshot inviter, String invitee, int result) {
    PacketWriter w = new PacketWriter();
    w.u32(result);
    writeWString(w, inviter.name());
    writeWString(w, invitee);
    writeWString(w, p.title());
    w.u32(inviter.benefitType()).u8(p.hasPassword() ? 1 : 0);
    writeWString(w, p.stageId());
    w.u32(p.difficulty()).u32(inviter.classType()).u32(inviter.tierAttackPower());
    w.u64(inviter.dps()).u32(inviter.overPower()).u32(inviter.fatigue()).u32(inviter.level());
    w.u8(inviter.isOvercome() ? 1 : 0);
    return new Packet(OP_S2C_INVITE, w.toByteArray());
  }

  public static Packet encodeAccept(int result, String inviter, String invitee) {
    PacketWriter w = new PacketWriter();
    w.u32(result);
    writeWString(w, inviter);
    writeWString(w, invitee);
    return new Packet(OP_S2C_ACCEPT, w.toByteArray());
  }

  public static Packet encodeCancel(String target) {
    PacketWriter w = new PacketWriter();
    writeWString(w, target);
    return new Packet(OP_S2C_CANCEL, w.toByteArray());
  }

  public static Packet encodeAdd(MemberSnapshot m) {
    PacketWriter w = new PacketWriter();
    w.u32(m.actorSerial());
    writeWString(w, m.name());
    w.u32(m.level()).u64(m.hp()).u64(m.maxHp()).u32(m.mp()).u32(m.maxMp());
    writeWString(w, m.villageId());
    w.u32(m.classType());
    w.u16(TAG_BUFFS_FIELD).u16(TAG_ARRAY_TYPE).u32(0);
    w.u32(m.benefitType()).u32(0).u32(0).u8(m.isOvercome() ? 1 : 0);
    w.u64(m.dps()).u32(m.overPower()).u32(m.fatigue());
    return new Packet(OP_S2C_ADD, w.toByteArray());
  }

  public static Packet encodeLeave(String member, int serial, String nextLeader, boolean kicked) {
    PacketWriter w = new PacketWriter();
    writeWString(w, member);
    w.u32(serial);
    writeWString(w, nextLeader);
    w.u8(kicked ? 1 : 0);
    return new Packet(OP_S2C_LEAVE, w.toByteArray());
  }
  public static Packet encodeSetLeader(String newLeader) {
    PacketWriter w = new PacketWriter();
    writeWString(w, newLeader);
    return new Packet(OP_S2C_SET_LEADER, w.toByteArray());
  }

  public static Packet encodeReadyState(int actorSerial, boolean ready) {
    PacketWriter w = new PacketWriter();
    w.u32(actorSerial).u8(ready ? 1 : 0);
    return new Packet(OP_S2C_CHANGE_ENTER_WAITING_STATE, w.toByteArray());
  }

  public static Packet encodeStepU32(int opcode, int parallelMazeStep) {
    return new Packet(opcode, new PacketWriter().u32(parallelMazeStep).toByteArray());
  }

  public static Packet encodeCancelWaiting() {
    return new Packet(OP_S2C_CANCEL_ENTER_WAITING, new byte[0]);
  }

  public static Packet encodeStepInWarpGate(String playerId, boolean stepIn, String warpGateId) {
    PacketWriter w = new PacketWriter();
    writeWString(w, playerId);
    w.u8(stepIn ? 1 : 0);
    writeWString(w, warpGateId);
    return new Packet(OP_S2C_STEP_IN_WARP_GATE, w.toByteArray());
  }

  public static Packet encodeIntResult(int opcode, int result) {
    return new Packet(opcode, new PacketWriter().u32(result).toByteArray());
  }

  public static Packet encodeOnJoinParty(MemberSnapshot m) {
    PacketWriter w = new PacketWriter();
    writeWString(w, m.name());
    w.u32(m.classType()).u32(m.level()).u64(m.dps()).u32(m.overPower()).u32(m.fatigue());
    w.u32(m.benefitType()).u8(m.isOvercome() ? 1 : 0);
    return new Packet(OP_S2C_ON_JOIN_PARTY, w.toByteArray());
  }

  public static Packet encodeOnAcceptJoinParty(String partyTitle, int result) {
    PacketWriter w = new PacketWriter();
    writeWString(w, partyTitle);
    w.u32(result);
    return new Packet(OP_S2C_ON_ACCEPT_JOIN_PARTY, w.toByteArray());
  }

  public static Packet encodePartyInfoResult(PartySnapshot p, boolean isMyParty) {
    PacketWriter w = new PacketWriter();
    w.u16(TAG_PARTY_INFO_FIELD).u16(TAG_PARTY_INFO_TYPE);
    writePartyInfoBody(w, p, isMyParty);
    return new Packet(OP_S2C_PARTY_INFO_RESULT, w.toByteArray());
  }

  private static void writePartyInfoBody(PacketWriter w, PartySnapshot p, boolean isMyParty) {
    w.u32(p == null ? 0 : p.partySerial());
    writeWString(w, p == null ? "" : p.title());
    writeWString(w, p == null ? "" : p.region());
    writeWString(w, p == null ? "" : p.stageId());
    writeWString(w, p == null ? "0" : Integer.toString(p.difficulty()));
    int count = p == null ? 0 : p.members().size();
    int maxCount = p == null ? MAX_PARTY_SIZE : p.maxMemberCount();
    w.u32(count).u32(maxCount).u8(isMyParty ? 1 : 0);
    w.u16(TAG_PARTY_MEMBERS_FIELD).u16(TAG_ARRAY_TYPE).u32(count);
    if (p != null) {
      for (int i = 0; i < count; i++) {
        writeMemberSummaryElement(w, i, p.members().get(i), p.leaderCharId());
      }
    }
    w.u8(p != null && p.hasPassword() ? 1 : 0);
    String benefit = p == null || p.benefitType() == null ? "" : p.benefitType();
    writeWString(w, benefit);
    w.u8(p != null && p.autoAccept() ? 1 : 0);
  }

  private static void writeMemberSummaryElement(
      PacketWriter w, int index, MemberSnapshot m, int leaderCharId) {
    w.u16(OpcodeHash.hash16("item_" + index)).u16(TAG_PARTY_MEMBER_TYPE);
    w.u32(m.actorSerial());
    writeWString(w, m.name());
    w.u32(m.classType()).u32(m.level());
    w.u64(m.hp()).u64(m.maxHp()).u32(m.mp()).u32(m.maxMp());
    w.u8(m.characterId() == leaderCharId ? 1 : 0);
    w.u8(m.ready() ? 1 : 0);
    writeWString(w, m.villageId());
  }

  public static Packet encodePartyInfoListResult(List<PartySnapshot> page, int totalCount,
      int viewerCharId) {
    List<PartySnapshot> safePage = page == null ? List.of() : page;
    List<byte[]> encodedItems = new ArrayList<>(safePage.size());
    int usedBytes = 12;
    for (int i = 0; i < safePage.size(); i++) {
      byte[] itemBytes = encodePartyListEntry(i, safePage.get(i), viewerCharId);
      if (usedBytes + itemBytes.length > MAX_LIST_FRAME_BYTES) {
        break;
      }
      encodedItems.add(itemBytes);
      usedBytes += itemBytes.length;
    }
    PacketWriter w = new PacketWriter();
    w.u16(TAG_PARTY_LIST_FIELD).u16(TAG_ARRAY_TYPE).u32(encodedItems.size());
    for (byte[] itemBytes : encodedItems) {
      w.bytes(itemBytes);
    }
    w.u32(totalCount);
    return new Packet(OP_S2C_PARTY_INFO_LIST_RESULT, w.toByteArray());
  }

  private static byte[] encodePartyListEntry(int index, PartySnapshot p, int viewerCharId) {
    boolean mine = p.members().stream().anyMatch(m -> m.characterId() == viewerCharId);
    PacketWriter item = new PacketWriter();
    item.u16(OpcodeHash.hash16("item_" + index)).u16(TAG_PARTY_INFO_TYPE);
    writePartyInfoBody(item, p, mine);
    return item.toByteArray();
  }

  public static Packet encodePlayerListForInviteResult(List<MemberSnapshot> candidates) {
    List<MemberSnapshot> safeCandidates = candidates == null ? List.of() : candidates;
    List<byte[]> encodedItems = new ArrayList<>(safeCandidates.size());
    int usedBytes = 8;
    for (int i = 0; i < safeCandidates.size(); i++) {
      byte[] itemBytes = encodeInviteCandidateEntry(i, safeCandidates.get(i));
      if (usedBytes + itemBytes.length > MAX_LIST_FRAME_BYTES) {
        break;
      }
      encodedItems.add(itemBytes);
      usedBytes += itemBytes.length;
    }
    PacketWriter w = new PacketWriter();
    w.u16(TAG_PLAYER_LIST_FIELD).u16(TAG_ARRAY_TYPE).u32(encodedItems.size());
    for (byte[] itemBytes : encodedItems) {
      w.bytes(itemBytes);
    }
    return new Packet(OP_S2C_PLAYER_LIST_FOR_INVITE_RESULT, w.toByteArray());
  }

  private static byte[] encodeInviteCandidateEntry(int index, MemberSnapshot m) {
    PacketWriter item = new PacketWriter();
    item.u16(OpcodeHash.hash16("item_" + index)).u16(TAG_PLAYER_INFO_FOR_INVITE_TYPE);
    writeWString(item, m.name());
    item.u32(m.classType()).u32(m.level());
    writeWString(item, m.villageId());
    return item.toByteArray();
  }

  public static Packet encodeMemberSyncPosition(String playerId, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    writeWString(w, playerId);
    w.f32(x).f32(y).f32(z);
    return new Packet(OP_S2C_MEMBER_SYNC_POSITION, w.toByteArray());
  }

  public static Packet encodeMemberChangeVillage(String playerId, String villageId) {
    PacketWriter w = new PacketWriter();
    writeWString(w, playerId);
    writeWString(w, villageId);
    return new Packet(OP_S2C_MEMBER_CHANGE_VILLAGE, w.toByteArray());
  }

  private PartyModels() {}
}
