// 【模块职责】持久化团队邀请、确认邀请并通知在线目标。
// 【上游与下游】由副本管理路由调用；保存邀请/角色资料，按原结果编码并投递。
// 【线程与不变量】提交数据库后才处理通知，不凭客户端填写的信息认定成员资格。
// 【修改指南】改在线投递时一并核对可接收、离线与不重复入团三种状态。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.COND_INVALID_STATE;
import static org.jfzr.pvp.RaidInstanceService.COND_MEMBER_LOCKED_OUT;
import static org.jfzr.pvp.RaidInstanceService.INVITE_TTL_MS;
import java.time.Instant;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;

final class RaidInvitations {
  private RaidInvitations() {}

  static void handleAnswerRequesterInvite(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body.length < 8) {
      overrides.put("Result", 1);
      return;
    }
    PacketReader reader = new PacketReader(body);
    int raidSerial = (int) reader.u32();
    int answerType = (int) reader.u32();
    if (raidSerial <= 0) {
      overrides.put("Result", 1);
      return;
    }
    boolean accept = answerType != 0;
    long now = System.currentTimeMillis();
    String wk = RaidInstanceService.weekKey(Instant.now());
    int[] statusOut = {0}; // 0=fail, 1=declined, 2=accepted
    RaidInstanceStore.MemberRow[] addedOut = new RaidInstanceStore.MemberRow[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.InviteRecord found = RaidInstanceStore.loadJoinInvite(conn, raidSerial, characterId);
      if (found == null || !"PENDING".equals(found.status())) {
        return null;
      }
      if (found.expiresAt() < now) {
        RaidInstanceStore.deleteJoinInvite(conn, raidSerial, characterId);
        return null;
      }
      if (!accept) {
        RaidInstanceStore.deleteJoinInvite(conn, raidSerial, characterId);
        statusOut[0] = 1;
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
      String region = detail != null ? SoloRaidDirector.normalizeRegionId(detail.regionId()) : null;
      if (detail == null || !"RECRUITING".equals(detail.state()) || !detail.isRecruit() || region == null) {
        return null;
      }
      if (RaidInstanceStore.isLockedOut(conn, characterId, region, wk)
          || RaidInstanceStore.findActiveRaid(conn, characterId) > 0
          || RaidInstanceStore.countMembers(conn, raidSerial) >= RaidFormation.resolveMaxMembers(region)) {
        return null;
      }
      if (!RaidInstanceStore.validateEntryRequirements(
          conn, characterId, region, EntryPolicy.STRICT).success()) {
        return null;
      }
      RaidInstanceStore.RequesterRecord seeker = RaidInstanceStore.loadJoinRequester(conn, 0, characterId);
      int classType = seeker != null ? seeker.classType() : 1;
      int level = RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.insertMember(
          conn, raidSerial, characterId, accountId, account, classType, level, now);
      RaidInstanceStore.deleteJoinRequester(conn, characterId);
      RaidInstanceStore.deleteAllInvitesForCharacter(conn, characterId);
      addedOut[0] = RaidInstanceStore.loadMember(conn, raidSerial, characterId);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
      statusOut[0] = 2;
      return null;
    });
    if (statusOut[0] == 0) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", raidSerial);
      return;
    }
    if (statusOut[0] == 1) {
      overrides.put("Result", 0);
      overrides.put("AnswerType", 0);
      overrides.put("RaidSerial", raidSerial);
      overrides.put("AnswerPlayerId", account);
      return;
    }
    RaidInstanceStore.MemberRow added = addedOut[0];
    if (snapOut[0] != null) {
      RaidSessionDelivery.broadcastToMembers(snapOut[0].memberIds(), 0, RaidNotifications.encodeSetRaidInfo(snapOut[0]));
      RaidInstanceService.emitEvent(RaidEventType.JOINED, raidSerial, characterId, characterId, account);
    }
    overrides.put("Result", 0);
    overrides.put("AnswerType", 1);
    overrides.put("RaidSerial", raidSerial);
    overrides.put("AcceptedOidPlayer", (long) characterId);
    overrides.put("OidPlayer", (long) characterId);
    overrides.put("OidAccount", accountId);
    overrides.put("PlayerId", account);
    overrides.put("AnswerPlayerId", account);
    overrides.put("ClassType", added != null ? added.classType() : 1);
    overrides.put("Level", added != null ? (long) added.level() : 1L);
    overrides.put("MemberState", added != null ? added.wireMemberState() : 1);
  }

  static void handleInviteRequesterOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, byte[] body,
      Map<String, Object> overrides) {
    RaidPackets.TargetPlayerReq req = RaidPackets.decodeTargetPlayer(body);
    RaidInstanceStore.RaidDetail[] detailOut = new RaidInstanceStore.RaidDetail[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    RaidInstanceStore.MemberProfile[] inviterOut = new RaidInstanceStore.MemberProfile[1];
    int[] lvlOut = {1};
    RaidActionResult outcome = (!req.valid() || characterId <= 0)
        ? RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid invite request")
        : dao.runAtomic(true, conn -> {
          if (!RaidDirectory.hasRaidTable(conn)) {
            return RaidActionResult.fail(0, COND_INVALID_STATE, "Raid table unavailable");
          }
          int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
          RaidInstanceStore.RaidDetail detail = active > 0 ? RaidInstanceStore.loadRaidDetail(conn, active) : null;
          if (detail == null || detail.leaderId() != characterId || !"RECRUITING".equals(detail.state()) || !detail.isRecruit() || SoloRaidDirector.normalizeRegionId(detail.regionId()) == null) {
            return RaidActionResult.fail(Math.max(0, active), COND_INVALID_STATE, "Raid is not recruiting");
          }
          int targetId = (int) req.oidPlayer();
          if (targetId <= 0 || targetId == characterId
              || RaidInstanceStore.findActiveRaid(conn, targetId) > 0
              || RaidInstanceStore.countMembers(conn, active) >= RaidFormation.resolveMaxMembers(detail.regionId())) {
            return RaidActionResult.fail(active, COND_INVALID_STATE, "Invite target unavailable");
          }
          if (RaidInstanceStore.isLockedOut(conn, targetId, detail.regionId(), RaidInstanceService.weekKey(Instant.now()))) {
            return RaidActionResult.fail(active, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
          }
          RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
              conn, targetId, detail.regionId(), EntryPolicy.STRICT);
          if (!reqCheck.success()) {
            return RaidActionResult.fail(active, reqCheck.conditionResult(), reqCheck.message());
          }
          RaidInstanceStore.ensureSchema(conn);
          long now = System.currentTimeMillis();
          RaidInstanceStore.upsertJoinInvite(
              conn, active, targetId, characterId, accountId, account,
              detail.regionId(), now, now + INVITE_TTL_MS);
          lvlOut[0] = RaidInstanceStore.loadMemberLevel(conn, characterId);
          detailOut[0] = detail;
          snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
          inviterOut[0] = RaidInstanceStore.loadMemberProfile(conn, active, characterId);
          return RaidActionResult.ok(active);
        });
    boolean ok = outcome.success();
    if (ok && detailOut[0] != null) {
      RaidInstanceService.emitEvent(RaidEventType.INVITED, detailOut[0].raidSerial(), characterId, (int) req.oidPlayer(),
          detailOut[0].regionId());
    }
    RaidApplications.putRequesterOrInviterReply(
        overrides, ok, ok && detailOut[0] != null ? detailOut[0].raidSerial() : 0, account,
        Math.max(0L, characterId), accountId, 1, lvlOut[0],
        ok && detailOut[0] != null ? detailOut[0].regionId() : "",
        ok && detailOut[0] != null ? Math.max(1, detailOut[0].currentPhase()) : 0);
    overrides.put("ConditionResult", outcome.conditionResult());
    if (!ok && !outcome.message().isEmpty()) {
      overrides.put("BlockReason", outcome.message());
      overrides.put("Message", outcome.message());
      overrides.put("RaidSystemMessage", outcome.message());
    }
    if (!ok || snapOut[0] == null || req.oidPlayer() <= 0L || req.oidPlayer() > Integer.MAX_VALUE
        || req.oidPlayer() == characterId) {
      return;
    }
    int targetCharId = (int) req.oidPlayer();
    if (!RaidSessionDelivery.hasActiveSession(targetCharId)) {
      RaidInstanceService.log.info("[raid] invite target not in active raid sessions; raidSerial={} inviter={} target={}",
          snapOut[0].raidSerial(), characterId, targetCharId);
      return;
    }
    int classType = inviterOut[0] != null ? inviterOut[0].classType() : 1;
    int level = inviterOut[0] != null ? inviterOut[0].level() : lvlOut[0];
    String inviterName = inviterOut[0] != null && !inviterOut[0].playerName().isEmpty()
        ? inviterOut[0].playerName() : account;
    RaidSessionDelivery.deliverToMemberAsync(targetCharId, RaidNotifications.encodeInviteJoinRaidRequester(
        snapOut[0], characterId, accountId, inviterName, classType, level));
  }
}
