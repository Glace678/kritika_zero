// 【模块职责】基于 SQLite 管理团队副本组建、阶段推进、每周通关锁定与 Boss 真实战利品分配。
// 【上游入口与下游输出】P12SocialService 与 P12RaidQueries 按 28 个 RaidSystem opcode 委派至此。
// 【线程模型与不变量】所有变更走 runAtomic；只读列表绝不创建表，也不返回硬编码假成员或假等级。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更锁定周期或分赃规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class RaidInstanceService {
  public static final int OP_REFRESH_WORLD_BOSS = 0x1ABF;
  public static final int OP_RAID_FAIL = 0x365A;
  public static final int OP_UPDATE_STAGE_STATE = 0x437E;
  public static final int OP_UNREG_REQUESTER = 0x4434;
  public static final int OP_KICK_MEMBER = 0x4701;
  public static final int OP_INVITE_REQUESTER = 0x490E;
  public static final int OP_LEAVE_WAITING = 0x535F;
  public static final int OP_AUTO_JOIN_DELAY = 0x555D;
  public static final int OP_REQ_JOIN_LIST = 0x5785;
  public static final int OP_UPDATE_MEMBER_INFO = 0x57F0;
  public static final int OP_EDIT_RAID = 0x59A3;
  public static final int OP_CREATE_RAID = 0x685A;
  public static final int OP_ANSWER_REQUESTER = 0x6B4A;
  public static final int OP_CANCEL_KICK = 0x723E;
  public static final int OP_SET_RAID_PARTY = 0x855B;
  public static final int OP_REQ_JOIN_RAID = 0x92F8;
  public static final int OP_ANSWER_KICK = 0x97F0;
  public static final int OP_JOIN_WAITING = 0xA120;
  public static final int OP_REQ_RAID_LIST = 0xA177;
  public static final int OP_REG_JOIN_LIST = 0xBB13;
  public static final int OP_START_RAID = 0xC4F9;
  public static final int OP_LEAVE_RAID = 0xCA63;
  public static final int OP_CHANGE_LEADER = 0xD5DC;
  public static final int OP_REMOVE_TIMEOUT = 0xD9CF;
  public static final int OP_REG_REQUESTER = 0xE520;
  public static final int OP_REQ_SIMPLE_INFO = 0xF20B;
  public static final int OP_CHANGE_READY = 0xFCD8;
  public static final int OP_ANSWER_JOIN = 0xFD46;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_REFRESH_WORLD_BOSS, OP_RAID_FAIL, OP_UPDATE_STAGE_STATE, OP_UNREG_REQUESTER,
      OP_KICK_MEMBER, OP_INVITE_REQUESTER, OP_LEAVE_WAITING, OP_AUTO_JOIN_DELAY,
      OP_REQ_JOIN_LIST, OP_UPDATE_MEMBER_INFO, OP_EDIT_RAID, OP_CREATE_RAID,
      OP_ANSWER_REQUESTER, OP_CANCEL_KICK, OP_SET_RAID_PARTY, OP_REQ_JOIN_RAID,
      OP_ANSWER_KICK, OP_JOIN_WAITING, OP_REQ_RAID_LIST, OP_REG_JOIN_LIST,
      OP_START_RAID, OP_LEAVE_RAID, OP_CHANGE_LEADER, OP_REMOVE_TIMEOUT,
      OP_REG_REQUESTER, OP_REQ_SIMPLE_INFO, OP_CHANGE_READY, OP_ANSWER_JOIN);

  public static final int MAX_RAID_MEMBERS = 8;
  public static final int COND_OK = 0;
  public static final int COND_LEVEL_TOO_LOW = 1;
  public static final int COND_OVERPOWER_TOO_LOW = 2;
  public static final int COND_MEMBER_LOCKED_OUT = 3;
  public static final int COND_MEMBER_NOT_READY = 4;
  public static final int COND_MEMBER_NOT_IN_WAITING = 5;
  public static final int COND_INVALID_STATE = 6;

  private RaidInstanceService() {}

  public enum EntryPolicy {
    LEGACY,
    STRICT,
    STRICT_REQUIRE_PROFILE
  }

  public enum StartRaidPolicy {
    LEGACY,
    STRICT
  }

  public record RaidEntryRequirement(int minLevel, long minOverPower) {}

  public record RaidActionResult(
      boolean success, int raidSerial, int conditionResult, String message) {
    static RaidActionResult ok(int raidSerial) {
      return new RaidActionResult(true, raidSerial, COND_OK, "");
    }

    static RaidActionResult fail(int raidSerial, int conditionResult, String message) {
      return new RaidActionResult(
          false, raidSerial, conditionResult, message == null ? "" : message);
    }
  }

  public record RaidSummary(
      int raidSerial, String title, String regionId, int leaderId,
      String state, int currentPhase, int maxPhases, int memberCount) {}

  public record RaidLootGrant(int characterId, long goldReward, long diaReward, String itemId) {}

  public record RaidClearOutcome(
      int raidSerial, String regionId, String weekKey, List<RaidLootGrant> grants,
      List<Integer> lockedOutMembers) {}

  public static void configureEntryRequirement(
      P12WaveStateDao dao, String regionId, int minLevel, long minOverPower) {
    if (dao == null || regionId == null || regionId.isBlank()) {
      return;
    }
    String safeRegion = regionId.trim();
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.upsertEntryRequirement(conn, safeRegion, minLevel, minOverPower);
      return null;
    });
  }

  public static RaidEntryRequirement entryRequirement(P12WaveStateDao dao, String regionId) {
    if (dao == null || regionId == null || regionId.isBlank()) {
      return new RaidEntryRequirement(
          RaidInstanceStore.DEFAULT_MIN_LEVEL, RaidInstanceStore.DEFAULT_MIN_OVERPOWER);
    }
    try (Connection conn = dao.database().open()) {
      return RaidInstanceStore.loadEntryRequirement(conn, regionId.trim());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid entry requirement", failure);
    }
  }

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static String weekKey(Instant instant) {
    var date = instant.atZone(ZoneOffset.UTC).toLocalDate();
    int year = date.get(WeekFields.ISO.weekBasedYear());
    int week = date.get(WeekFields.ISO.weekOfWeekBasedYear());
    return String.format("%d-W%02d", year, week);
  }

  public static int createRaid(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases) {
    return createRaidWithPolicy(
        dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, EntryPolicy.LEGACY)
        .raidSerial();
  }

  public static RaidActionResult createRaidWithPolicy(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, EntryPolicy policy) {
    if (dao == null || leaderId <= 0 || regionId == null || regionId.isBlank()) {
      return RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid raid creation parameters");
    }
    String safeRegion = regionId.trim();
    String safeTitle = title == null || title.isBlank() ? safeRegion + "-Raid" : title;
    int phases = Math.max(1, maxPhases);
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidActionResult reqCheck =
          RaidInstanceStore.validateEntryRequirements(conn, leaderId, safeRegion, policy);
      if (!reqCheck.success()) {
        return reqCheck;
      }
      if (RaidInstanceStore.findActiveRaid(conn, leaderId) > 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Character already in an active raid");
      }
      if (RaidInstanceStore.isLockedOut(conn, leaderId, safeRegion, weekKey(Instant.now()))) {
        return RaidActionResult.fail(
            0, COND_MEMBER_LOCKED_OUT, "Leader already locked out this week");
      }
      long now = System.currentTimeMillis();
      String sql = "INSERT INTO raid_instance(title,region_id,leader_id,leader_account_id,"
          + "state,current_phase,max_phases,is_recruit,progress_point,created_at,updated_at) "
          + "VALUES(?,?,?,?,'RECRUITING',0,?,1,0,?,?)";
      int serial = 0;
      try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, safeTitle);
        ps.setString(2, safeRegion);
        ps.setInt(3, leaderId);
        ps.setLong(4, leaderAccountId);
        ps.setInt(5, phases);
        ps.setLong(6, now);
        ps.setLong(7, now);
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          serial = keys.next() ? keys.getInt(1) : 0;
        }
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, leaderId);
      RaidInstanceStore.insertMember(
          conn, serial, leaderId, leaderAccountId, leaderName, 1, lvl, now);
      return RaidActionResult.ok(serial);
    });
  }

  public static boolean joinRaid(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey) {
    return joinRaidWithPolicy(
        dao, raidSerial, characterId, accountId, playerName, classType, weekKey, EntryPolicy.LEGACY)
        .success();
  }

  public static RaidActionResult joinRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey, EntryPolicy policy) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return RaidActionResult.fail(
          Math.max(0, raidSerial), COND_INVALID_STATE, "Invalid raid join parameters");
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      String region = RaidInstanceStore.loadRecruitingRegion(conn, raidSerial);
      if (region.isEmpty()) {
        return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid is not recruiting");
      }
      if (RaidInstanceStore.isLockedOut(conn, characterId, region, weekKey)) {
        return RaidActionResult.fail(
            raidSerial, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
      }
      if (RaidInstanceStore.isMember(conn, raidSerial, characterId)) {
        return RaidActionResult.ok(raidSerial);
      }
      RaidActionResult reqCheck =
          RaidInstanceStore.validateEntryRequirements(conn, characterId, region, policy);
      if (!reqCheck.success()) {
        return RaidActionResult.fail(raidSerial, reqCheck.conditionResult(), reqCheck.message());
      }
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
        return RaidActionResult.fail(
            raidSerial, COND_INVALID_STATE, "Character already in another active raid");
      }
      if (RaidInstanceStore.countMembers(conn, raidSerial) >= MAX_RAID_MEMBERS) {
        return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid member cap reached");
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      long now = System.currentTimeMillis();
      RaidInstanceStore.insertMember(
          conn, raidSerial, characterId, accountId, playerName, classType, lvl, now);
      return RaidActionResult.ok(raidSerial);
    });
  }

  public static boolean startRaid(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey) {
    return startRaidWithPolicy(dao, raidSerial, actorId, weekKey, StartRaidPolicy.LEGACY).success();
  }

  public static RaidActionResult startRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey, StartRaidPolicy policy) {
    if (dao == null || raidSerial <= 0 || actorId <= 0) {
      return RaidActionResult.fail(
          Math.max(0, raidSerial), COND_INVALID_STATE, "Invalid start raid parameters");
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.startRaidWithPolicy(
          conn, raidSerial, actorId, weekKey, System.currentTimeMillis(), policy);
    });
  }

  public static boolean retryFailedRaid(P12WaveStateDao dao, int raidSerial, int leaderId) {
    if (dao == null || raidSerial <= 0 || leaderId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.retryFailedRaid(
          conn, raidSerial, leaderId, System.currentTimeMillis());
    });
  }

  public static boolean recordMemberDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    if (dao == null || raidSerial <= 0 || characterId <= 0 || damage <= 0L) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.addMemberDamage(conn, raidSerial, characterId, damage);
    });
  }

  public static int advancePhase(P12WaveStateDao dao, int raidSerial, int progressDelta) {
    if (dao == null || raidSerial <= 0) {
      return -1;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int current = 0;
      int max = 0;
      String state = "";
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT current_phase, max_phases, state FROM raid_instance WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return -1;
          }
          current = rs.getInt(1);
          max = rs.getInt(2);
          state = rs.getString(3);
        }
      }
      if (!"IN_PROGRESS".equals(state)) {
        return -1;
      }
      int next = current < max ? current + 1 : max;
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE raid_instance SET current_phase=?, progress_point=progress_point+?, "
              + "updated_at=? WHERE raid_serial=?")) {
        up.setInt(1, next);
        up.setInt(2, Math.max(0, progressDelta));
        up.setLong(3, System.currentTimeMillis());
        up.setInt(4, raidSerial);
        up.executeUpdate();
      }
      return next;
    });
  }

  public static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    if (dao == null || raidSerial <= 0 || goldPool < 0L || diaPool < 0L) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    return dao.runAtomic(true,
        conn -> completeClearAtomic(conn, raidSerial, weekKey, goldPool, diaPool, bossItemId));
  }

  private static RaidClearOutcome completeClearAtomic(
      Connection conn, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) throws SQLException {
    RaidInstanceStore.ensureSchema(conn);
    String region = "";
    String state = "";
    int currentPhase = 0;
    int maxPhases = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT region_id, state, current_phase, max_phases FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Raid not found: " + raidSerial);
        }
        region = rs.getString(1);
        state = rs.getString(2);
        currentPhase = rs.getInt(3);
        maxPhases = rs.getInt(4);
      }
    }
    if (!"IN_PROGRESS".equals(state)) {
      throw new BusinessRejectionException("Raid cannot settle while " + state + ": " + raidSerial);
    }
    if (currentPhase < maxPhases) {
      throw new BusinessRejectionException(
          "Raid phases incomplete (" + currentPhase + "/" + maxPhases + "): " + raidSerial);
    }
    return distributeLootAndLock(conn, raidSerial, region, weekKey, goldPool, diaPool, bossItemId);
  }

  private static RaidClearOutcome distributeLootAndLock(
      Connection conn, int raidSerial, String region, String weekKey,
      long goldPool, long diaPool, String bossItemId) throws SQLException {
    long now = System.currentTimeMillis();
    List<Integer> contributors = RaidInstanceStore.loadContributingMemberIds(conn, raidSerial);
    List<Integer> eligible = new ArrayList<>();
    List<Integer> locked = new ArrayList<>();
    for (int id : contributors) {
      if (RaidInstanceStore.isLockedOut(conn, id, region, weekKey)) {
        locked.add(id);
      } else {
        eligible.add(id);
      }
    }
    if (eligible.isEmpty()) {
      throw new BusinessRejectionException("No eligible contributing members for raid: " + raidSerial);
    }
    List<RaidLootGrant> grants = new ArrayList<>();
    int count = eligible.size();
    for (int i = 0; i < count; i++) {
      int id = eligible.get(i);
      long gold = (goldPool / count) + (i < (goldPool % count) ? 1L : 0L);
      long dia = (diaPool / count) + (i < (diaPool % count) ? 1L : 0L);
      RaidInstanceStore.upsertLockout(conn, id, region, weekKey, raidSerial, now);
      RaidInstanceStore.insertLoot(conn, raidSerial, region, weekKey, id, gold, dia, bossItemId, now);
      PvpMatchStore.creditWalletIfPresent(conn, id, gold, dia);
      grants.add(new RaidLootGrant(id, gold, dia, bossItemId == null ? "" : bossItemId));
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE raid_instance SET state='CLEARED', current_phase=max_phases, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      up.executeUpdate();
    }
    return new RaidClearOutcome(raidSerial, region, weekKey, grants, locked);
  }

  public static boolean hasRaidTable(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "raid_instance");
  }

  public static List<RaidSummary> listRaidsReadOnly(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        return List.of();
      }
      return readSummaries(conn, limit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list raids", failure);
    }
  }

  private static List<RaidSummary> readSummaries(Connection conn, int limit) throws SQLException {
    String sql = "SELECT r.raid_serial, r.title, r.region_id, r.leader_id, r.state, "
        + "r.current_phase, r.max_phases, (SELECT COUNT(*) FROM raid_member m WHERE m.raid_serial=r.raid_serial) "
        + "FROM raid_instance r WHERE r.state NOT IN ('DISBANDED') ORDER BY r.raid_serial DESC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, Math.min(100, limit));
      return OrderedResults.read(ps, (row, ordinal) -> new RaidSummary(
          row.getInt(1), row.getString(2), row.getString(3), row.getInt(4),
          row.getString(5), row.getInt(6), row.getInt(7), row.getInt(8)));
    }
  }

  public static boolean isLockedOut(
      P12WaveStateDao dao, int characterId, String regionId, String weekKey) {
    if (dao == null || characterId <= 0 || regionId == null || regionId.isBlank()) {
      return false;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "raid_weekly_lockout")) {
        return false;
      }
      return RaidInstanceStore.isLockedOut(conn, characterId, regionId, weekKey);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query raid lockout", failure);
    }
  }

  public static boolean failRaid(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.failRaid(conn, raidSerial, System.currentTimeMillis());
    });
  }

  public static boolean failRaid(P12WaveStateDao dao, int raidSerial, int actorId) {
    if (dao == null || raidSerial <= 0 || actorId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.failRaidByLeader(conn, raidSerial, actorId, System.currentTimeMillis());
    });
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    String account = session != null && session.account() != null ? session.account() : "";
    long accountId = Math.max(0L, characterId);
    if (op == OP_REQ_RAID_LIST || op == OP_REQ_JOIN_LIST || op == OP_REG_JOIN_LIST) {
      List<RaidSummary> raids = listRaidsReadOnly(dao, 50);
      overrides.put("IsSuccess", true);
      overrides.put("CurrentPage", 1L);
      overrides.put("TotalPage", raids.isEmpty() ? 0 : 1);
      return;
    }
    if (op == OP_CREATE_RAID) {
      handleCreateRaidPacket(dao, characterId, accountId, account, packet, overrides);
      return;
    }
    if (op == OP_REQ_JOIN_RAID) {
      handleJoinRaidPacket(dao, characterId, accountId, account, packet, overrides);
      return;
    }
    handleMemberAndLifecyclePacket(dao, characterId, accountId, account, op, overrides);
  }

  private static void handleCreateRaidPacket(
      P12WaveStateDao dao, int characterId, long accountId, String account, Packet packet,
      Map<String, Object> overrides) {
    String[] parsed = parseCreateRaidStrings(packet.body());
    RaidActionResult outcome = createRaidWithPolicy(
        dao, characterId, accountId, account, parsed[0], parsed[1], 3, EntryPolicy.STRICT);
    overrides.put("RaidSerial", outcome.raidSerial());
    overrides.put("Result", outcome.success() ? 0 : 1);
    overrides.put("ConditionResult", outcome.conditionResult());
    if (!outcome.success() && !outcome.message().isEmpty()) {
      overrides.put("BlockReason", outcome.message());
      overrides.put("Message", outcome.message());
      overrides.put("RaidSystemMessage", outcome.message());
    }
  }

  private static void handleJoinRaidPacket(
      P12WaveStateDao dao, int characterId, long accountId, String account, Packet packet,
      Map<String, Object> overrides) {
    int raidSerial = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : 0;
    RaidActionResult outcome = joinRaidWithPolicy(
        dao, raidSerial, characterId, accountId, account, 1, weekKey(Instant.now()),
        EntryPolicy.STRICT);
    overrides.put("RaidSerial", outcome.raidSerial());
    overrides.put("Result", outcome.success() ? 0 : 1);
    overrides.put("ConditionResult", outcome.conditionResult());
    overrides.put("PlayerId", account);
    overrides.put("OidPlayer", (long) Math.max(0, characterId));
    overrides.put("OidAccount", accountId);
    if (!outcome.success() && !outcome.message().isEmpty()) {
      overrides.put("BlockReason", outcome.message());
      overrides.put("Message", outcome.message());
      overrides.put("RaidSystemMessage", outcome.message());
    }
  }

  private static String[] parseCreateRaidStrings(byte[] body) {
    if (body == null || body.length < 2) {
      return new String[] {"", "DEFAULT_RAID"};
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    String title = first[0] instanceof String text ? text.trim() : "";
    int consumed = first[1] instanceof Integer len ? len : 0;
    String region = "DEFAULT_RAID";
    if (consumed > 0 && consumed + 2 <= body.length) {
      String candidate = PvpPacketHandler.tryReadWideString(body, consumed);
      if (!candidate.isEmpty()) {
        region = candidate;
      }
    }
    return new String[] {title.length() > 128 ? "" : title, region};
  }

  private static void handleMemberAndLifecyclePacket(
      P12WaveStateDao dao, int characterId, long accountId, String account, int op,
      Map<String, Object> overrides) {
    if (op == OP_START_RAID || op == OP_RAID_FAIL || op == OP_UPDATE_STAGE_STATE) {
      handleLifecycleOpcode(dao, characterId, op, overrides);
      return;
    }
    boolean[] applied = {false};
    int active = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return 0;
      }
      int raidSerial = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (raidSerial > 0) {
        applied[0] = applyMemberEditAtomic(conn, raidSerial, characterId, op);
      }
      return raidSerial;
    });
    overrides.put("RaidSerial", active);
    overrides.put("ConditionResult", 0);
    overrides.put("PlayerId", account);
    overrides.put("OidPlayer", (long) Math.max(0, characterId));
    overrides.put("OidAccount", accountId);
    overrides.put("Result", active > 0 && applied[0] ? 0 : 1);
  }

  private static void handleLifecycleOpcode(
      P12WaveStateDao dao, int characterId, int op, Map<String, Object> overrides) {
    String wk = weekKey(Instant.now());
    RaidActionResult outcome = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Raid table not initialized");
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "No active raid found");
      }
      long now = System.currentTimeMillis();
      if (op == OP_START_RAID) {
        RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
        if (info != null && "FAILED".equals(info.state())) {
          return RaidInstanceStore.retryFailedRaid(conn, active, characterId, now)
              ? RaidActionResult.ok(active)
              : RaidActionResult.fail(active, COND_INVALID_STATE, "Only leader can retry failed raid");
        }
        return RaidInstanceStore.startRaidWithPolicy(
            conn, active, characterId, wk, now, StartRaidPolicy.STRICT);
      }
      if (op == OP_RAID_FAIL) {
        return RaidInstanceStore.failRaidByLeader(conn, active, characterId, now)
            ? RaidActionResult.ok(active)
            : RaidActionResult.fail(active, COND_INVALID_STATE, "Raid fail rejected");
      }
      return RaidInstanceStore.isLeaderStageCompleted(conn, active, characterId)
          ? RaidActionResult.ok(active)
          : RaidActionResult.fail(active, COND_INVALID_STATE, "Stage state update rejected");
    });
    if (op == OP_RAID_FAIL) {
      overrides.put("IsSuccess", outcome.success());
      return;
    }
    overrides.put("Result", outcome.success() ? 0 : 1);
    overrides.put("ConditionResult", outcome.conditionResult());
    if (!outcome.success() && !outcome.message().isEmpty()) {
      overrides.put("Message", outcome.message());
      overrides.put("RaidSystemMessage", outcome.message());
    }
    if (op == OP_UPDATE_STAGE_STATE && !outcome.success()) {
      overrides.put("zenith.suppressUnresolvedReply", true);
    }
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      onDisconnectAtomic(conn, characterId);
      return null;
    });
  }

  private static void onDisconnectAtomic(Connection conn, int characterId) throws SQLException {
    if (!hasRaidTable(conn)) {
      return;
    }
    if (PvpMatchService.hasTable(conn, "raid_join_requester")) {
      RaidInstanceStore.deleteJoinRequester(conn, characterId);
    }
    if (!PvpMatchService.hasTable(conn, "raid_member")) {
      return;
    }
    List<Integer> activeRaids = RaidInstanceStore.findActiveRaids(conn, characterId);
    if (activeRaids.isEmpty()) {
      return;
    }
    long now = System.currentTimeMillis();
    for (int raidSerial : activeRaids) {
      onDisconnectRaidAtomic(conn, raidSerial, characterId, now);
    }
  }

  private static void onDisconnectRaidAtomic(
      Connection conn, int raidSerial, int characterId, long now) throws SQLException {
    RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, raidSerial);
    if (info == null) {
      return;
    }
    if ("RECRUITING".equals(info.state()) || "FAILED".equals(info.state())) {
      RaidInstanceStore.removeMember(conn, raidSerial, characterId);
      RaidInstanceStore.NextLeader next = RaidInstanceStore.findNextMember(conn, raidSerial);
      if (next == null) {
        RaidInstanceStore.disbandRaid(conn, raidSerial, now);
      } else if (info.leaderId() == characterId) {
        RaidInstanceStore.transferLeader(conn, raidSerial, next, now);
      }
      return;
    }
    if ("IN_PROGRESS".equals(info.state())) {
      RaidInstanceStore.removeMember(conn, raidSerial, characterId);
      RaidInstanceStore.NextLeader next = RaidInstanceStore.findNextMember(conn, raidSerial);
      if (next == null) {
        RaidInstanceStore.failRaidInTx(conn, raidSerial, now);
      } else if (info.leaderId() == characterId) {
        RaidInstanceStore.transferLeader(conn, raidSerial, next, now);
      }
    }
  }

  private static boolean applyMemberEditAtomic(Connection conn, int active, int characterId, int op)
      throws SQLException {
    if (op == OP_LEAVE_RAID) {
      RaidInstanceStore.leaveRaidAndSyncLeader(conn, active, characterId, System.currentTimeMillis());
      return true;
    }
    if (op == OP_CHANGE_READY) {
      RaidInstanceStore.updateMemberFlag(conn, "is_ready", active, characterId, true);
      return true;
    }
    if (op == OP_JOIN_WAITING || op == OP_LEAVE_WAITING) {
      RaidInstanceStore.updateMemberFlag(
          conn, "in_waiting_village", active, characterId, op == OP_JOIN_WAITING);
      return true;
    }
    if (op == OP_EDIT_RAID) {
      return RaidInstanceStore.retryFailedRaid(
          conn, active, characterId, System.currentTimeMillis());
    }
    return false;
  }
}