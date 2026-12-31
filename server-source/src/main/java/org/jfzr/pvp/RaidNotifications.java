// 【模块职责】用既有格式编码队伍、准备、投票、邀请、离开和阶段通知。
// 【上游与下游】由成员、战斗和邀请业务提供已确认的值；只返回 Packet。
// 【线程与不变量】不写库、不挑收件人、不根据默认值编造玩家。
// 【修改指南】改字段后以已有共享编码器和真实成员快照逐项比对。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.S2C_ANSWER_KICK_MEMBER;
import static org.jfzr.pvp.RaidInstanceService.S2C_CANCEL_KICK_MEMBER;
import static org.jfzr.pvp.RaidInstanceService.S2C_CHANGE_RAID_READY_STATE;
import static org.jfzr.pvp.RaidInstanceService.S2C_INVITE_JOIN_RAID_REQUESTER;
import static org.jfzr.pvp.RaidInstanceService.S2C_KICK_MEMBER;
import static org.jfzr.pvp.RaidInstanceService.S2C_LEAVE_RAID;
import static org.jfzr.pvp.RaidInstanceService.S2C_RAID_FAIL;
import static org.jfzr.pvp.RaidInstanceService.S2C_SET_RAID_INFO;
import static org.jfzr.pvp.RaidInstanceService.S2C_START_RAID;
import static org.jfzr.pvp.RaidInstanceService.S2C_UPDATE_ALL_RAID_STAGE_STATE;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

final class RaidNotifications {
  private RaidNotifications() {}

  static Packet encodeSetRaidInfo(RaidInstanceStore.RaidSnapshot snap) {
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(snap.regionId());
    SoloRaidDirector.RegionMetadata xmlMeta = SoloRaidDirector.resolveRegionMetadata(spec.regionId());
    int clearLimitSeconds = !xmlMeta.stageIds().isEmpty() ? xmlMeta.clearLimitSeconds() : spec.clearLimitSeconds();
    long clearLimitTicks = snap.createdAt() > 0L
        ? RaidInstanceService.toDotNetTicks(snap.createdAt() + clearLimitSeconds * 1000L) : 0L;
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Serial", snap.raidSerial());
    fields.put("LeaderOidAccount", snap.leaderAccountId());
    fields.put("Members", RaidPackets.encodeMembers(snap.members()));
    fields.put("Title", snap.title() == null ? "" : snap.title());
    fields.put("RaidState", RaidPackets.raidStateCode(snap.state()));
    fields.put("RegionId", snap.regionId() == null ? "" : snap.regionId());
    fields.put("WaitingVillageId", spec.waitingVillageId() == null ? "" : spec.waitingVillageId());
    fields.put("IsRecruit", snap.isRecruit());
    fields.put("StepNumber", snap.currentPhase());
    fields.put("ClearLimitTime", clearLimitTicks);
    fields.put("StageInfos", RaidPackets.encodeStageInfosMap(
        snap.currentPhase(), snap.maxPhases(), snap.progressPoint(), snap.state(), snap.stageStates()));
    fields.put("ProgressPoint", snap.progressPoint());
    return P12BinaryWireCodec.encodeS2c(S2C_SET_RAID_INFO, fields);
  }

  static Packet encodeChangeRaidReadyState(int actorCharId, boolean ready) {
    return P12BinaryWireCodec.encodeS2c(S2C_CHANGE_RAID_READY_STATE, Map.of(
        "Result", 0, "MemberState", ready ? 2 : 1, "OidPlayer", (long) actorCharId));
  }

  static Packet encodeStartRaid() {
    return P12BinaryWireCodec.encodeS2c(S2C_START_RAID, Map.of("Result", 0, "ClearLimitTime", 0L));
  }

  static Packet encodeLeaveRaid(
      int raidSerial, int leavingCharId, String account, long newLeaderAccountId,
      boolean isDelay, long logoutTime) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("RaidSerial", raidSerial);
    fields.put("OidPlayer", (long) leavingCharId);
    fields.put("AccountId", account == null ? "" : account);
    fields.put("ChangeLeaderOidAccount", newLeaderAccountId);
    fields.put("IsDelay", isDelay);
    fields.put("LogoutTime", RaidInstanceService.toDotNetTicks(logoutTime));
    return P12BinaryWireCodec.encodeS2c(S2C_LEAVE_RAID, fields);
  }

  static Packet encodeRaidFail() {
    return P12BinaryWireCodec.encodeS2c(S2C_RAID_FAIL, Map.of("IsSuccess", true));
  }

  static Packet encodeUpdateAllRaidStageState(long startTimeTicks, ContainerPayload stageList) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("ChangeStateStageList", stageList != null ? stageList : RaidPackets.encodeStageStates(0, 0, 0, 0));
    fields.put("StageStateStartTime", startTimeTicks);
    return P12BinaryWireCodec.encodeS2c(S2C_UPDATE_ALL_RAID_STAGE_STATE, fields);
  }

  static Packet encodeKickMember(int targetId) {
    return P12BinaryWireCodec.encodeS2c(S2C_KICK_MEMBER, Map.of(
        "Result", 0, "OidPlayer", (long) targetId));
  }

  static Packet encodeAnswerKick(int voteResult, int targetId) {
    return P12BinaryWireCodec.encodeS2c(S2C_ANSWER_KICK_MEMBER, Map.of(
        "Result", 0, "VoteResult", voteResult, "OidPlayer", (long) targetId));
  }

  static Packet encodeCancelKick(int targetId) {
    return P12BinaryWireCodec.encodeS2c(S2C_CANCEL_KICK_MEMBER, Map.of(
        "Result", 0, "OidPlayer", (long) targetId));
  }

  static Packet encodeUpdateAllRaidStageState(long now) {
    return P12BinaryWireCodec.encodeS2c(S2C_UPDATE_ALL_RAID_STAGE_STATE, Map.of("StageStateStartTime", now));
  }

  static Packet encodeInviteJoinRaidRequester(
      RaidInstanceStore.RaidSnapshot snap, int inviterCharId, long inviterAccountId,
      String inviterName, int classType, int level) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("RaidSerial", snap.raidSerial());
    fields.put("Result", 0);
    fields.put("ConditionResult", 0);
    fields.put("PlayerId", inviterName == null ? "" : inviterName);
    fields.put("OidPlayer", (long) inviterCharId);
    fields.put("OidAccount", inviterAccountId);
    fields.put("ClassType", classType);
    fields.put("Level", Math.max(1, level));
    fields.put("VillageDps", 0L);
    fields.put("IsOvercome", false);
    fields.put("OverPower", 0);
    fields.put("RegionId", snap.regionId() == null ? "" : snap.regionId());
    fields.put("CurrentStep", snap.currentPhase());
    return P12BinaryWireCodec.encodeS2c(S2C_INVITE_JOIN_RAID_REQUESTER, fields);
  }
}
