// 【模块职责】创建队伍、成员加入与开战资格。
// 【上游与下游】公开建团/入团/开始接口转入；调用现有存储，再按真实结果通知。
// 【线程与不变量】人数上限、地区门槛、周锁与准备状态按当前策略判断。
// 【修改指南】改资格判断后核对普通组队、重复入团和开战结果。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.COND_INVALID_STATE;
import static org.jfzr.pvp.RaidInstanceService.COND_MEMBER_LOCKED_OUT;
import static org.jfzr.pvp.RaidInstanceService.MAX_RAID_MEMBERS;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.pvp.RaidInstanceService.StartRaidPolicy;

final class RaidFormation {
  private RaidFormation() {}

  private record JoinResult(RaidActionResult action, boolean newlyJoined, RaidInstanceStore.RaidSnapshot snapshot) {}

  static RaidActionResult createRaidWithPolicy(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, EntryPolicy policy) {
    return createRaidWithPolicy(
        dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, true, policy);
  }

  static RaidActionResult createRaidWithPolicy(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, boolean isRecruit, EntryPolicy policy) {
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(regionId);
    if (dao == null || leaderId <= 0 || normalizedRegion == null) {
      return RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid raid creation parameters");
    }
    String safeTitle = title == null || title.isBlank() ? normalizedRegion + "-Raid" : title.trim();
    int phases = Math.max(1, maxPhases);
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidActionResult reqCheck =
          RaidInstanceStore.validateEntryRequirements(conn, leaderId, normalizedRegion, policy);
      if (!reqCheck.success()) {
        return reqCheck;
      }
      if (RaidInstanceStore.findActiveRaid(conn, leaderId) > 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Character already in an active raid");
      }
      if (RaidInstanceStore.isLockedOut(conn, leaderId, normalizedRegion, RaidInstanceService.weekKey(Instant.now()))) {
        return RaidActionResult.fail(
            0, COND_MEMBER_LOCKED_OUT, "Leader already locked out this week");
      }
      long now = System.currentTimeMillis();
      String sql = "INSERT INTO raid_instance(title,region_id,leader_id,leader_account_id,"
          + "state,current_phase,max_phases,is_recruit,progress_point,created_at,updated_at) "
          + "VALUES(?,?,?,?,'RECRUITING',0,?,?,0,?,?)";
      int serial = 0;
      try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, safeTitle);
        ps.setString(2, normalizedRegion);
        ps.setInt(3, leaderId);
        ps.setLong(4, leaderAccountId);
        ps.setInt(5, phases);
        ps.setInt(6, isRecruit ? 1 : 0);
        ps.setLong(7, now);
        ps.setLong(8, now);
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          serial = keys.next() ? keys.getInt(1) : 0;
        }
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, leaderId);
      RaidInstanceStore.insertMember(
          conn, serial, leaderId, leaderAccountId, leaderName, 1, lvl, now, true);
      return RaidActionResult.ok(serial);
    });
  }

  static RaidActionResult joinRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey, EntryPolicy policy) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (dao == null || raidSerial <= 0 || characterId <= 0 || normalizedWeek == null) {
      return RaidActionResult.fail(
          Math.max(0, raidSerial), COND_INVALID_STATE, "Invalid raid join parameters");
    }
    JoinResult result = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      String region = SoloRaidDirector.normalizeRegionId(
          RaidInstanceStore.loadRecruitingRegion(conn, raidSerial));
      if (region == null) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid is not recruiting"), false, null);
      }
      if (RaidInstanceStore.isLockedOut(conn, characterId, region, normalizedWeek)) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_MEMBER_LOCKED_OUT, "Character already locked out this week"),
            false, null);
      }
      if (RaidInstanceStore.isMember(conn, raidSerial, characterId)) {
        return new JoinResult(RaidActionResult.ok(raidSerial), false, null);
      }
      RaidActionResult reqCheck =
          RaidInstanceStore.validateEntryRequirements(conn, characterId, region, policy);
      if (!reqCheck.success()) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, reqCheck.conditionResult(), reqCheck.message()), false, null);
      }
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Character already in another active raid"),
            false, null);
      }
      int cap = resolveMaxMembers(region);
      if (RaidInstanceStore.countMembers(conn, raidSerial) >= cap) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid member cap reached"), false, null);
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      long now = System.currentTimeMillis();
      RaidInstanceStore.insertMember(
          conn, raidSerial, characterId, accountId, playerName, classType, lvl, now);
      return new JoinResult(
          RaidActionResult.ok(raidSerial), true, RaidInstanceStore.loadRaidSnapshot(conn, raidSerial));
    });
    if (result.newlyJoined() && result.snapshot() != null) {
      RaidSessionDelivery.broadcastToMembers(
          result.snapshot().memberIds(), characterId, RaidNotifications.encodeSetRaidInfo(result.snapshot()));
      RaidInstanceService.emitEvent(RaidEventType.JOINED, raidSerial, characterId, characterId, playerName);
    }
    return result.action();
  }

  static RaidActionResult startRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey, StartRaidPolicy policy) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (dao == null || raidSerial <= 0 || actorId <= 0 || normalizedWeek == null) {
      return RaidActionResult.fail(
          Math.max(0, raidSerial), COND_INVALID_STATE, "Invalid start raid parameters");
    }
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    RaidActionResult action = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidActionResult res = RaidInstanceStore.startRaidWithPolicy(
          conn, raidSerial, actorId, normalizedWeek, System.currentTimeMillis(), policy);
      if (res.success()) {
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
      }
      return res;
    });
    if (action.success() && snapOut[0] != null) {
      RaidSessionDelivery.broadcastToMembers(
          snapOut[0].memberIds(), actorId, RaidNotifications.encodeStartRaid(), RaidNotifications.encodeSetRaidInfo(snapOut[0]));
      RaidInstanceService.emitEvent(RaidEventType.STARTED, raidSerial, actorId, 0, normalizedWeek);
    }
    return action;
  }

  static int resolveMaxMembers(String regionId) {
    SoloRaidDirector.RegionMetadata meta = SoloRaidDirector.resolveRegionMetadata(regionId);
    return Math.max(1, Math.min(MAX_RAID_MEMBERS, meta.maxMembers()));
  }
}
