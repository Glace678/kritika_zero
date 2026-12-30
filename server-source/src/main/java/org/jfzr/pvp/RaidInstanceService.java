// 【模块职责】基于 SQLite 管理团队副本组建、招募审批、队伍治理、阶段推进、每周锁定与战利品分配。
// 【上游入口与下游输出】P12SocialService 与 P12RaidQueries 按 28 个 RaidSystem opcode 委派至此；对外暴露战斗回调与事件监听。
// 【线程模型与不变量】所有变更走 runAtomic；只读列表绝不创建表，也不返回硬编码假成员或假等级。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更锁定周期、路由状态机或阶段回调后运行 PhaseEPvpRaidRegression 与 RaidListReadOnlyRegression。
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12RaidQueries;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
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
  public static final int MAX_TITLE_LENGTH = 64;
  public static final int MAX_PARTY_INDEX = 3;
  public static final long INVITE_TTL_MS = 300_000L;
  public static final long KICK_VOTE_TTL_MS = 60_000L;
  public static final long DEFAULT_DISCONNECT_GRACE_MS = 180_000L;

  public enum RaidEventType {
    JOINED, LEFT, KICKED, EDITED, PARTY_CHANGED, LEADER_CHANGED,
    STARTED, STAGE_ADVANCED, CLEARED, FAILED, DISBANDED, DELAY_REJOINED, INVITED
  }

  public record RaidEvent(
      RaidEventType type, int raidSerial, int actorId, int targetId,
      String detail, long timestampMs) {}

  @FunctionalInterface
  public interface RaidEventListener {
    void onEvent(RaidEvent event);
  }

  private static final RaidEventListener NOOP_LISTENER = event -> {};
  private static volatile RaidEventListener eventListener = NOOP_LISTENER;

  private RaidInstanceService() {}

  public record RaidSummary(
      int raidSerial, String title, String regionId, int leaderId,
      String state, int currentPhase, int maxPhases, int memberCount) {}

  public record RaidLootGrant(int characterId, long goldReward, long diaReward, String itemId) {}

  public record RaidClearOutcome(
      int raidSerial, String regionId, String weekKey, List<RaidLootGrant> grants,
      List<Integer> lockedOutMembers) {}

  public record StageEntry(
      int phaseNumber, String stageId, int stageState, int progressPoint, long updatedAtMs) {}

  public record StageStateSnapshot(
      int raidSerial, int currentPhase, int maxPhases, int progressPoint,
      String state, long stageStateStartTimeMs, List<StageEntry> stages) {}

  public static void setEventListener(RaidEventListener listener) {
    eventListener = listener == null ? NOOP_LISTENER : listener;
  }

  public static RaidEventListener eventListener() {
    return eventListener;
  }

  private static void emitEvent(
      RaidEventType type, int raidSerial, int actorId, int targetId, String detail) {
    eventListener.onEvent(new RaidEvent(
        type, raidSerial, actorId, targetId, detail == null ? "" : detail, System.currentTimeMillis()));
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
    if (dao == null || leaderId <= 0 || regionId == null || regionId.isBlank()) {
      return 0;
    }
    String safeTitle = title == null || title.isBlank() ? regionId + "-Raid" : title.trim();
    int phases = Math.max(1, maxPhases);
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (RaidInstanceStore.findActiveRaid(conn, leaderId) > 0
          || RaidInstanceStore.isLockedOut(conn, leaderId, regionId, weekKey(Instant.now()))) {
        return 0;
      }
      long now = System.currentTimeMillis();
      String sql = "INSERT INTO raid_instance(title,region_id,leader_id,leader_account_id,"
          + "state,current_phase,max_phases,is_recruit,progress_point,created_at,updated_at) "
          + "VALUES(?,?,?,?,'RECRUITING',0,?,1,0,?,?)";
      int serial = 0;
      try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, safeTitle);
        ps.setString(2, regionId);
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
      RaidInstanceStore.insertMember(conn, serial, leaderId, leaderAccountId, leaderName, 1, lvl, now, true);
      return serial;
    });
  }

  public static boolean joinRaid(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return false;
    }
    boolean joined = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      String region = RaidInstanceStore.loadRecruitingRegion(conn, raidSerial);
      if (region.isEmpty() || RaidInstanceStore.isLockedOut(conn, characterId, region, weekKey)) {
        return false;
      }
      if (RaidInstanceStore.isMember(conn, raidSerial, characterId)) {
        return true;
      }
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
        return false;
      }
      int cap = resolveMaxMembers(region);
      if (RaidInstanceStore.countMembers(conn, raidSerial) >= cap) {
        return false;
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      long now = System.currentTimeMillis();
      RaidInstanceStore.insertMember(conn, raidSerial, characterId, accountId, playerName, classType, lvl, now);
      return true;
    });
    if (joined) {
      emitEvent(RaidEventType.JOINED, raidSerial, characterId, characterId, playerName);
    }
    return joined;
  }

  public static boolean startRaid(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey) {
    if (dao == null || raidSerial <= 0 || actorId <= 0) {
      return false;
    }
    boolean started = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.startRaid(conn, raidSerial, actorId, weekKey, System.currentTimeMillis());
    });
    if (started) {
      emitEvent(RaidEventType.STARTED, raidSerial, actorId, 0, weekKey);
    }
    return started;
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
    return advancePhase(dao, raidSerial, progressDelta, "");
  }

  private static int advancePhase(
      P12WaveStateDao dao, int raidSerial, int progressDelta, String stageId) {
    if (dao == null || raidSerial <= 0) {
      return -1;
    }
    int nextPhase = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int current = 0;
      int max = 0;
      String state = "";
      int progress = 0;
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT current_phase, max_phases, state, progress_point FROM raid_instance WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return -1;
          }
          current = rs.getInt(1);
          max = rs.getInt(2);
          state = rs.getString(3);
          progress = rs.getInt(4);
        }
      }
      if (!"IN_PROGRESS".equals(state)) {
        return -1;
      }
      int delta = Math.max(0, progressDelta);
      int next = current < max ? current + 1 : max;
      long now = System.currentTimeMillis();
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE raid_instance SET current_phase=?, progress_point=progress_point+?, "
              + "updated_at=? WHERE raid_serial=?")) {
        up.setInt(1, next);
        up.setInt(2, delta);
        up.setLong(3, now);
        up.setInt(4, raidSerial);
        up.executeUpdate();
      }
      int completedPhase = Math.max(1, current);
      RaidInstanceStore.upsertStageState(conn, raidSerial, completedPhase, stageId, 2, progress + delta, now);
      if (next > completedPhase) {
        RaidInstanceStore.upsertStageState(conn, raidSerial, next, "", 1, progress + delta, now);
      }
      return next;
    });
    if (nextPhase > 0) {
      emitEvent(RaidEventType.STAGE_ADVANCED, raidSerial, 0, nextPhase, stageId);
    }
    return nextPhase;
  }

  public static boolean recordCombatDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    return recordMemberDamage(dao, raidSerial, characterId, damage);
  }

  public static StageStateSnapshot completeCurrentStage(
      P12WaveStateDao dao, int raidSerial, String stageId, int progressDelta) {
    int next = advancePhase(dao, raidSerial, Math.max(1, progressDelta), stageId);
    if (next < 0) {
      return null;
    }
    return syncStageStates(dao, raidSerial);
  }

  public static RaidClearOutcome settleCombatClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    RaidClearOutcome outcome = completeRaidClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId);
    emitEvent(RaidEventType.CLEARED, raidSerial, 0, 0, outcome.regionId());
    return outcome;
  }

  public static StageStateSnapshot syncStageStates(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        return null;
      }
      return readStageStateSnapshot(conn, raidSerial);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to sync raid stage states", failure);
    }
  }

  private static StageStateSnapshot readStageStateSnapshot(Connection conn, int raidSerial)
      throws SQLException {
    RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
    if (detail == null) {
      return null;
    }
    List<RaidInstanceStore.StageStateRecord> rows = RaidInstanceStore.loadStageStates(conn, raidSerial);
    List<StageEntry> entries = new ArrayList<>(rows.size());
    long latestTs = detail.updatedAt();
    for (var row : rows) {
      entries.add(new StageEntry(
          row.phaseNumber(), row.stageId(), row.stageState(), row.progressPoint(), row.updatedAt()));
      if (row.updatedAt() > latestTs) {
        latestTs = row.updatedAt();
      }
    }
    return new StageStateSnapshot(
        detail.raidSerial(), detail.currentPhase(), detail.maxPhases(),
        detail.progressPoint(), detail.state(), latestTs, List.copyOf(entries));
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

  // Note: preserves existing wallet ledger; authoritative RewardInventory migration belongs to a separate cross-boundary wave.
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
    boolean ok = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.failRaid(conn, raidSerial, System.currentTimeMillis());
    });
    if (ok) {
      emitEvent(RaidEventType.FAILED, raidSerial, 0, 0, "");
    }
    return ok;
  }

  public static boolean failRaid(P12WaveStateDao dao, int raidSerial, int actorId) {
    if (dao == null || raidSerial <= 0 || actorId <= 0) {
      return false;
    }
    boolean ok = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.failRaidByLeader(conn, raidSerial, actorId, System.currentTimeMillis());
    });
    if (ok) {
      emitEvent(RaidEventType.FAILED, raidSerial, actorId, 0, "");
    }
    return ok;
  }

  public static boolean markMemberDelayed(
      P12WaveStateDao dao, int raidSerial, int characterId, long logoutTimeMs) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return false;
    }
    long ts = logoutTimeMs > 0L ? logoutTimeMs : System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.markMemberDelayed(conn, raidSerial, characterId, ts);
    });
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    String account = session != null && session.account() != null ? session.account() : "";
    long accountId = Math.max(0L, characterId);
    if (handleReadOnlyQueries(dao, characterId, op, body, overrides)) {
      return;
    }
    if (op == OP_CREATE_RAID) {
      handleCreateRaidPacket(dao, characterId, accountId, account, body, overrides);
      return;
    }
    if (handleRecruitmentPackets(dao, characterId, accountId, account, op, body, overrides)) {
      return;
    }
    if (handleManagementPackets(dao, characterId, accountId, account, op, body, overrides)) {
      return;
    }
    handleMemberAndLifecyclePacket(dao, characterId, accountId, account, op, overrides);
  }

  private static boolean handleReadOnlyQueries(
      P12WaveStateDao dao, int characterId, int op, byte[] body, Map<String, Object> overrides) {
    if (op == OP_REQ_RAID_LIST) {
      List<RaidSummary> raids = listRaidsReadOnly(dao, 50);
      overrides.put("IsSuccess", true);
      overrides.put("CurrentPage", 1L);
      overrides.put("TotalPage", raids.isEmpty() ? 0 : 1);
      return true;
    }
    if (op == OP_REQ_JOIN_LIST) {
      handleRequestJoinList(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_REG_JOIN_LIST) {
      handleRegisterJoinList(dao, body, overrides);
      return true;
    }
    if (op == OP_REQ_SIMPLE_INFO) {
      handleRequestSimpleInfo(dao, characterId, body, overrides);
      return true;
    }
    return false;
  }

  private static void handleCreateRaidPacket(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    String title = PvpPacketHandler.tryReadWideString(body, 0);
    String regionArg = readSecondWideString(body);
    SoloRaidDirector.RegionMetadata meta = SoloRaidDirector.resolveRegionMetadata(
        regionArg.isEmpty() ? "RgRd01" : regionArg);
    int serial = createRaid(dao, characterId, accountId, account, title, meta.regionId(), meta.maxPhases());
    overrides.put("RaidSerial", serial);
    overrides.put("Serial", serial);
    overrides.put("Title", title.isEmpty() ? meta.regionId() + "-Raid" : title);
    overrides.put("RegionId", meta.regionId());
    overrides.put("IsRecruit", serial > 0);
    overrides.put("StepNumber", (long) meta.maxPhases());
    overrides.put("Result", serial > 0 ? 0 : 1);
    overrides.put("ConditionResult", 0);
  }

  private static void handleRequestJoinList(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int raidSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    int page = body.length >= 8 ? Math.max(1, (int) new PacketReader(body, 4).u32()) : 1;
    if (raidSerial <= 0 && characterId > 0) {
      raidSerial = findActiveRaidReadOnly(dao, characterId);
    }
    if (raidSerial <= 0) {
      overrides.put("Result", 1);
      overrides.put("RequesterCount", 0);
      return;
    }
    var paged = P12RaidQueries.listJoinRequestersReadOnly(dao, raidSerial, "", page, 20);
    overrides.put("Result", paged.tablePresent() ? 0 : 1);
    overrides.put("Requesters", encodeRequestersPayload(paged.items()));
    overrides.put("RequesterCount", paged.totalCount());
    overrides.put("CurrentPage", (long) paged.currentPage());
    overrides.put("TotalPage", paged.totalPages());
  }

  private static void handleRegisterJoinList(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    String regionId = "";
    int page = 1;
    if (body.length >= 2) {
      Object[] parsed = RoleListBuilder.readWstr(body, 0);
      regionId = parsed[0] instanceof String text ? text.trim() : "";
      int nextOffset = parsed[1] instanceof Integer off ? off : body.length;
      if (body.length >= nextOffset + 4) {
        page = Math.max(1, (int) new PacketReader(body, nextOffset).u32());
      }
    }
    var paged = P12RaidQueries.listJoinRequestersReadOnly(dao, 0, regionId, page, 20);
    overrides.put("IsSuccess", paged.tablePresent());
    overrides.put("Requesters", encodeRequestersPayload(paged.items()));
    overrides.put("RequesterCount", paged.totalCount());
    overrides.put("CurrentPage", (long) paged.currentPage());
    overrides.put("TotalPage", paged.totalPages());
  }

  private static boolean handleRecruitmentPackets(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      int op, byte[] body, Map<String, Object> overrides) {
    if (op == OP_REG_REQUESTER) {
      handleRegisterRequester(dao, characterId, accountId, account, body, overrides);
      return true;
    }
    if (op == OP_UNREG_REQUESTER) {
      handleUnregisterRequester(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_REQ_JOIN_RAID) {
      handleRequestJoinRaid(dao, characterId, accountId, account, body, overrides);
      return true;
    }
    if (op == OP_INVITE_REQUESTER) {
      handleInviteRequester(dao, characterId, accountId, account, body, overrides);
      return true;
    }
    if (op == OP_ANSWER_JOIN) {
      handleAnswerJoinRaid(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_ANSWER_REQUESTER) {
      handleAnswerRequesterInvite(dao, characterId, accountId, account, body, overrides);
      return true;
    }
    return false;
  }

  private static void handleRegisterRequester(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    String regionId = PvpPacketHandler.tryReadWideString(body, 0);
    if (characterId <= 0 || regionId.isEmpty()) {
      overrides.put("Result", 1);
      overrides.put("RegionId", "");
      return;
    }
    int classType = readTrailingIntAfterWstr(body, 1);
    String wk = weekKey(Instant.now());
    boolean ok = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0
          || RaidInstanceStore.isLockedOut(conn, characterId, regionId, wk)) {
        return false;
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.upsertJoinRequester(
          conn, 0, characterId, accountId, account, regionId, lvl, classType, System.currentTimeMillis());
      return true;
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RegionId", ok ? regionId : "");
  }

  private static void handleUnregisterRequester(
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

  private static void handleRequestJoinRaid(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    int raidSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    int classType = body.length >= 8 ? (int) new PacketReader(body, 4).u32() : 1;
    if (characterId <= 0 || raidSerial <= 0) {
      overrides.put("RaidSerial", raidSerial);
      overrides.put("Result", 1);
      overrides.put("ConditionResult", 1);
      return;
    }
    String wk = weekKey(Instant.now());
    RaidInstanceStore.RaidDetail detail = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.RaidDetail raid = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
      if (raid == null || !"RECRUITING".equals(raid.state()) || !raid.isRecruit()) {
        return null;
      }
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0
          || RaidInstanceStore.isLockedOut(conn, characterId, raid.regionId(), wk)) {
        return null;
      }
      if (RaidInstanceStore.countMembers(conn, raidSerial) >= resolveMaxMembers(raid.regionId())) {
        return null;
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.upsertJoinRequester(
          conn, raidSerial, characterId, accountId, account, raid.regionId(),
          lvl, classType, System.currentTimeMillis());
      return raid;
    });
    overrides.put("RaidSerial", raidSerial);
    overrides.put("Result", detail != null ? 0 : 1);
    overrides.put("ConditionResult", detail != null ? 0 : 1);
    overrides.put("PlayerId", account);
    overrides.put("OidPlayer", (long) characterId);
    overrides.put("OidAccount", accountId);
    overrides.put("ClassType", classType);
    if (detail != null) {
      overrides.put("RegionId", detail.regionId());
      overrides.put("CurrentStep", (long) detail.currentPhase());
    }
  }

  private static void handleInviteRequester(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (leaderId <= 0 || targetId <= 0 || targetId == leaderId) {
      overrides.put("Result", 1);
      overrides.put("ConditionResult", 1);
      return;
    }
    String wk = weekKey(Instant.now());
    RaidInstanceStore.RaidDetail raid = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, leaderId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != leaderId || !"RECRUITING".equals(detail.state())) {
        return null;
      }
      RaidInstanceStore.RequesterRecord seeker = RaidInstanceStore.loadJoinRequester(conn, 0, targetId);
      if (seeker == null) {
        seeker = RaidInstanceStore.loadJoinRequester(conn, active, targetId);
      }
      if (seeker == null || RaidInstanceStore.findActiveRaid(conn, targetId) > 0
          || RaidInstanceStore.isLockedOut(conn, targetId, detail.regionId(), wk)) {
        return null;
      }
      if (RaidInstanceStore.countMembers(conn, active) >= resolveMaxMembers(detail.regionId())) {
        return null;
      }
      long now = System.currentTimeMillis();
      RaidInstanceStore.upsertJoinInvite(
          conn, active, targetId, leaderId, leaderAccountId, leaderName,
          detail.regionId(), now, now + INVITE_TTL_MS);
      return detail;
    });
    if (raid != null) {
      emitEvent(RaidEventType.INVITED, raid.raidSerial(), leaderId, targetId, raid.regionId());
    }
    overrides.put("RaidSerial", raid != null ? raid.raidSerial() : 0);
    overrides.put("Result", raid != null ? 0 : 1);
    overrides.put("ConditionResult", raid != null ? 0 : 1);
    overrides.put("PlayerId", leaderName);
    overrides.put("OidPlayer", (long) leaderId);
    overrides.put("OidAccount", leaderAccountId);
    if (raid != null) {
      overrides.put("RegionId", raid.regionId());
      overrides.put("CurrentStep", (long) raid.currentPhase());
    }
  }

  private static void handleAnswerJoinRaid(
      P12WaveStateDao dao, int leaderId, byte[] body, Map<String, Object> overrides) {
    int[] parsed = readTargetAndFlag(body);
    int targetId = parsed[0];
    int answerType = parsed[1];
    if (leaderId <= 0 || targetId <= 0 || answerType < 0) {
      overrides.put("Result", 1);
      return;
    }
    boolean accept = answerType != 0;
    RaidInstanceStore.RequesterRecord req = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, leaderId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != leaderId || !"RECRUITING".equals(detail.state())) {
        return null;
      }
      RaidInstanceStore.RequesterRecord found = RaidInstanceStore.loadJoinRequester(conn, active, targetId);
      if (found != null && !accept) {
        RaidInstanceStore.deleteJoinRequesterCount(conn, targetId, active);
      }
      return found;
    });
    if (req == null) {
      overrides.put("Result", 1);
      return;
    }
    if (!accept) {
      overrides.put("Result", 0);
      overrides.put("AnswerType", 0);
      overrides.put("RaidSerial", req.raidSerial());
      overrides.put("AcceptedOidPlayer", 0L);
      return;
    }
    String wk = weekKey(Instant.now());
    boolean joined = joinRaid(
        dao, req.raidSerial(), req.characterId(), req.accountId(), req.playerName(), req.classType(), wk);
    if (!joined) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", req.raidSerial());
      return;
    }
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.deleteJoinRequester(conn, req.characterId());
      RaidInstanceStore.deleteAllInvitesForCharacter(conn, req.characterId());
      return null;
    });
    overrides.put("Result", 0);
    overrides.put("AnswerType", 1);
    overrides.put("RaidSerial", req.raidSerial());
    overrides.put("AcceptedOidPlayer", (long) req.characterId());
    overrides.put("OidPlayer", (long) req.characterId());
    overrides.put("OidAccount", req.accountId());
    overrides.put("PlayerId", req.playerName());
    overrides.put("ClassType", req.classType());
    overrides.put("Level", (long) req.level());
    overrides.put("MemberState", 1);
  }

  private static void handleAnswerRequesterInvite(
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
    int[] classHolder = {1};
    RaidInstanceStore.InviteRecord invite = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.InviteRecord found = RaidInstanceStore.loadJoinInvite(conn, raidSerial, characterId);
      if (found == null || !"PENDING".equals(found.status())) {
        return null;
      }
      if (found.expiresAt() < now) {
        RaidInstanceStore.deleteJoinInvite(conn, raidSerial, characterId);
        return null;
      }
      RaidInstanceStore.RequesterRecord seeker = RaidInstanceStore.loadJoinRequester(conn, 0, characterId);
      if (seeker != null) {
        classHolder[0] = seeker.classType();
      }
      if (!accept) {
        RaidInstanceStore.deleteJoinInvite(conn, raidSerial, characterId);
      }
      return found;
    });
    if (invite == null) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", raidSerial);
      return;
    }
    if (!accept) {
      overrides.put("Result", 0);
      overrides.put("AnswerType", 0);
      overrides.put("RaidSerial", raidSerial);
      overrides.put("AnswerPlayerId", account);
      return;
    }
    String wk = weekKey(Instant.now());
    boolean joined = joinRaid(dao, raidSerial, characterId, accountId, account, classHolder[0], wk);
    if (!joined) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", raidSerial);
      return;
    }
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.deleteJoinRequester(conn, characterId);
      RaidInstanceStore.deleteAllInvitesForCharacter(conn, characterId);
      return null;
    });
    overrides.put("Result", 0);
    overrides.put("AnswerType", 1);
    overrides.put("RaidSerial", raidSerial);
    overrides.put("AcceptedOidPlayer", (long) characterId);
    overrides.put("OidPlayer", (long) characterId);
    overrides.put("OidAccount", accountId);
    overrides.put("PlayerId", account);
    overrides.put("AnswerPlayerId", account);
    overrides.put("ClassType", classHolder[0]);
    overrides.put("MemberState", 1);
  }

  private static boolean handleManagementPackets(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      int op, byte[] body, Map<String, Object> overrides) {
    if (op == OP_EDIT_RAID) {
      handleEditRaid(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_CHANGE_LEADER) {
      handleChangeLeader(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_SET_RAID_PARTY) {
      handleSetRaidParty(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_KICK_MEMBER) {
      handleKickMember(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_ANSWER_KICK) {
      handleAnswerKick(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_CANCEL_KICK) {
      handleCancelKick(dao, characterId, overrides);
      return true;
    }
    if (op == OP_REMOVE_TIMEOUT) {
      handleRemoveTimeoutMembers(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_AUTO_JOIN_DELAY) {
      handleAutoJoinDelay(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_UPDATE_MEMBER_INFO) {
      handleUpdateMemberInfo(dao, characterId, body, overrides);
      return true;
    }
    return false;
  }

  private static void handleEditRaid(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    String title = PvpPacketHandler.tryReadWideString(body, 0);
    if (actorId <= 0 || title.isEmpty() || title.length() > MAX_TITLE_LENGTH) {
      overrides.put("Result", 1);
      overrides.put("Title", "");
      overrides.put("IsRecruit", false);
      return;
    }
    boolean isRecruit = readTrailingBoolAfterWstr(body, true);
    int updatedRaid = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      boolean ok = RaidInstanceStore.editRaid(
          conn, active, actorId, title, isRecruit, System.currentTimeMillis());
      return ok ? active : 0;
    });
    if (updatedRaid > 0) {
      emitEvent(RaidEventType.EDITED, updatedRaid, actorId, 0, title);
    }
    overrides.put("Result", updatedRaid > 0 ? 0 : 1);
    overrides.put("Title", updatedRaid > 0 ? title : "");
    overrides.put("IsRecruit", updatedRaid > 0 && isRecruit);
  }

  private static void handleChangeLeader(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("ChangeLeaderOidAccount", 0L);
      return;
    }
    long[] out = {0L, -1L};
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != actorId) {
        return null;
      }
      RaidInstanceStore.MemberDetail target = RaidInstanceStore.loadMemberDetail(conn, active, targetId);
      if (target == null) {
        return null;
      }
      RaidInstanceStore.transferLeader(
          conn, active, new RaidInstanceStore.NextLeader(target.characterId(), target.accountId()),
          System.currentTimeMillis());
      out[0] = active;
      out[1] = target.accountId();
      return null;
    });
    boolean ok = out[0] > 0L;
    if (ok) {
      emitEvent(RaidEventType.LEADER_CHANGED, (int) out[0], actorId, targetId, "");
    }
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RaidSerial", (int) out[0]);
    overrides.put("ChangeLeaderOidAccount", ok ? out[1] : 0L);
  }

  private static void handleSetRaidParty(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int[] parsed = readTargetAndFlag(body);
    int targetId = parsed[0];
    int partyIndex = parsed[1];
    if (actorId <= 0 || targetId <= 0 || partyIndex < 0 || partyIndex > MAX_PARTY_INDEX) {
      overrides.put("Result", 1);
      overrides.put("NewPartyType", 0L);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int updatedRaid = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != actorId) {
        return 0;
      }
      return RaidInstanceStore.setMemberParty(conn, active, targetId, partyIndex) ? active : 0;
    });
    if (updatedRaid > 0) {
      emitEvent(RaidEventType.PARTY_CHANGED, updatedRaid, actorId, targetId, String.valueOf(partyIndex));
    }
    overrides.put("Result", updatedRaid > 0 ? 0 : 1);
    overrides.put("NewPartyType", updatedRaid > 0 ? (long) partyIndex : 0L);
    overrides.put("OidPlayer", updatedRaid > 0 ? (long) targetId : 0L);
  }

  private static void handleKickMember(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      overrides.put("Result", 1);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int[] outcome = {0, 0}; // [raidSerial, kickedDirectly(1)/voteStarted(2)]
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() == targetId
          || !RaidInstanceStore.isMember(conn, active, targetId)) {
        return null;
      }
      if ("RECRUITING".equals(detail.state())) {
        if (detail.leaderId() != actorId) {
          return null;
        }
        RaidInstanceStore.removeMember(conn, active, targetId);
        outcome[0] = active;
        outcome[1] = 1;
        return null;
      }
      if (!"IN_PROGRESS".equals(detail.state())) {
        return null;
      }
      long now = System.currentTimeMillis();
      RaidInstanceStore.KickVoteRecord existing = RaidInstanceStore.loadKickVote(conn, active);
      if (existing != null && existing.expiresAt() > now) {
        return null;
      }
      if (existing != null) {
        RaidInstanceStore.deleteKickVote(conn, active);
      }
      int eligibleVoters = Math.max(1, RaidInstanceStore.countMembers(conn, active) - 1);
      if (2 > eligibleVoters) {
        RaidInstanceStore.removeMember(conn, active, targetId);
        outcome[0] = active;
        outcome[1] = 1;
        return null;
      }
      RaidInstanceStore.upsertKickVote(
          conn, active, actorId, targetId, String.valueOf(actorId), "", now, now + KICK_VOTE_TTL_MS);
      outcome[0] = active;
      outcome[1] = 2;
      return null;
    });
    if (outcome[1] == 1) {
      emitEvent(RaidEventType.KICKED, outcome[0], actorId, targetId, "direct");
    }
    overrides.put("Result", outcome[0] > 0 ? 0 : 1);
    overrides.put("OidPlayer", outcome[0] > 0 ? (long) targetId : 0L);
  }

  private static void handleAnswerKick(
      P12WaveStateDao dao, int voterId, byte[] body, Map<String, Object> overrides) {
    if (voterId <= 0 || body.length < 1) {
      overrides.put("Result", 1);
      overrides.put("VoteResult", 0);
      overrides.put("OidPlayer", 0L);
      return;
    }
    boolean approve = body[0] != 0;
    int[] res = {0, 0, 0}; // [ok, voteResult(0=pending,1=passed,2=rejected), targetId]
    int[] raidHolder = {0};
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, voterId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.KickVoteRecord vote = RaidInstanceStore.loadKickVote(conn, active);
      long now = System.currentTimeMillis();
      if (vote == null) {
        return null;
      }
      if (vote.expiresAt() <= now) {
        RaidInstanceStore.deleteKickVote(conn, active);
        return null;
      }
      if (voterId == vote.targetId()) {
        return null;
      }
      Set<Integer> yes = parseVoterIds(vote.yesVoters());
      Set<Integer> no = parseVoterIds(vote.noVoters());
      if (yes.contains(voterId) || no.contains(voterId)) {
        return null;
      }
      if (approve) {
        yes.add(voterId);
      } else {
        no.add(voterId);
      }
      int eligible = Math.max(1, RaidInstanceStore.countMembers(conn, active) - 1);
      raidHolder[0] = active;
      res[0] = 1;
      res[2] = vote.targetId();
      if (yes.size() * 2 > eligible) {
        RaidInstanceStore.removeMember(conn, active, vote.targetId());
        RaidInstanceStore.deleteKickVote(conn, active);
        res[1] = 1;
      } else if (no.size() * 2 >= eligible) {
        RaidInstanceStore.deleteKickVote(conn, active);
        res[1] = 2;
      } else {
        RaidInstanceStore.upsertKickVote(
            conn, active, vote.initiatorId(), vote.targetId(),
            joinVoterIds(yes), joinVoterIds(no), vote.startedAt(), vote.expiresAt());
        res[1] = 0;
      }
      return null;
    });
    if (res[0] == 1 && res[1] == 1) {
      emitEvent(RaidEventType.KICKED, raidHolder[0], voterId, res[2], "vote");
    }
    overrides.put("Result", res[0] == 1 ? 0 : 1);
    overrides.put("VoteResult", res[1]);
    overrides.put("OidPlayer", (long) res[2]);
  }

  private static void handleCancelKick(
      P12WaveStateDao dao, int actorId, Map<String, Object> overrides) {
    if (actorId <= 0) {
      overrides.put("Result", 1);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int targetId = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      RaidInstanceStore.KickVoteRecord vote = RaidInstanceStore.loadKickVote(conn, active);
      if (detail == null || vote == null) {
        return 0;
      }
      if (vote.initiatorId() != actorId && detail.leaderId() != actorId) {
        return 0;
      }
      RaidInstanceStore.deleteKickVote(conn, active);
      return vote.targetId();
    });
    overrides.put("Result", targetId > 0 ? 0 : 1);
    overrides.put("OidPlayer", (long) targetId);
  }

  private static void handleRemoveTimeoutMembers(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    if (actorId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      return;
    }
    long thresholdMs = DEFAULT_DISCONNECT_GRACE_MS;
    if (body.length >= 8) {
      thresholdMs = Math.max(1L, new PacketReader(body).u64());
    } else if (body.length >= 4) {
      thresholdMs = Math.max(1L, new PacketReader(body).u32());
    }
    long cutoffMs = System.currentTimeMillis() - thresholdMs;
    int[] raidHolder = {0};
    List<Integer> removed = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return null;
      }
      raidHolder[0] = active;
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      List<Integer> timedOut = RaidInstanceStore.loadTimedOutMemberIds(conn, active, cutoffMs);
      if (detail == null || timedOut.isEmpty()) {
        return List.of();
      }
      boolean leaderRemoved = false;
      for (int id : timedOut) {
        RaidInstanceStore.removeMember(conn, active, id);
        if (id == detail.leaderId()) {
          leaderRemoved = true;
        }
      }
      if (leaderRemoved) {
        long now = System.currentTimeMillis();
        RaidInstanceStore.NextLeader next = RaidInstanceStore.findNextMember(conn, active);
        if (next != null) {
          RaidInstanceStore.transferLeader(conn, active, next, now);
        } else if ("IN_PROGRESS".equals(detail.state())) {
          RaidInstanceStore.failRaidInTx(conn, active, now);
        } else {
          RaidInstanceStore.disbandRaid(conn, active, now);
        }
      }
      return timedOut;
    });
    if (removed == null) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("RemovedCount", 0);
      return;
    }
    List<byte[]> encodedIds = new ArrayList<>(removed.size());
    for (int id : removed) {
      PacketWriter w = new PacketWriter();
      w.u64(id);
      encodedIds.add(w.toByteArray());
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidHolder[0]);
    overrides.put("TimeoutMembers", P12BinaryWireCodec.ContainerPayload.arrayOf(encodedIds, 0));
    overrides.put("RemovedCount", removed.size());
  }

  private static void handleAutoJoinDelay(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int reqSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    long now = System.currentTimeMillis();
    int rejoinedSerial = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findDelayedActiveRaid(conn, characterId, reqSerial);
      if (active <= 0) {
        return 0;
      }
      RaidInstanceStore.MemberDetail member = RaidInstanceStore.loadMemberDetail(conn, active, characterId);
      if (member == null || !member.isDelayed()) {
        return 0;
      }
      if (member.logoutTimeMs() > 0L && (now - member.logoutTimeMs()) > DEFAULT_DISCONNECT_GRACE_MS) {
        return 0;
      }
      return RaidInstanceStore.restoreDelayedMember(conn, active, characterId) ? active : 0;
    });
    if (rejoinedSerial > 0) {
      emitEvent(RaidEventType.DELAY_REJOINED, rejoinedSerial, characterId, characterId, "");
    }
    overrides.put("Result", rejoinedSerial > 0 ? 0 : 1);
    overrides.put("RaidSerial", rejoinedSerial);
    overrides.put("OidPlayer", rejoinedSerial > 0 ? (long) characterId : 0L);
  }

  private static void handleRequestSimpleInfo(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int reqSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        return;
      }
      int targetSerial = reqSerial > 0 ? reqSerial : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (targetSerial <= 0) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        return;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, targetSerial);
      if (detail == null) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        return;
      }
      List<RaidInstanceStore.MemberDetail> members = RaidInstanceStore.loadMembers(conn, targetSerial);
      overrides.put("Result", 0);
      overrides.put("Serial", detail.raidSerial());
      overrides.put("Title", detail.title());
      overrides.put("Members", encodeMembersPayload(members));
      overrides.put("MemberCount", members.size());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid simple info", failure);
    }
  }

  private static void handleUpdateMemberInfo(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("MemberCount", 0);
      return;
    }
    int level = -1;
    long villageDps = -1L;
    int overPower = -1;
    Boolean isReady = null;
    Boolean inWaiting = null;
    if (body.length >= 16) {
      PacketReader r = new PacketReader(body);
      level = (int) r.u32();
      villageDps = r.u64();
      overPower = (int) r.u32();
      if (r.remaining() >= 1) {
        isReady = r.u8() != 0;
      }
      if (r.remaining() >= 1) {
        inWaiting = r.u8() != 0;
      }
    }
    final int fLevel = level;
    final long fDps = villageDps;
    final int fOverPower = overPower;
    final Boolean fReady = isReady;
    final Boolean fWaiting = inWaiting;
    int[] raidHolder = {0};
    List<RaidInstanceStore.MemberDetail> members = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return null;
      }
      raidHolder[0] = active;
      int resolvedLevel = fLevel > 0 ? fLevel : RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.updateMemberProfile(
          conn, active, characterId, resolvedLevel, fDps, fOverPower, fReady, fWaiting);
      return RaidInstanceStore.loadMembers(conn, active);
    });
    if (members == null) {
      overrides.put("Result", 1);
      overrides.put("MemberCount", 0);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidHolder[0]);
    overrides.put("UpdateMemberInfos", encodeMembersPayload(members));
    overrides.put("MemberCount", members.size());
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
    if (active > 0 && applied[0] && op == OP_LEAVE_RAID) {
      emitEvent(RaidEventType.LEFT, active, characterId, characterId, "");
    }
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
    StageStateSnapshot[] stageSnap = {null};
    int[] raidHolder = {0};
    boolean ok = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return false;
      }
      raidHolder[0] = active;
      long now = System.currentTimeMillis();
      if (op == OP_START_RAID) {
        RaidInstanceStore.ensureSchema(conn);
        RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
        if (detail == null || detail.leaderId() != characterId
            || RaidInstanceStore.hasAnyLockedMember(conn, active, detail.regionId(), wk)) {
          return false;
        }
        return RaidInstanceStore.startRaid(conn, active, characterId, wk, now);
      }
      if (op == OP_RAID_FAIL) {
        return RaidInstanceStore.failRaidByLeader(conn, active, characterId, now);
      }
      if (!RaidInstanceStore.hasLeaderStageProgress(conn, active, characterId)) {
        return false;
      }
      stageSnap[0] = readStageStateSnapshot(conn, active);
      return stageSnap[0] != null;
    });
    if (op == OP_RAID_FAIL) {
      if (ok) {
        emitEvent(RaidEventType.FAILED, raidHolder[0], characterId, 0, "");
      }
      overrides.put("IsSuccess", ok);
      return;
    }
    if (op == OP_START_RAID && ok) {
      emitEvent(RaidEventType.STARTED, raidHolder[0], characterId, 0, wk);
    }
    overrides.put("Result", ok ? 0 : 1);
    if (op == OP_UPDATE_STAGE_STATE) {
      if (!ok) {
        overrides.put("zenith.suppressUnresolvedReply", true);
      } else {
        StageStateSnapshot snap = stageSnap[0];
        overrides.put("RaidSerial", snap.raidSerial());
        overrides.put("CurrentPhase", snap.currentPhase());
        overrides.put("MaxPhases", snap.maxPhases());
        overrides.put("ProgressPoint", snap.progressPoint());
        overrides.put("StageStateStartTime", snap.stageStateStartTimeMs());
        overrides.put("ChangeStateStageList", encodeStageStatesPayload(snap.stages()));
      }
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
    RaidInstanceStore.deleteAllInvitesForCharacter(conn, characterId);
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
    if ("RECRUITING".equals(info.state())) {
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
    return false;
  }

  private static int resolveMaxMembers(String regionId) {
    SoloRaidDirector.RegionMetadata meta = SoloRaidDirector.resolveRegionMetadata(regionId);
    return Math.max(1, Math.min(MAX_RAID_MEMBERS, meta.maxMembers()));
  }

  private static int findActiveRaidReadOnly(P12WaveStateDao dao, int characterId) {
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn) || !PvpMatchService.hasTable(conn, "raid_member")) {
        return 0;
      }
      return RaidInstanceStore.findActiveRaid(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect active raid", failure);
    }
  }

  private static int readTargetId(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    PacketReader r = new PacketReader(body);
    return body.length >= 8 ? (int) r.u64() : (int) r.u32();
  }

  private static int[] readTargetAndFlag(byte[] body) {
    if (body == null || body.length < 8) {
      return new int[] {0, -1};
    }
    PacketReader r = new PacketReader(body);
    int target = body.length >= 12 ? (int) r.u64() : (int) r.u32();
    int flag = (int) r.u32();
    return new int[] {target, flag};
  }

  private static String readSecondWideString(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    int next = first[1] instanceof Integer off ? off : body.length;
    return PvpPacketHandler.tryReadWideString(body, next);
  }

  private static int readTrailingIntAfterWstr(byte[] body, int fallback) {
    if (body == null || body.length < 2) {
      return fallback;
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    int next = first[1] instanceof Integer off ? off : body.length;
    return body.length >= next + 4 ? (int) new PacketReader(body, next).u32() : fallback;
  }

  private static boolean readTrailingBoolAfterWstr(byte[] body, boolean fallback) {
    if (body == null || body.length < 2) {
      return fallback;
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    int next = first[1] instanceof Integer off ? off : body.length;
    return body.length >= next + 1 ? body[next] != 0 : fallback;
  }

  private static Set<Integer> parseVoterIds(String raw) {
    Set<Integer> ids = new LinkedHashSet<>();
    if (raw == null || raw.isBlank()) {
      return ids;
    }
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        ids.add(Integer.parseInt(trimmed));
      }
    }
    return ids;
  }

  private static String joinVoterIds(Set<Integer> ids) {
    return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
  }

  private static P12BinaryWireCodec.ContainerPayload encodeRequestersPayload(
      List<P12RaidQueries.JoinRequesterEntry> items) {
    List<byte[]> encoded = new ArrayList<>(items.size());
    for (var req : items) {
      PacketWriter w = new PacketWriter();
      w.bytes(RoleListBuilder.wstr(req.playerName()));
      w.u64(req.characterId());
      w.u64(req.accountId());
      w.u32(req.classType());
      w.u32(req.level());
      w.bytes(RoleListBuilder.wstr(req.regionId()));
      encoded.add(w.toByteArray());
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(encoded, 0);
  }

  private static P12BinaryWireCodec.ContainerPayload encodeMembersPayload(
      List<RaidInstanceStore.MemberDetail> members) {
    List<byte[]> encoded = new ArrayList<>(members.size());
    for (var m : members) {
      PacketWriter w = new PacketWriter();
      w.u64(m.accountId());
      w.u64(m.characterId());
      w.bytes(RoleListBuilder.wstr(m.playerName()));
      w.u32(m.memberState());
      w.u32(m.classType());
      w.u32(m.level());
      w.u64(m.villageDps());
      w.u32(m.partyIndex());
      w.u32(m.overPower());
      w.u8(m.isReady() ? 1 : 0);
      w.u8(m.inWaitingVillage() ? 1 : 0);
      encoded.add(w.toByteArray());
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(encoded, 0);
  }

  private static P12BinaryWireCodec.ContainerPayload encodeStageStatesPayload(
      List<StageEntry> stages) {
    List<byte[]> encoded = new ArrayList<>(stages.size());
    for (var s : stages) {
      PacketWriter w = new PacketWriter();
      w.u32(s.phaseNumber());
      w.bytes(RoleListBuilder.wstr(s.stageId()));
      w.u32(s.stageState());
      w.u32(s.progressPoint());
      w.u64(s.updatedAtMs());
      encoded.add(w.toByteArray());
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(encoded, 0);
  }
}
