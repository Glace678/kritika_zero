// 【模块职责】处理建团、开战、阶段更新与失败的协议分支。
// 【上游与下游】公开包路由交入已解析的角色身份；调用领域操作并写回原字段。
// 【线程与不变量】返回协议条件码与数据库结果一致；不将未开战写成成功。
// 【修改指南】改状态字段时，对照建团和阶段重放序列及回包。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.COND_INVALID_STATE;
import static org.jfzr.pvp.RaidInstanceService.OP_RAID_FAIL;
import static org.jfzr.pvp.RaidInstanceService.OP_START_RAID;
import static org.jfzr.pvp.RaidInstanceService.OP_UPDATE_STAGE_STATE;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.pvp.RaidInstanceService.StageStateSnapshot;
import org.jfzr.pvp.RaidInstanceService.StartRaidPolicy;

final class RaidLifecyclePackets {
  private RaidLifecyclePackets() {}

  static void handleCreateRaidOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, byte[] body,
      Map<String, Object> overrides) {
    RaidPackets.CreateRaidReq req = RaidPackets.decodeCreateRaid(body);
    if (!req.valid()) {
      putCreateRaidFailure(overrides, account, COND_INVALID_STATE, "Invalid raid request");
      return;
    }
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(req.regionId());
    SoloRaidDirector.RegionMetadata xmlMeta = SoloRaidDirector.resolveRegionMetadata(spec.regionId());
    int maxPhases = !xmlMeta.stageIds().isEmpty() ? xmlMeta.maxPhases() : spec.maxPhases();
    int clearLimitSeconds = !xmlMeta.stageIds().isEmpty() ? xmlMeta.clearLimitSeconds() : spec.clearLimitSeconds();
    RaidActionResult outcome = RaidFormation.createRaidWithPolicy(
        dao, characterId, accountId, account, req.title(), spec.regionId(), maxPhases,
        req.isRecruit(), EntryPolicy.STRICT);
    if (!outcome.success() || outcome.raidSerial() <= 0) {
      putCreateRaidFailure(overrides, account, outcome.conditionResult(), outcome.message());
      return;
    }
    int serial = outcome.raidSerial();
    RaidInstanceStore.RaidDetail[] detailHolder = new RaidInstanceStore.RaidDetail[1];
    List<RaidInstanceStore.MemberRow> members = dao.runAtomic(false, conn -> {
      detailHolder[0] = RaidInstanceStore.loadRaidDetail(conn, serial);
      return RaidInstanceStore.loadMembers(conn, serial);
    });
    RaidInstanceStore.RaidDetail detail = detailHolder[0];
    if (detail == null) {
      putCreateRaidFailure(overrides, account, COND_INVALID_STATE, "Failed to load raid detail");
      return;
    }
    overrides.put("Result", 0);
    overrides.put("ConditionResult", 0);
    overrides.put("Serial", detail.raidSerial());
    overrides.put("LeaderOidAccount", detail.leaderAccountId());
    overrides.put("Members", RaidPackets.encodeMembers(members));
    overrides.put("Title", detail.title());
    overrides.put("RaidState", RaidPackets.raidStateCode(detail.state()));
    overrides.put("RegionId", detail.regionId());
    overrides.put("WaitingVillageId", spec.waitingVillageId());
    overrides.put("IsRecruit", detail.isRecruit());
    overrides.put("StepNumber", (long) Math.max(1, detail.currentPhase()));
    overrides.put("ClearLimitTime", RaidInstanceService.toDotNetTicks(detail.createdAt() + clearLimitSeconds * 1000L));
    overrides.put("StageInfos", RaidPackets.encodeStageInfosMap(
        detail.currentPhase(), detail.maxPhases(), detail.progressPoint(), detail.state(), List.of()));
    overrides.put("ProgressPoint", (long) detail.progressPoint());
    overrides.put("AccountId", account);
    overrides.put("BlockReason", "");
    overrides.put("BlockExpiration", 0L);
  }

  private static void putCreateRaidFailure(
      Map<String, Object> overrides, String account, int conditionResult, String message) {
    overrides.put("Result", 1);
    overrides.put("ConditionResult", conditionResult);
    overrides.put("Serial", 0);
    overrides.put("LeaderOidAccount", 0L);
    overrides.put("Members", RaidPackets.encodeMembers(List.of()));
    overrides.put("Title", "");
    overrides.put("RaidState", 0);
    overrides.put("RegionId", "");
    overrides.put("WaitingVillageId", "");
    overrides.put("IsRecruit", false);
    overrides.put("StepNumber", 0L);
    overrides.put("ClearLimitTime", 0L);
    overrides.put("StageInfos", RaidPackets.encodeStageInfosMap(0, 0, 0));
    overrides.put("ProgressPoint", 0L);
    overrides.put("AccountId", account);
    overrides.put("BlockReason", message == null ? "" : message);
    overrides.put("BlockExpiration", 0L);
  }

  static void handleLifecycleOpcode(
      P12WaveStateDao dao, int characterId, int op, byte[] body, Map<String, Object> overrides) {
    RaidPackets.SerialReq req = RaidPackets.decodeOptionalSerial(body);
    if (!req.valid()) {
      putLifecycleFailure(op, overrides);
      return;
    }
    String wk = RaidInstanceService.weekKey(Instant.now());
    RaidInstanceStore.RaidDetail[] completedDetail = new RaidInstanceStore.RaidDetail[1];
    StageStateSnapshot[] stageSnap = new StageStateSnapshot[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    boolean[] wasRetry = {false};
    RaidActionResult outcome = dao.runAtomic(true, conn -> {
      if (!RaidDirectory.hasRaidTable(conn)) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Raid table not initialized");
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0 && op == OP_UPDATE_STAGE_STATE) {
        active = RaidInstanceStore.findLatestStageReadableRaid(conn, characterId);
      }
      if (active <= 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "No active raid found");
      }
      long now = System.currentTimeMillis();
      RaidActionResult res;
      if (op == OP_START_RAID) {
        RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
        if (info != null && "FAILED".equals(info.state())) {
          wasRetry[0] = true;
          res = RaidInstanceStore.retryFailedRaid(conn, active, characterId, now)
              ? RaidActionResult.ok(active)
              : RaidActionResult.fail(active, COND_INVALID_STATE, "Only leader can retry failed raid");
        } else {
          res = RaidInstanceStore.startRaidWithPolicy(
              conn, active, characterId, wk, now, StartRaidPolicy.STRICT);
        }
      } else if (op == OP_RAID_FAIL) {
        res = RaidInstanceStore.failRaidByLeader(conn, active, characterId, now)
            ? RaidActionResult.ok(active)
            : RaidActionResult.fail(active, COND_INVALID_STATE, "Raid fail rejected");
      } else if (!RaidInstanceStore.isStageReadableByMember(conn, active, characterId)) {
        res = RaidActionResult.fail(active, COND_INVALID_STATE, "Stage state update rejected");
      } else {
        completedDetail[0] = RaidInstanceStore.loadRaidDetail(conn, active);
        stageSnap[0] = RaidCombatProgress.readStageStateSnapshot(conn, active);
        res = completedDetail[0] != null
            ? RaidActionResult.ok(active)
            : RaidActionResult.fail(active, COND_INVALID_STATE, "Raid detail missing");
      }
      if (res.success()) {
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      }
      return res;
    });
    if (op == OP_RAID_FAIL) {
      overrides.put("IsSuccess", outcome.success());
      if (outcome.success() && snapOut[0] != null) {
        RaidSessionDelivery.broadcastToMembers(snapOut[0].memberIds(), characterId, RaidNotifications.encodeRaidFail());
        RaidInstanceService.emitEvent(RaidEventType.FAILED, outcome.raidSerial(), characterId, 0, "");
      }
      return;
    }
    if (op == OP_START_RAID) {
      overrides.put("Result", outcome.success() ? 0 : 1);
      overrides.put("ConditionResult", outcome.conditionResult());
      if (!outcome.success() && !outcome.message().isEmpty()) {
        overrides.put("Message", outcome.message());
        overrides.put("RaidSystemMessage", outcome.message());
      } else if (outcome.success() && snapOut[0] != null) {
        if (wasRetry[0]) {
          RaidSessionDelivery.broadcastToMembers(snapOut[0].memberIds(), characterId, RaidNotifications.encodeSetRaidInfo(snapOut[0]));
        } else {
          RaidSessionDelivery.broadcastToMembers(
              snapOut[0].memberIds(), characterId, RaidNotifications.encodeStartRaid(), RaidNotifications.encodeSetRaidInfo(snapOut[0]));
          RaidInstanceService.emitEvent(RaidEventType.STARTED, outcome.raidSerial(), characterId, 0, wk);
        }
      }
      return;
    }
    if (!outcome.success() || completedDetail[0] == null) {
      putLifecycleFailure(op, overrides);
      return;
    }
    RaidInstanceStore.RaidDetail d = completedDetail[0];
    long startTs = stageSnap[0] != null && stageSnap[0].stageStateStartTimeMs() > 0L
        ? stageSnap[0].stageStateStartTimeMs() : Math.max(1L, d.updatedAt());
    long startTicks = RaidInstanceService.toDotNetTicks(startTs);
    List<RaidInstanceStore.StageStateRecord> stageRows =
        snapOut[0] != null ? snapOut[0].stageStates() : List.of();
    ContainerPayload stageList = RaidPackets.encodeStageStates(
        d.raidSerial(), d.currentPhase(), d.maxPhases(), d.progressPoint(), d.state(), stageRows);
    overrides.put("Result", 0);
    overrides.put("RaidSerial", d.raidSerial());
    overrides.put("CurrentPhase", d.currentPhase());
    overrides.put("MaxPhases", d.maxPhases());
    overrides.put("ProgressPoint", d.progressPoint());
    overrides.put("ChangeStateStageList", stageList);
    overrides.put("StageStateStartTime", startTicks);
    if (snapOut[0] != null) {
      RaidSessionDelivery.broadcastToMembers(
          snapOut[0].memberIds(), characterId, RaidNotifications.encodeUpdateAllRaidStageState(startTicks, stageList));
    }
  }

  private static void putLifecycleFailure(int op, Map<String, Object> overrides) {
    if (op == OP_RAID_FAIL) {
      overrides.put("IsSuccess", false);
      return;
    }
    if (op == OP_START_RAID) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put("Result", 1);
    overrides.put("ChangeStateStageList", RaidPackets.encodeStageStates(0, 0, 0, 0));
    overrides.put("StageStateStartTime", 0L);
  }
}
