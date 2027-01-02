// 【模块职责】提供组队平行迷宫全员准备后的二次权威战力复核、单事务原子扣费与 run_id 路线词缀锁定。
// 【上游入口与下游输出】由组队开本接线调用；依赖 L025ParallelMazeEntryGuard、WriteTxn 与 SessionValuesDao。
// 【线程模型与不变量】所有资源扣减与路线锁写入在单个 BEGIN IMMEDIATE 写事务内完成，任一成员失败全队原子回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】表结构初始化须在事务外调用 ensureSchema；修改扣费顺序后复跑 L025ParallelMazeEntryGuardTest。

package org.jfzr.expansion.l025;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.LongUnaryOperator;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L025PartyMazeAtomicStarter {
  public static final String STATUS_ACTIVE = "ACTIVE";
  public static final String STATUS_COMPLETED = "COMPLETED";
  public static final String STATUS_ABORTED = "ABORTED";

  public static final String CODE_STARTED = "STARTED";
  public static final String CODE_INVALID_REQUEST = "INVALID_PARTY_REQUEST";
  public static final String CODE_MEMBER_NOT_READY = "MEMBER_NOT_READY";
  public static final String CODE_DUPLICATE_MEMBER = "DUPLICATE_PARTY_MEMBER";
  public static final String CODE_ACTIVE_LOCK = "ACTIVE_MAZE_RUN_LOCKED";
  public static final String CODE_INSUFFICIENT_FATIGUE = "INSUFFICIENT_FATIGUE";
  public static final String CODE_INSUFFICIENT_GOLD = "INSUFFICIENT_GOLD";
  public static final String CODE_INSUFFICIENT_TICKET = "INSUFFICIENT_TICKET";

  private static final String CREATE_LOCK_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS l025_party_maze_run_lock("
          + "run_id TEXT PRIMARY KEY,"
          + "party_serial INTEGER NOT NULL,"
          + "stage_id TEXT NOT NULL,"
          + "maze_step INTEGER NOT NULL,"
          + "branch_stage_id TEXT NOT NULL,"
          + "boss_sector_id TEXT NOT NULL,"
          + "initial_sector_id TEXT NOT NULL,"
          + "affix_buffs TEXT NOT NULL,"
          + "member_ids TEXT NOT NULL,"
          + "status TEXT NOT NULL,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)";

  private static final String CREATE_LOCK_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_l025_party_maze_lock_party_status "
          + "ON l025_party_maze_run_lock(party_serial, status)";

  private static final VipEffectsDao.Active NO_VIP =
      new VipEffectsDao.Active(1, "BRONZE", false, Map.of());

  private final Database database;
  private final RandomGenerator random;

  public L025PartyMazeAtomicStarter(Database database) {
    this(database, new SecureRandom());
  }

  public L025PartyMazeAtomicStarter(Database database, RandomGenerator random) {
    this.database = Objects.requireNonNull(database, "database");
    this.random = Objects.requireNonNull(random, "random");
  }

  public record MemberCandidate(
      long characterId,
      String characterName,
      boolean ready,
      VipEffectsDao.Active vip,
      int fatigueCost,
      LocalDate businessDay) {}

  public record PartyStartRequest(
      int partySerial,
      String stageId,
      int requestedStep,
      List<MemberCandidate> members) {
    public PartyStartRequest {
      members = members == null ? List.of() : List.copyOf(members);
    }
  }

  public record LockedRoute(
      String runId,
      int partySerial,
      String stageId,
      int mazeStep,
      String branchStageId,
      String bossSectorId,
      String initialSectorId,
      List<String> affixBuffs,
      String status) {
    public LockedRoute {
      affixBuffs = affixBuffs == null ? List.of() : List.copyOf(affixBuffs);
    }
  }

  public record StartOutcome(
      boolean started,
      String code,
      String detail,
      long failedCharacterId,
      LockedRoute lockedRoute) {}

  /**
   * 幂等初始化迷宫进度表与组队路线锁表，必须在写事务外部调用。
   */
  public static void ensureSchema(Database db) throws SQLException {
    L025ParallelMazeEntryGuard.ensureSchema(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(CREATE_LOCK_TABLE_SQL);
      st.execute(CREATE_LOCK_INDEX_SQL);
    }
  }

  /**
   * 全员 setReady 后执行二次权威战力复核、进度锁校验、单事务全队扣费并写入 run_id 锁定路线与词缀。
   */
  public StartOutcome tryStartAtomic(
      StageReferences.Maze maze,
      PartyStartRequest request,
      LongUnaryOperator authoritativePowerResolver) throws SQLException {
    StartOutcome precheck = validateRequestShape(request, authoritativePowerResolver);
    if (precheck != null) {
      return precheck;
    }
    List<MemberCandidate> ordered = new ArrayList<>(request.members());
    ordered.sort(Comparator.comparingLong(MemberCandidate::characterId));

    try (Connection conn = database.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      LockedRoute activeLock = findActiveRunLock(conn, request.partySerial());
      if (activeLock != null) {
        return failed(CODE_ACTIVE_LOCK, "active run=" + activeLock.runId(), 0L, activeLock);
      }
      VerificationBatch verified = verifyAllMembersLocked(conn, maze, request, ordered, authoritativePowerResolver);
      if (verified.failure() != null) {
        return verified.failure();
      }
      StartOutcome debitFailure = debitAllMembersLocked(conn, ordered, verified.stepRule());
      if (debitFailure != null) {
        return debitFailure;
      }
      LockedRoute locked = persistLockedRoute(conn, maze, request, ordered);
      tx.commit();
      return new StartOutcome(true, CODE_STARTED, "party maze run started", 0L, locked);
    }
  }

  public LockedRoute findActiveRunLock(int partySerial) throws SQLException {
    try (Connection conn = database.open()) {
      return findActiveRunLock(conn, partySerial);
    }
  }

  public boolean updateRunLockStatus(String runId, String newStatus) throws SQLException {
    if (runId == null || runId.isBlank() || newStatus == null || newStatus.isBlank()) {
      return false;
    }
    try (Connection conn = database.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      String sql = "UPDATE l025_party_maze_run_lock SET status=? WHERE run_id=? AND status=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, newStatus);
        ps.setString(2, runId);
        ps.setString(3, STATUS_ACTIVE);
        int updated = ps.executeUpdate();
        tx.commit();
        return updated == 1;
      }
    }
  }

  private record VerificationBatch(ParallelMazeRules.Step stepRule, StartOutcome failure) {}

  private StartOutcome validateRequestShape(
      PartyStartRequest request, LongUnaryOperator powerResolver) {
    if (request == null || powerResolver == null || request.partySerial() <= 0
        || request.stageId() == null || request.stageId().isBlank() || request.members().isEmpty()) {
      return failed(CODE_INVALID_REQUEST, "missing party start parameters", 0L, null);
    }
    Set<Long> seen = new HashSet<>();
    for (MemberCandidate member : request.members()) {
      if (member == null || member.characterId() <= 0L) {
        return failed(CODE_INVALID_REQUEST, "invalid member entry", 0L, null);
      }
      if (!seen.add(member.characterId())) {
        return failed(CODE_DUPLICATE_MEMBER, "duplicate char=" + member.characterId(), member.characterId(), null);
      }
      if (!member.ready()) {
        return failed(CODE_MEMBER_NOT_READY, "member not ready char=" + member.characterId(), member.characterId(), null);
      }
    }
    return null;
  }

  private VerificationBatch verifyAllMembersLocked(
      Connection conn,
      StageReferences.Maze maze,
      PartyStartRequest request,
      List<MemberCandidate> ordered,
      LongUnaryOperator powerResolver) throws SQLException {
    ParallelMazeRules.Step stepRule = null;
    for (MemberCandidate member : ordered) {
      int persistedMaxUnlocked =
          L025ParallelMazeEntryGuard.readMaxUnlockedStep(conn, maze, member.characterId());
      long livePower = powerResolver.applyAsLong(member.characterId());
      var decision = L025ParallelMazeEntryGuard.verifyEntryWithUnlockedStep(
          maze, request.stageId(), request.requestedStep(), livePower, persistedMaxUnlocked);
      if (!decision.allowed()) {
        return new VerificationBatch(
            null, failed(decision.code(), member.characterName() + ":" + decision.detail(), member.characterId(), null));
      }
      stepRule = decision.step();
    }
    return new VerificationBatch(stepRule, null);
  }

  private StartOutcome debitAllMembersLocked(
      Connection conn, List<MemberCandidate> ordered, ParallelMazeRules.Step stepRule)
      throws SQLException {
    for (MemberCandidate member : ordered) {
      StartOutcome fatigueErr = debitFatigue(conn, member);
      if (fatigueErr != null) {
        return fatigueErr;
      }
      StartOutcome goldErr = debitGold(conn, member, stepRule);
      if (goldErr != null) {
        return goldErr;
      }
      StartOutcome ticketErr = debitRequiredTickets(conn, member, stepRule);
      if (ticketErr != null) {
        return ticketErr;
      }
    }
    return null;
  }

  private StartOutcome debitFatigue(Connection conn, MemberCandidate member) throws SQLException {
    if (member.fatigueCost() <= 0) {
      return null;
    }
    LocalDate day = member.businessDay() == null ? DailyGrants.businessDay() : member.businessDay();
    VipEffectsDao.Active vip = member.vip() == null ? NO_VIP : member.vip();
    boolean hasTable = TradeModels.tableExists(conn, "character_fatigue");
    if (!hasTable || !SessionValuesDao.consumeFatigue(
        conn, member.characterId(), vip, day, member.fatigueCost())) {
      return failed(CODE_INSUFFICIENT_FATIGUE, "char=" + member.characterId(), member.characterId(), null);
    }
    return null;
  }

  private StartOutcome debitGold(
      Connection conn, MemberCandidate member, ParallelMazeRules.Step stepRule) throws SQLException {
    if (stepRule == null || stepRule.entranceFee() <= 0L) {
      return null;
    }
    String sql = "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, stepRule.entranceFee());
      ps.setLong(2, member.characterId());
      ps.setLong(3, stepRule.entranceFee());
      if (ps.executeUpdate() != 1) {
        return failed(CODE_INSUFFICIENT_GOLD, "char=" + member.characterId(), member.characterId(), null);
      }
    }
    return null;
  }

  private StartOutcome debitRequiredTickets(
      Connection conn, MemberCandidate member, ParallelMazeRules.Step stepRule) throws SQLException {
    if (stepRule == null || stepRule.items().isEmpty()) {
      return null;
    }
    for (Map.Entry<String, Integer> entry : new TreeMap<>(stepRule.items()).entrySet()) {
      if (!consumeSingleItem(conn, member.characterId(), entry.getKey(), entry.getValue())) {
        return failed(
            CODE_INSUFFICIENT_TICKET,
            "char=" + member.characterId() + " item=" + entry.getKey(),
            member.characterId(),
            null);
      }
    }
    return null;
  }

  private boolean consumeSingleItem(
      Connection conn, long characterId, String itemId, int required) throws SQLException {
    List<long[]> slots = new ArrayList<>();
    long available = 0L;
    String query =
        "SELECT id,stack_count FROM character_inventory "
            + "WHERE character_id=? AND item_id=? AND equipped=0 AND stack_count>0 ORDER BY id";
    try (PreparedStatement ps = conn.prepareStatement(query)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long count = rs.getLong(2);
          slots.add(new long[] {rs.getLong(1), count});
          available += count;
        }
      }
    }
    if (available < required) {
      return false;
    }
    return deductSlots(conn, characterId, slots, required);
  }

  private boolean deductSlots(
      Connection conn, long characterId, List<long[]> slots, int required) throws SQLException {
    int remaining = required;
    for (long[] slot : slots) {
      if (remaining <= 0) {
        break;
      }
      int take = (int) Math.min(slot[1], remaining);
      boolean ok = take == slot[1]
          ? deleteSlot(conn, slot[0], characterId, take)
          : decrementSlot(conn, slot[0], characterId, take);
      if (!ok) {
        return false;
      }
      remaining -= take;
    }
    return remaining == 0;
  }

  private boolean deleteSlot(Connection conn, long slotId, long characterId, int expectedStack)
      throws SQLException {
    String sql =
        "DELETE FROM character_inventory WHERE id=? AND character_id=? AND equipped=0 AND stack_count=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, slotId);
      ps.setLong(2, characterId);
      ps.setInt(3, expectedStack);
      return ps.executeUpdate() == 1;
    }
  }

  private boolean decrementSlot(Connection conn, long slotId, long characterId, int take)
      throws SQLException {
    String sql =
        "UPDATE character_inventory SET stack_count=stack_count-? "
            + "WHERE id=? AND character_id=? AND equipped=0 AND stack_count>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, take);
      ps.setLong(2, slotId);
      ps.setLong(3, characterId);
      ps.setInt(4, take);
      return ps.executeUpdate() == 1;
    }
  }

  private LockedRoute persistLockedRoute(
      Connection conn,
      StageReferences.Maze maze,
      PartyStartRequest request,
      List<MemberCandidate> ordered) throws SQLException {
    String runId = UUID.randomUUID().toString();
    String branchStageId = request.stageId();
    String bossSectorId = "";
    String initialSectorId = "S1";
    List<String> buffs = List.of();
    if (maze != null && request.requestedStep() > 0 && maze.id().equals(request.stageId())) {
      StageReferences.Branch branch = maze.draw(request.requestedStep(), random);
      branchStageId = branch.sourceStage();
      bossSectorId = branch.boss();
      initialSectorId = branch.available().getFirst();
      buffs = collectDrawnBuffs(maze.rules().drawGroup(random));
    }
    String joinedMembers = joinMemberIds(ordered);
    String joinedBuffs = String.join(",", buffs);
    String sql =
        "INSERT INTO l025_party_maze_run_lock("
            + "run_id,party_serial,stage_id,maze_step,branch_stage_id,boss_sector_id,"
            + "initial_sector_id,affix_buffs,member_ids,status) VALUES(?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, runId);
      ps.setInt(2, request.partySerial());
      ps.setString(3, request.stageId());
      ps.setInt(4, request.requestedStep());
      ps.setString(5, branchStageId);
      ps.setString(6, bossSectorId);
      ps.setString(7, initialSectorId);
      ps.setString(8, joinedBuffs);
      ps.setString(9, joinedMembers);
      ps.setString(10, STATUS_ACTIVE);
      ps.executeUpdate();
    }
    return new LockedRoute(
        runId, request.partySerial(), request.stageId(), request.requestedStep(),
        branchStageId, bossSectorId, initialSectorId, buffs, STATUS_ACTIVE);
  }

  private LockedRoute findActiveRunLock(Connection conn, int partySerial) throws SQLException {
    String sql =
        "SELECT run_id,stage_id,maze_step,branch_stage_id,boss_sector_id,"
            + "initial_sector_id,affix_buffs,status "
            + "FROM l025_party_maze_run_lock WHERE party_serial=? AND status=? "
            + "ORDER BY created_at DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, partySerial);
      ps.setString(2, STATUS_ACTIVE);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String rawBuffs = rs.getString(7);
        List<String> buffs = rawBuffs == null || rawBuffs.isBlank()
            ? List.of() : List.of(rawBuffs.split(","));
        return new LockedRoute(
            rs.getString(1), partySerial, rs.getString(2), rs.getInt(3),
            rs.getString(4), rs.getString(5), rs.getString(6), buffs, rs.getString(8));
      }
    }
  }

  private static List<String> collectDrawnBuffs(List<ParallelMazeRules.Draw> draws) {
    List<String> buffs = new ArrayList<>();
    for (ParallelMazeRules.Draw draw : draws) {
      buffs.addAll(draw.buffs());
    }
    return List.copyOf(buffs);
  }

  private static String joinMemberIds(List<MemberCandidate> ordered) {
    return ordered.stream()
        .map(m -> Long.toString(m.characterId()))
        .collect(java.util.stream.Collectors.joining(","));
  }

  private static StartOutcome failed(
      String code, String detail, long failedCharacterId, LockedRoute activeLock) {
    return new StartOutcome(false, code, detail, failedCharacterId, activeLock);
  }
}
