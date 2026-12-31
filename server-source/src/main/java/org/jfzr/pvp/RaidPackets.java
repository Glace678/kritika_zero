// 【模块职责】读团队副本请求，按原字宽与字段顺序写出列表、成员和阶段。
// 【上游与下游】RaidInstanceService 传入已选路的请求或数据库行，返回值或协议容器。
// 【不变量】不读写数据库，不改变公有 RaidWire 类型标识、日期单位和空列表表示。
// 【复核】覆盖建队、列表、邀请、就绪、成员、阶段与队长交接的现役线协议。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.RaidWire.DATETIME_TYPE_TAG16;
import static org.jfzr.pvp.RaidInstanceService.RaidWire.LOGOUT_TIME_TAG16;
import static org.jfzr.pvp.RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16;
import static org.jfzr.pvp.RaidInstanceService.RaidWire.RAID_LIST_ELEM_TYPE16;
import static org.jfzr.pvp.RaidInstanceService.RaidWire.REQUESTER_ELEM_TYPE16;
import static org.jfzr.pvp.RaidInstanceService.RaidWire.STAGE_INFO_VAL_TYPE16;
import static org.jfzr.pvp.RaidInstanceService.RaidWire.STAGE_STATE_ELEM_TYPE16;
import static org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe;
import static org.jfzr.pvp.RaidInstanceService.toDotNetTicks;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class RaidPackets {
  private RaidPackets() {}

  record CreateRaidReq(boolean valid, String title, String regionId, boolean isRecruit) {}
  record ListQueryReq(boolean valid, String regionId, int page, int raidSerial) {}
  record ReadyStateReq(boolean valid, boolean explicit, boolean ready) {}
  record EditRaidReq(boolean valid, String title, boolean isRecruit) {}
  record TargetPlayerReq(boolean valid, long oidPlayer, int raidSerial) {}
  record JoinAnswerReq(boolean valid, int raidSerial, long oidPlayer, int answerType) {}
  record SerialReq(boolean valid, int raidSerial) {}
  record LeaveReq(boolean valid, int raidSerial, boolean isDelay) {}

  static CreateRaidReq decodeCreateRaid(byte[] body) {
    if (body == null || body.length == 0) {
      return new CreateRaidReq(true, "", "", true);
    }
    PacketReader reader = new PacketReader(body);
    String title = readWideStringSafe(reader);
    if (title == null) {
      return new CreateRaidReq(false, "", "", true);
    }
    String regionId = "";
    boolean isRecruit = true;
    if (reader.remaining() > 0) {
      regionId = readWideStringSafe(reader);
      if (regionId == null) {
        return new CreateRaidReq(false, "", "", true);
      }
    }
    if (reader.remaining() > 0) {
      if (reader.remaining() != 1) {
        return new CreateRaidReq(false, "", "", true);
      }
      int flag = reader.u8();
      if (flag > 1) {
        return new CreateRaidReq(false, "", "", true);
      }
      isRecruit = flag == 1;
    }
    return new CreateRaidReq(true, title, regionId, isRecruit);
  }

  static ListQueryReq decodeRaidListQuery(byte[] body) {
    if (body == null || body.length == 0) {
      return new ListQueryReq(true, "", 1, 0);
    }
    PacketReader reader = new PacketReader(body);
    if (reader.remaining() == 4) {
      return new ListQueryReq(true, "", Math.max(1, (int) reader.u32()), 0);
    }
    String regionId = readWideStringSafe(reader);
    if (regionId == null) {
      return new ListQueryReq(false, "", 1, 0);
    }
    int page = 1;
    if (reader.remaining() == 4) {
      page = Math.max(1, (int) reader.u32());
    } else if (reader.remaining() != 0) {
      return new ListQueryReq(false, "", 1, 0);
    }
    return new ListQueryReq(true, regionId, page, 0);
  }

  static ListQueryReq decodeJoinListQuery(byte[] body) {
    if (body == null || body.length == 0) {
      return new ListQueryReq(true, "", 1, 0);
    }
    PacketReader reader = new PacketReader(body);
    if (reader.remaining() < 4) {
      return new ListQueryReq(false, "", 1, 0);
    }
    int raidSerial = Math.max(0, (int) reader.u32());
    if (reader.remaining() == 4) {
      return new ListQueryReq(true, "", Math.max(1, (int) reader.u32()), raidSerial);
    }
    String regionId = "";
    int page = 1;
    if (reader.remaining() > 0) {
      regionId = readWideStringSafe(reader);
      if (regionId == null) {
        return new ListQueryReq(false, "", 1, 0);
      }
    }
    if (reader.remaining() == 4) {
      page = Math.max(1, (int) reader.u32());
    } else if (reader.remaining() != 0) {
      return new ListQueryReq(false, "", 1, 0);
    }
    return new ListQueryReq(true, regionId, page, raidSerial);
  }

  static ReadyStateReq decodeReadyState(byte[] body) {
    if (body == null || body.length == 0) {
      return new ReadyStateReq(true, false, false);
    }
    PacketReader reader = new PacketReader(body);
    if (reader.remaining() == 1) {
      int raw = reader.u8();
      return raw <= 1 ? new ReadyStateReq(true, true, raw == 1) : new ReadyStateReq(false, false, false);
    }
    if (reader.remaining() == 4) {
      return new ReadyStateReq(true, true, reader.u32() != 0L);
    }
    return new ReadyStateReq(false, false, false);
  }

  static EditRaidReq decodeEditRaid(byte[] body) {
    if (body == null || body.length == 0) {
      return new EditRaidReq(false, "", false);
    }
    PacketReader reader = new PacketReader(body);
    String title = readWideStringSafe(reader);
    if (title == null || title.isBlank() || reader.remaining() != 1) {
      return new EditRaidReq(false, "", false);
    }
    int flag = reader.u8();
    return flag <= 1 ? new EditRaidReq(true, title, flag == 1) : new EditRaidReq(false, "", false);
  }

  static TargetPlayerReq decodeTargetPlayer(byte[] body) {
    if (body == null || (body.length != 8 && body.length != 12)) {
      return new TargetPlayerReq(false, 0L, 0);
    }
    PacketReader reader = new PacketReader(body);
    long oidPlayer = reader.u64();
    int raidSerial = reader.remaining() == 4 ? (int) reader.u32() : 0;
    return oidPlayer > 0L
        ? new TargetPlayerReq(true, oidPlayer, Math.max(0, raidSerial))
        : new TargetPlayerReq(false, 0L, 0);
  }

  static JoinAnswerReq decodeJoinAnswer(byte[] body) {
    if (body == null) {
      return new JoinAnswerReq(false, 0, 0L, 0);
    }
    if (body.length == 12) {
      PacketReader reader = new PacketReader(body);
      long oidPlayer = reader.u64();
      int answerType = (int) reader.u32();
      return oidPlayer > 0L && (answerType == 0 || answerType == 1)
          ? new JoinAnswerReq(true, 0, oidPlayer, answerType)
          : new JoinAnswerReq(false, 0, 0L, 0);
    }
    if (body.length != 16) {
      return new JoinAnswerReq(false, 0, 0L, 0);
    }
    PacketReader reader = new PacketReader(body);
    int raidSerial = (int) reader.u32();
    long oidPlayer = reader.u64();
    int answerType = (int) reader.u32();
    return raidSerial > 0 && oidPlayer > 0L && (answerType == 0 || answerType == 1)
        ? new JoinAnswerReq(true, raidSerial, oidPlayer, answerType)
        : new JoinAnswerReq(false, 0, 0L, 0);
  }

  static SerialReq decodeOptionalSerial(byte[] body) {
    if (body == null || body.length == 0) {
      return new SerialReq(true, 0);
    }
    if (body.length != 4) {
      return new SerialReq(false, 0);
    }
    int serial = (int) new PacketReader(body).u32();
    return serial > 0 ? new SerialReq(true, serial) : new SerialReq(false, 0);
  }

  static SerialReq decodeRequiredSerial(byte[] body) {
    if (body == null || body.length != 4) {
      return new SerialReq(false, 0);
    }
    int serial = (int) new PacketReader(body).u32();
    return serial > 0 ? new SerialReq(true, serial) : new SerialReq(false, 0);
  }

  static LeaveReq decodeLeave(byte[] body) {
    if (body == null || body.length == 0) {
      return new LeaveReq(true, 0, false);
    }
    PacketReader reader = new PacketReader(body);
    if (body.length == 1) {
      int d = reader.u8();
      return d <= 1 ? new LeaveReq(true, 0, d == 1) : new LeaveReq(false, 0, false);
    }
    if (body.length == 4) {
      int serial = (int) reader.u32();
      return serial > 0 ? new LeaveReq(true, serial, false) : new LeaveReq(false, 0, false);
    }
    if (body.length == 5) {
      int serial = (int) reader.u32();
      int d = reader.u8();
      return serial > 0 && d <= 1 ? new LeaveReq(true, serial, d == 1) : new LeaveReq(false, 0, false);
    }
    return new LeaveReq(false, 0, false);
  }

  static int raidStateCode(String state) {
    if (state == null) {
      return 0;
    }
    return switch (state) {
      case "IN_PROGRESS" -> 1;
      case "CLEARED" -> 2;
      case "FAILED" -> 3;
      case "DISBANDED" -> 4;
      default -> 0;
    };
  }

  static ContainerPayload encodeRaidListInfo(List<RaidInstanceStore.RaidDetail> raids) {
    List<byte[]> items = new ArrayList<>(raids.size());
    for (RaidInstanceStore.RaidDetail r : raids) {
      PacketWriter w = new PacketWriter();
      w.u32(r.raidSerial())
          .bytes(RoleListBuilder.wstr(r.title()))
          .bytes(RoleListBuilder.wstr(r.regionId()))
          .u64(r.leaderAccountId())
          .u32(raidStateCode(r.state()))
          .u32(r.currentPhase())
          .u32(r.maxPhases())
          .u32(r.memberCount())
          .u8(r.isRecruit() ? 1 : 0);
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, RAID_LIST_ELEM_TYPE16);
  }

  static ContainerPayload encodeMembers(List<RaidInstanceStore.MemberRow> members) {
    List<byte[]> items = new ArrayList<>(members.size());
    for (RaidInstanceStore.MemberRow m : members) {
      PacketWriter w = new PacketWriter();
      w.u64(m.accountId())
          .u64(m.characterId())
          .bytes(RoleListBuilder.wstr(m.playerName()))
          .u32(m.wireMemberState())
          .u16(LOGOUT_TIME_TAG16)
          .u16(DATETIME_TYPE_TAG16)
          .u64(toDotNetTicks(m.logoutTimeMs()))
          .u32(m.classType())
          .u32(m.level())
          .u64(Math.max(0L, m.villageDps()))
          .u8(m.inWaitingVillage() ? 1 : 0)
          .u8(0)
          .u32(m.partyIndex())
          .u32(Math.max(0, m.overPower()))
          .u8(0);
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, MEMBER_ELEM_TYPE16);
  }

  static ContainerPayload encodeRequesters(List<RaidInstanceStore.RequesterRow> requesters) {
    List<byte[]> items = new ArrayList<>(requesters.size());
    for (RaidInstanceStore.RequesterRow r : requesters) {
      PacketWriter w = new PacketWriter();
      w.bytes(RoleListBuilder.wstr(r.playerName()))
          .u64(r.characterId())
          .u64(r.accountId())
          .u32(r.classType())
          .u32(r.level())
          .u64(0L)
          .u8(0)
          .u32(0)
          .bytes(RoleListBuilder.wstr(r.regionId()))
          .u32(1);
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, REQUESTER_ELEM_TYPE16);
  }

  static ContainerPayload encodeStageStates(
      int raidSerial, int currentPhase, int maxPhases, int progressPoint) {
    return encodeStageStates(raidSerial, currentPhase, maxPhases, progressPoint, "IN_PROGRESS", List.of());
  }

  static ContainerPayload encodeStageStates(
      int raidSerial, int currentPhase, int maxPhases, int progressPoint,
      String raidState, List<RaidInstanceStore.StageStateRecord> stageRows) {
    int phases = Math.max(0, maxPhases);
    Map<Integer, RaidInstanceStore.StageStateRecord> byPhase = indexStageRows(stageRows);
    List<byte[]> items = new ArrayList<>(phases);
    for (int stage = 1; stage <= phases; stage++) {
      RaidInstanceStore.StageStateRecord row = byPhase.get(stage);
      int state = resolveStageWireState(stage, currentPhase, raidState, row);
      int progress = resolveStageProgress(stage, currentPhase, progressPoint, row);
      PacketWriter w = new PacketWriter();
      w.u32(raidSerial).u32(stage).u32(state).u32(progress);
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, STAGE_STATE_ELEM_TYPE16);
  }

  static ContainerPayload encodeStageInfosMap(int currentPhase, int maxPhases, int progressPoint) {
    return encodeStageInfosMap(currentPhase, maxPhases, progressPoint, "IN_PROGRESS", List.of());
  }

  static ContainerPayload encodeStageInfosMap(
      int currentPhase, int maxPhases, int progressPoint,
      String raidState, List<RaidInstanceStore.StageStateRecord> stageRows) {
    int phases = Math.max(0, maxPhases);
    Map<Integer, RaidInstanceStore.StageStateRecord> byPhase = indexStageRows(stageRows);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(phases);
    for (int stage = 1; stage <= phases; stage++) {
      RaidInstanceStore.StageStateRecord row = byPhase.get(stage);
      int state = resolveStageWireState(stage, currentPhase, raidState, row);
      int progress = resolveStageProgress(stage, currentPhase, progressPoint, row);
      byte[] key = new PacketWriter().u32(stage).toByteArray();
      byte[] val = new PacketWriter().u32(state).u32(progress).toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries, 0, STAGE_INFO_VAL_TYPE16);
  }

  private static Map<Integer, RaidInstanceStore.StageStateRecord> indexStageRows(
      List<RaidInstanceStore.StageStateRecord> stageRows) {
    if (stageRows == null || stageRows.isEmpty()) {
      return Map.of();
    }
    Map<Integer, RaidInstanceStore.StageStateRecord> byPhase = new LinkedHashMap<>();
    for (RaidInstanceStore.StageStateRecord row : stageRows) {
      if (row != null && row.phaseNumber() > 0) {
        byPhase.put(row.phaseNumber(), row);
      }
    }
    return byPhase;
  }

  private static int resolveStageWireState(
      int stage, int currentPhase, String raidState, RaidInstanceStore.StageStateRecord row) {
    boolean cleared = "CLEARED".equals(raidState);
    if (row != null) {
      return cleared ? Math.max(2, row.stageState()) : row.stageState();
    }
    if (stage < currentPhase) {
      return 2;
    }
    if (stage == currentPhase && currentPhase > 0) {
      return cleared ? 2 : 1;
    }
    return 0;
  }

  private static int resolveStageProgress(
      int stage, int currentPhase, int progressPoint, RaidInstanceStore.StageStateRecord row) {
    if (row != null) {
      return Math.max(0, row.progressPoint());
    }
    return stage <= currentPhase ? Math.max(0, progressPoint) : 0;
  }
}
