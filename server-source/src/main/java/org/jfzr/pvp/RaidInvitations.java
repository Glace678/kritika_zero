// 【模块职责】持久化团队邀请、确认邀请并通知在线目标。
// 【上游与下游】由副本管理路由调用；保存邀请/角色资料，按原结果编码并投递。
// 【线程与不变量】提交数据库后才处理通知，不凭客户端填写的信息认定成员资格。
// 【修改指南】改在线投递时一并核对可接收、离线与不重复入团三种状态。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.COND_INVALID_STATE;
import static org.jfzr.pvp.RaidInstanceService.COND_MEMBER_LOCKED_OUT;
import static org.jfzr.pvp.RaidInstanceService.INVITE_TTL_MS;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RaidTables;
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
    long now = System.currentTimeMillis();
    InviteAnswer decision = dao.runRaidAtomic(conn -> answerPendingInvite(
        conn, raidSerial, answerType != 0, characterId, accountId, account, now));
    overrides.put("RaidSerial", raidSerial);
    if (decision.condition() != 0) {
      overrides.put("Result", 1);
      overrides.put("ConditionResult", decision.condition());
      return;
    }
    if (answerType == 0) {
      overrides.put("Result", 0);
      overrides.put("AnswerType", 0);
      overrides.put("AnswerPlayerId", account);
      return;
    }
    var added = decision.member();
    var snapshot = decision.raid();
    if (snapshot != null) {
      RaidSessionDelivery.broadcastToMembers(
          snapshot.memberIds(), 0, RaidNotifications.encodeSetRaidInfo(snapshot));
      RaidInstanceService.emitEvent(RaidEventType.JOINED, raidSerial, characterId, characterId, account);
    }
    overrides.put("Result", 0);
    overrides.put("AnswerType", 1);
    overrides.put("AcceptedOidPlayer", (long) characterId);
    overrides.put("OidPlayer", (long) characterId);
    overrides.put("OidAccount", accountId);
    overrides.put("PlayerId", account);
    overrides.put("AnswerPlayerId", account);
    overrides.put("ClassType", added != null ? added.classType() : 1);
    overrides.put("Level", added != null ? (long) added.level() : 1L);
    overrides.put("MemberState", added != null ? added.wireMemberState() : 1);
  }

  private record InviteAnswer(
      int condition, RaidRosterStore.MemberRow member, RaidInstanceStore.RaidSnapshot raid) {
    static InviteAnswer withoutMembership(int condition) {
      return new InviteAnswer(condition, null, null);
    }
  }

  private static InviteAnswer answerPendingInvite(
      Connection conn, int serial, boolean accept, int characterId, long accountId,
      String account, long now) throws SQLException {
    var invite = RaidApplicationStore.loadJoinInvite(conn, serial, characterId);
    if (invite == null || !"PENDING".equals(invite.status())) {
      return InviteAnswer.withoutMembership(COND_INVALID_STATE);
    }
    if (invite.expiresAt() < now) {
      RaidApplicationStore.deleteJoinInvite(conn, serial, characterId);
      return InviteAnswer.withoutMembership(COND_INVALID_STATE);
    }
    if (!accept) {
      RaidApplicationStore.deleteJoinInvite(conn, serial, characterId);
      return InviteAnswer.withoutMembership(0);
    }
    var detail = RaidInstanceStore.loadRaidDetail(conn, serial);
    if (detail == null || !"RECRUITING".equals(detail.state()) || !detail.isRecruit()) {
      return InviteAnswer.withoutMembership(COND_INVALID_STATE);
    }
    String region = SoloRaidDirector.normalizeRegionId(detail.regionId());
    if (region == null) {
      return InviteAnswer.withoutMembership(COND_INVALID_STATE);
    }
    if (RaidEntryStore.isLockedOut(conn, characterId, region,
        RaidInstanceService.weekKey(Instant.ofEpochMilli(now)))) {
      return InviteAnswer.withoutMembership(COND_MEMBER_LOCKED_OUT);
    }
    if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0
        || RaidRosterStore.countMembers(conn, serial) >= RaidFormation.resolveMaxMembers(region)) {
      return InviteAnswer.withoutMembership(COND_INVALID_STATE);
    }
    var entry = RaidEntryStore.validateEntryRequirements(conn, characterId, region, EntryPolicy.STRICT);
    if (!entry.success()) {
      return InviteAnswer.withoutMembership(entry.conditionResult());
    }
    var seeker = RaidApplicationStore.loadJoinRequester(conn, 0, characterId);
    int classType = seeker == null ? 1 : seeker.classType();
    int level = RaidEntryStore.loadMemberLevel(conn, characterId);
    RaidRosterStore.insertMember(conn, serial, characterId, accountId, account, classType, level, now);
    RaidApplicationStore.deleteJoinRequester(conn, characterId);
    RaidApplicationStore.deleteAllInvitesForCharacter(conn, characterId);
    return new InviteAnswer(0, RaidRosterStore.loadMember(conn, serial, characterId),
        RaidInstanceStore.loadRaidSnapshot(conn, serial));
  }

  static void handleInviteRequesterOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, byte[] body,
      Map<String, Object> overrides) {
    RaidPackets.TargetPlayerReq req = RaidPackets.decodeTargetPlayer(body);
    RaidInstanceStore.RaidDetail[] detailOut = new RaidInstanceStore.RaidDetail[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    RaidRosterStore.MemberProfile[] inviterOut = new RaidRosterStore.MemberProfile[1];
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
              || RaidRosterStore.countMembers(conn, active) >= RaidFormation.resolveMaxMembers(detail.regionId())) {
            return RaidActionResult.fail(active, COND_INVALID_STATE, "Invite target unavailable");
          }
          if (RaidEntryStore.isLockedOut(conn, targetId, detail.regionId(), RaidInstanceService.weekKey(Instant.now()))) {
            return RaidActionResult.fail(active, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
          }
          RaidActionResult reqCheck = RaidEntryStore.validateEntryRequirements(
              conn, targetId, detail.regionId(), EntryPolicy.STRICT);
          if (!reqCheck.success()) {
            return RaidActionResult.fail(active, reqCheck.conditionResult(), reqCheck.message());
          }
          RaidTables.install(conn);
          long now = System.currentTimeMillis();
          RaidApplicationStore.upsertJoinInvite(
              conn, active, targetId, characterId, accountId, account,
              detail.regionId(), now, now + INVITE_TTL_MS);
          lvlOut[0] = RaidEntryStore.loadMemberLevel(conn, characterId);
          detailOut[0] = detail;
          snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
          inviterOut[0] = RaidRosterStore.loadMemberProfile(conn, active, characterId);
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
