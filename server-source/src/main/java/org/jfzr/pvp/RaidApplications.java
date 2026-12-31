// 【模块职责】登记、撤销、查询及审批入队申请。
// 【上游与下游】申请人和领队操作经原协议分派，查询或更新招募表并生成回包字段。
// 【线程与不变量】审批判断保留级别、人数、已有成员与周锁定条件。
// 【修改指南】改审批先实际重跑申请、通过和查看成员这条链。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.COND_INVALID_STATE;
import static org.jfzr.pvp.RaidInstanceService.COND_MEMBER_LOCKED_OUT;
import static org.jfzr.pvp.RaidInstanceService.OP_ANSWER_REQUESTER;
import static org.jfzr.pvp.RaidInstanceService.OP_REQ_JOIN_LIST;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.pvp.RaidInstanceService.RaidWire;

final class RaidApplications {
  private RaidApplications() {}

  static void handleRegisterRequester(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    String regionId = SoloRaidDirector.normalizeRegionId(PvpPacketHandler.tryReadWideString(body, 0));
    if (characterId <= 0 || regionId == null) {
      overrides.put("Result", 1);
      overrides.put("ConditionResult", COND_INVALID_STATE);
      overrides.put("RegionId", "");
      return;
    }
    int classType = readTrailingIntAfterWstr(body, 1);
    String wk = RaidInstanceService.weekKey(Instant.now());
    RaidActionResult outcome = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Character already in another active raid");
      }
      if (RaidInstanceStore.isLockedOut(conn, characterId, regionId, wk)) {
        return RaidActionResult.fail(0, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
      }
      RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
          conn, characterId, regionId, EntryPolicy.STRICT);
      if (!reqCheck.success()) {
        return reqCheck;
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.upsertJoinRequester(
          conn, 0, characterId, accountId, account, regionId, lvl, classType, System.currentTimeMillis());
      return RaidActionResult.ok(0);
    });
    boolean ok = outcome.success();
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RegionId", ok ? regionId : "");
    if (!ok) {
      overrides.put("ConditionResult", outcome.conditionResult());
      if (!outcome.message().isEmpty()) {
        overrides.put("BlockReason", outcome.message());
        overrides.put("Message", outcome.message());
        overrides.put("RaidSystemMessage", outcome.message());
      }
    }
  }

  static void handleUnregisterRequester(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    int raidSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : -1;
    int deleted = dao.runAtomic(true, conn -> {
      if (!PvpMatchService.hasTable(conn, "raid_join_requester")) {
        return 0;
      }
      return RaidInstanceStore.deleteJoinRequesterCount(conn, characterId, raidSerial);
    });
    overrides.put("Result", deleted > 0 ? 0 : 1);
  }

  static void handleRequesterListOpcode(
      P12WaveStateDao dao, int characterId, int op, byte[] body, Map<String, Object> overrides) {
    RaidPackets.ListQueryReq req = op == OP_REQ_JOIN_LIST
        ? RaidPackets.decodeJoinListQuery(body)
        : RaidPackets.decodeRaidListQuery(body);
    if (!req.valid()) {
      if (op == OP_REQ_JOIN_LIST) {
        overrides.put("Result", 1);
        overrides.put("Requesters", RaidPackets.encodeRequesters(List.of()));
      } else {
        overrides.put("IsSuccess", false);
        overrides.put("Requesters", RaidPackets.encodeRequesters(List.of()));
        overrides.put("CurrentPage", 0L);
        overrides.put("TotalPage", 0);
      }
      return;
    }
    try (Connection conn = dao.database().open()) {
      boolean hasReqTable = PvpMatchService.hasTable(conn, "raid_join_requester");
      int raidFilter = req.raidSerial();
      if (op == OP_REQ_JOIN_LIST && raidFilter == 0 && RaidDirectory.hasRaidTable(conn) && characterId > 0) {
        raidFilter = RaidInstanceStore.findActiveRaid(conn, characterId);
      }
      if (!hasReqTable || (op == OP_REQ_JOIN_LIST && raidFilter <= 0)) {
        if (op == OP_REQ_JOIN_LIST) {
          overrides.put("Result", 1);
          overrides.put("Requesters", RaidPackets.encodeRequesters(List.of()));
          overrides.put("RequesterCount", 0);
        } else {
          overrides.put("IsSuccess", false);
          overrides.put("Requesters", RaidPackets.encodeRequesters(List.of()));
          overrides.put("RequesterCount", 0);
          overrides.put("CurrentPage", 0L);
          overrides.put("TotalPage", 0);
        }
        return;
      }
      int total = RaidInstanceStore.countRequestersReadOnly(conn, raidFilter, req.regionId());
      int totalPages = total == 0 ? 0 : (total + RaidWire.DEFAULT_PAGE_SIZE - 1) / RaidWire.DEFAULT_PAGE_SIZE;
      int page = Math.max(1, req.page());
      int offset = (page - 1) * RaidWire.DEFAULT_PAGE_SIZE;
      List<RaidInstanceStore.RequesterRow> rows = total == 0
          ? List.of()
          : RaidInstanceStore.listRequestersReadOnly(
              conn, raidFilter, req.regionId(), offset, RaidWire.DEFAULT_PAGE_SIZE);
      ContainerPayload payload = RaidPackets.encodeRequesters(rows);
      if (op == OP_REQ_JOIN_LIST) {
        overrides.put("Result", 0);
        overrides.put("Requesters", payload);
        overrides.put("RequesterCount", total);
      } else {
        overrides.put("IsSuccess", true);
        overrides.put("Requesters", payload);
        overrides.put("RequesterCount", total);
        overrides.put("CurrentPage", (long) page);
        overrides.put("TotalPage", totalPages);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query raid requesters", failure);
    }
  }

  static void handleRequestJoinRaidOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, byte[] body,
      Map<String, Object> overrides) {
    int raidSerial = 0;
    int classType = 1;
    boolean validBody = false;
    if (body != null && (body.length == 4 || body.length == 8)) {
      PacketReader r = new PacketReader(body);
      raidSerial = (int) r.u32();
      if (body.length == 8) {
        classType = Math.max(1, (int) r.u32());
      }
      validBody = raidSerial > 0;
    }
    final int targetSerial = raidSerial;
    final int safeClass = classType;
    RaidInstanceStore.RaidDetail[] detailOut = new RaidInstanceStore.RaidDetail[1];
    int[] lvlOut = {1};
    RaidActionResult outcome = (!validBody || characterId <= 0)
        ? RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid join request")
        : dao.runAtomic(true, conn -> {
          RaidInstanceStore.ensureSchema(conn);
          RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, targetSerial);
          if (detail == null || !"RECRUITING".equals(detail.state()) || !detail.isRecruit()) {
            return RaidActionResult.fail(targetSerial, COND_INVALID_STATE, "Raid is not recruiting");
          }
          if (RaidInstanceStore.isLockedOut(conn, characterId, detail.regionId(), RaidInstanceService.weekKey(Instant.now()))) {
            return RaidActionResult.fail(
                targetSerial, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
          }
          RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
              conn, characterId, detail.regionId(), EntryPolicy.STRICT);
          if (!reqCheck.success()) {
            return RaidActionResult.fail(targetSerial, reqCheck.conditionResult(), reqCheck.message());
          }
          if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
            return RaidActionResult.fail(
                targetSerial, COND_INVALID_STATE, "Character already in another active raid");
          }
          if (RaidInstanceStore.countMembers(conn, targetSerial) >= RaidFormation.resolveMaxMembers(detail.regionId())) {
            return RaidActionResult.fail(targetSerial, COND_INVALID_STATE, "Raid member cap reached");
          }
          lvlOut[0] = RaidInstanceStore.loadMemberLevel(conn, characterId);
          RaidInstanceStore.upsertJoinRequester(
              conn, targetSerial, characterId, accountId, account,
              detail.regionId(), lvlOut[0], safeClass, System.currentTimeMillis());
          detailOut[0] = detail;
          return RaidActionResult.ok(targetSerial);
        });
    boolean ok = outcome.success();
    putRequesterOrInviterReply(
        overrides, ok, ok ? targetSerial : 0, account, Math.max(0L, characterId), accountId,
        safeClass, lvlOut[0], ok && detailOut[0] != null ? detailOut[0].regionId() : "",
        ok && detailOut[0] != null ? Math.max(1, detailOut[0].currentPhase()) : 0);
    overrides.put("ConditionResult", outcome.conditionResult());
    if (!ok && !outcome.message().isEmpty()) {
      overrides.put("BlockReason", outcome.message());
      overrides.put("Message", outcome.message());
      overrides.put("RaidSystemMessage", outcome.message());
    }
  }

  static void putRequesterOrInviterReply(
      Map<String, Object> overrides, boolean ok, int raidSerial, String playerName, long oidPlayer,
      long oidAccount, int classType, int level, String regionId, int currentStep) {
    overrides.put("RaidSerial", raidSerial);
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("ConditionResult", 0);
    overrides.put("PlayerId", ok ? playerName : "");
    overrides.put("OidPlayer", ok ? oidPlayer : 0L);
    overrides.put("OidAccount", ok ? oidAccount : 0L);
    overrides.put("ClassType", ok ? classType : 0);
    overrides.put("Level", ok ? (long) level : 0L);
    overrides.put("VillageDps", 0L);
    overrides.put("IsOvercome", false);
    overrides.put("OverPower", 0L);
    overrides.put("RegionId", regionId);
    overrides.put("CurrentStep", (long) currentStep);
  }

  static void handleAnswerJoinOpcode(
      P12WaveStateDao dao, int characterId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    RaidPackets.JoinAnswerReq req = RaidPackets.decodeJoinAnswer(body);
    RaidInstanceStore.MemberRow[] addedOut = new RaidInstanceStore.MemberRow[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    int[] serialOut = {0};
    RaidActionResult outcome = !req.valid()
        ? RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid join answer request")
        : dao.runAtomic(true, conn -> {
          if (!RaidDirectory.hasRaidTable(conn)) {
            return RaidActionResult.fail(0, COND_INVALID_STATE, "Raid table unavailable");
          }
          int raidSerial = req.raidSerial() > 0
              ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
          if (raidSerial <= 0) {
            return RaidActionResult.fail(0, COND_INVALID_STATE, "Active raid not found");
          }
          RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
          if (detail == null || detail.leaderId() != characterId || !"RECRUITING".equals(detail.state()) || !detail.isRecruit() || SoloRaidDirector.normalizeRegionId(detail.regionId()) == null) {
            return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid is not recruiting");
          }
          int targetId = (int) req.oidPlayer();
          RaidInstanceStore.RequesterRow requester = RaidInstanceStore.loadRequester(conn, raidSerial, targetId);
          String detailRegion = SoloRaidDirector.normalizeRegionId(detail.regionId());
          String reqRegion = requester != null ? SoloRaidDirector.normalizeRegionId(requester.regionId()) : null;
          if (requester == null || !detailRegion.equals(reqRegion)) {
            return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Requester not found");
          }
          serialOut[0] = raidSerial;
          if (req.answerType() == 1) {
            if (RaidInstanceStore.findActiveRaid(conn, targetId) > 0
                || RaidInstanceStore.countMembers(conn, raidSerial) >= RaidFormation.resolveMaxMembers(detail.regionId())) {
              return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Target cannot join raid");
            }
            if (RaidInstanceStore.isLockedOut(conn, targetId, detail.regionId(), RaidInstanceService.weekKey(Instant.now()))) {
              return RaidActionResult.fail(
                  raidSerial, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
            }
            RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
                conn, targetId, detail.regionId(), EntryPolicy.STRICT);
            if (!reqCheck.success()) {
              return RaidActionResult.fail(raidSerial, reqCheck.conditionResult(), reqCheck.message());
            }
            long now = System.currentTimeMillis();
            RaidInstanceStore.insertMember(
                conn, raidSerial, targetId, requester.accountId(), requester.playerName(),
                requester.classType(), requester.level(), now);
            addedOut[0] = RaidInstanceStore.loadMember(conn, raidSerial, targetId);
            snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
          }
          RaidInstanceStore.deleteJoinRequester(conn, targetId, raidSerial, detail.regionId());
          if (req.answerType() == 1) {
            RaidInstanceStore.deleteAllInvitesForCharacter(conn, targetId);
          }
          return RaidActionResult.ok(raidSerial);
        });
    boolean ok = outcome.success();
    RaidInstanceStore.MemberRow m = addedOut[0];
    if (ok && m != null && snapOut[0] != null) {
      RaidSessionDelivery.broadcastToMembers(snapOut[0].memberIds(), 0, RaidNotifications.encodeSetRaidInfo(snapOut[0]));
      RaidInstanceService.emitEvent(RaidEventType.JOINED, serialOut[0], m.characterId(), m.characterId(), m.playerName());
    }
    overrides.put("Result", ok ? 0 : 1);
    if (!ok) {
      overrides.put("ConditionResult", outcome.conditionResult());
      if (!outcome.message().isEmpty()) {
        overrides.put("BlockReason", outcome.message());
        overrides.put("Message", outcome.message());
        overrides.put("RaidSystemMessage", outcome.message());
      }
    }
    overrides.put("AnswerType", req.valid() ? req.answerType() : 0);
    overrides.put("OidAccount", m != null ? m.accountId() : 0L);
    overrides.put("OidPlayer", m != null ? (long) m.characterId() : 0L);
    overrides.put("PlayerId", m != null ? m.playerName() : "");
    overrides.put("MemberState", m != null ? m.wireMemberState() : 0);
    overrides.put("LogoutTime", 0L);
    overrides.put("ClassType", m != null ? m.classType() : 0);
    overrides.put("Level", m != null ? (long) m.level() : 0L);
    overrides.put("VillageDps", 0L);
    overrides.put("IsJoinWaitingVillage", m != null && m.inWaitingVillage());
    overrides.put("IsOvercome", false);
    overrides.put("PartyType", m != null ? (long) m.partyIndex() : 0L);
    overrides.put("OverPower", 0L);
    overrides.put("IsPayment", false);
    overrides.put("AcceptedOidPlayer", m != null ? (long) m.characterId() : 0L);
    overrides.put("RaidSerial", ok ? serialOut[0] : 0);
    if (op == OP_ANSWER_REQUESTER) {
      overrides.put("AnswerPlayerId", account);
    }
  }

  private static int readTrailingIntAfterWstr(byte[] body, int fallback) {
    if (body == null || body.length < 2) {
      return fallback;
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    int next = first[1] instanceof Integer off ? off : body.length;
    return body.length >= next + 4 ? (int) new PacketReader(body, next).u32() : fallback;
  }
}
