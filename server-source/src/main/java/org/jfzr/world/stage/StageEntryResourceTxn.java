// 【模块职责】在单个 SQLite 写事务内执行副本准入的资源条件扣减（疲劳、每日次数、终局限次、迷宫费用与门票）。
// 【上游入口与下游输出】DungeonEntry 调用；复用 WriteTxn、SessionValuesDao、SoloEndgamePolicy 与 StageInfoDao。
// 【线程模型与不变量】由 BEGIN IMMEDIATE 写事务串行化，任一条件更新失败即回滚，不遗留半扣减状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更扣减顺序或 SQL 条件后复跑 DungeonEntryResourceLimitsRegression。

package org.jfzr.world.stage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.SoloEndgamePolicy;
import org.jfzr.feature.WriteTxn;

public final class StageEntryResourceTxn {
  private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

  @FunctionalInterface
  public interface BeforeCommitHook {
    void run(Connection conn, boolean entryRecorded) throws SQLException;
  }

  private StageEntryResourceTxn() {}

  public record Request(
      long characterId,
      String stageId,
      String difficulty,
      String originVillage,
      StageLicenseDao.ReturnPoint returnPoint,
      LocalDate day,
      int fatigueCost,
      VipEffectsDao.Active vip,
      int maxDaily,
      SoloEndgamePolicy.Mode endgameMode,
      String resourceRoot,
      StageReferences.Maze maze,
      ParallelMazeRules.EntryCheck mazeCheck,
      int branchIndex,
      long accountId,
      int characterLevel,
      String raidRegionId) {
    public Request(
        long characterId, String stageId, String difficulty, String originVillage,
        StageLicenseDao.ReturnPoint returnPoint, LocalDate day, int fatigueCost,
        VipEffectsDao.Active vip, int maxDaily, SoloEndgamePolicy.Mode endgameMode,
        String resourceRoot, StageReferences.Maze maze, ParallelMazeRules.EntryCheck mazeCheck,
        int branchIndex) {
      this(
          characterId, stageId, difficulty, originVillage, returnPoint, day, fatigueCost, vip,
          maxDaily, endgameMode, resourceRoot, maze, mazeCheck, branchIndex, 0L, 0, null);
    }

    public Request(
        long characterId, String stageId, String difficulty, String originVillage,
        StageLicenseDao.ReturnPoint returnPoint, LocalDate day, int fatigueCost,
        VipEffectsDao.Active vip, int maxDaily, SoloEndgamePolicy.Mode endgameMode,
        String resourceRoot, StageReferences.Maze maze, ParallelMazeRules.EntryCheck mazeCheck) {
      this(
          characterId, stageId, difficulty, originVillage, returnPoint, day, fatigueCost, vip,
          maxDaily, endgameMode, resourceRoot, maze, mazeCheck, 0, 0L, 0, null);
    }
  }

  public record Outcome(
      boolean usedFatigueTicket,
      boolean usedPlayCountTicket,
      int remainingDailyCount,
      String ticketId,
      boolean entryRecorded,
      boolean dailyLimited,
      ParallelMazeRules.Route mazeRoute) {
    public Outcome(
        boolean usedFatigueTicket, boolean usedPlayCountTicket, int remainingDailyCount,
        String ticketId, boolean entryRecorded, boolean dailyLimited) {
      this(
          usedFatigueTicket, usedPlayCountTicket, remainingDailyCount,
          ticketId, entryRecorded, dailyLimited, null);
    }
  }

  private record MazeConsumption(String ticketId, ParallelMazeRules.Route route) {}

  public static boolean enforceFatigueInSolo(StageInfoDao stageInfos) {
    if (Boolean.getBoolean("jfzr.dungeon.enforceFatigueInSolo")) {
      return true;
    }
    String setting = stageInfos.optionalSetting("dungeon_entry.enforce_fatigue_in_solo");
    return setting != null && Boolean.parseBoolean(setting.trim());
  }

  public static int fatigueCostForStage(StageInfoDao stageInfos, String stageId) {
    Integer specific =
        parseNonNegativeInt(stageInfos.optionalSetting("stage.fatigue_cost." + stageId));
    if (specific != null) {
      return specific;
    }
    Integer fallback =
        parseNonNegativeInt(stageInfos.optionalSetting("dungeon_entry.default_fatigue_cost"));
    return fallback != null ? fallback : 1;
  }

  public static int parsePositiveInt(String raw) {
    Integer parsed = parseNonNegativeInt(raw);
    return parsed != null ? parsed : 0;
  }

  private static Integer parseNonNegativeInt(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Math.max(0, Integer.parseInt(raw.trim()));
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  public static String readStageColumn(Database db, String column, String stageId) {
    String sql = "SELECT " + column + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read StageInfo." + column + " failed", failure);
    }
  }

  public static Outcome execute(Database db, StageInfoDao stageInfos, Request req)
      throws SQLException {
    return execute(db, stageInfos, req, null);
  }

  public static Outcome execute(
      Database db, StageInfoDao stageInfos, Request req, BeforeCommitHook beforeCommit)
      throws SQLException {
    return execute(db, stageInfos, req, beforeCommit, null, null);
  }

  public static Outcome execute(
      Database db,
      StageInfoDao stageInfos,
      Request req,
      BeforeCommitHook beforeCommit,
      Runnable onCommitFailure,
      Runnable afterCommit)
      throws SQLException {
    Outcome outcome;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      if (!verifyAccessGates(conn, db, req)) {
        return null;
      }
      if (req.fatigueCost() > 0
          && (!TradeModels.tableExists(conn, "character_fatigue")
              || !SessionValuesDao.consumeFatigue(
                  conn, req.characterId(), req.vip(), req.day(), req.fatigueCost()))) {
        return null;
      }
      int remainingDaily = 0;
      boolean entryRecorded = false;
      if (req.maxDaily() > 0) {
        remainingDaily = reserveDailyPlay(conn, req);
        if (remainingDaily < 0) {
          return null;
        }
        entryRecorded = true;
      }
      if (req.endgameMode() != null
          && !SoloEndgamePolicy.reserveEntry(
                  conn, db, req.resourceRoot(), req.characterId(), req.endgameMode(), req.stageId())
              .allowed()) {
        return null;
      }
      MazeConsumption mazeResult = consumeMazeCosts(conn, stageInfos, req);
      if (mazeResult == null) {
        return null;
      }
      if (beforeCommit != null) {
        beforeCommit.run(conn, entryRecorded);
      }
      commitWithRollbackHook(tx, onCommitFailure);
      String ticketId = mazeResult.ticketId();
      outcome =
          new Outcome(
              false,
              !ticketId.isEmpty(),
              remainingDaily,
              ticketId,
              entryRecorded,
              req.maxDaily() > 0,
              mazeResult.route());
    }
    if (afterCommit != null) {
      afterCommit.run();
    }
    return outcome;
  }

  private static boolean verifyAccessGates(Connection conn, Database db, Request req)
      throws SQLException {
    String raidRegionId = req.raidRegionId();
    if (raidRegionId == null && req.resourceRoot() != null && !req.resourceRoot().isBlank()) {
      raidRegionId = StageEntryAccessGates.resolveRaidRegion(req.resourceRoot(), req.stageId());
    }
    long accountId = req.accountId();
    if (accountId <= 0L) {
      accountId = StageEntryAccessGates.resolveAccountId(conn, req.characterId());
    }
    if (!StageEntryAccessGates.verifyRaidEntry(
        conn, req.characterId(), accountId, raidRegionId, db.solo().enabled())) {
      return false;
    }
    return StageEntryAccessGates.verifyAndConsumeEventLimit(
        conn, req.characterId(), accountId, req.characterLevel(), req.stageId());
  }

  private static void commitWithRollbackHook(WriteTxn tx, Runnable onCommitFailure)
      throws SQLException {
    try {
      tx.commit();
    } catch (SQLException | RuntimeException | Error failure) {
      runCommitFailureHook(onCommitFailure, failure);
      throw failure;
    }
  }

  private static void runCommitFailureHook(Runnable onCommitFailure, Throwable failure) {
    if (onCommitFailure == null) {
      return;
    }
    try {
      onCommitFailure.run();
    } catch (RuntimeException | Error hookFailure) {
      failure.addSuppressed(hookFailure);
    }
  }

  public static void recordEntryInTxn(Connection conn, Request req) throws SQLException {
    recordEntryInTxn(
        conn,
        req.characterId(),
        req.stageId(),
        req.difficulty(),
        req.originVillage(),
        req.returnPoint(),
        req.day());
  }

  public static void recordEntryInTxn(
      Connection conn,
      long characterId,
      String stageId,
      String difficulty,
      String originVillage,
      StageLicenseDao.ReturnPoint returnPoint)
      throws SQLException {
    recordEntryInTxn(
        conn, characterId, stageId, difficulty, originVillage, returnPoint, DailyGrants.businessDay());
  }

  private static void recordEntryInTxn(
      Connection conn,
      long characterId,
      String stageId,
      String difficulty,
      String originVillage,
      StageLicenseDao.ReturnPoint returnPoint,
      LocalDate day)
      throws SQLException {
    validateReturnPoint(returnPoint, characterId, originVillage);
    String stamp = day + " " + LocalTime.now(ZoneOffset.ofHours(8)).format(TIME_FMT);
    int inserted =
        returnPoint != null
            ? insertEntryWithReturn(
                conn, characterId, stageId, difficulty, originVillage, returnPoint, stamp)
            : insertEntryBasic(conn, characterId, stageId, difficulty, originVillage, stamp);
    if (inserted != 1) {
      throw new SQLException("Dungeon entry was not recorded");
    }
  }

  private static int insertEntryBasic(
      Connection conn,
      long characterId,
      String stageId,
      String difficulty,
      String originVillage,
      String stamp)
      throws SQLException {
    String sql =
        "INSERT INTO character_dungeon_entry(character_id,stage_id,difficulty,origin_village,entered_at) "
            + "VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, stageId);
      ps.setString(3, difficulty);
      ps.setString(4, originVillage);
      ps.setString(5, stamp);
      return ps.executeUpdate();
    }
  }

  private static int insertEntryWithReturn(
      Connection conn,
      long characterId,
      String stageId,
      String difficulty,
      String originVillage,
      StageLicenseDao.ReturnPoint point,
      String stamp)
      throws SQLException {
    String sql =
        "INSERT INTO character_dungeon_entry("
            + "character_id,stage_id,difficulty,origin_village,origin_sector,origin_x,origin_y,origin_z,entered_at) "
            + "VALUES(?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, stageId);
      ps.setString(3, difficulty);
      ps.setString(4, originVillage);
      ps.setString(5, point.sector());
      ps.setFloat(6, point.x());
      ps.setFloat(7, point.y());
      ps.setFloat(8, point.z());
      ps.setString(9, stamp);
      return ps.executeUpdate();
    }
  }

  private static MazeConsumption consumeMazeCosts(
      Connection conn, StageInfoDao stageInfos, Request req) throws SQLException {
    if (req.mazeCheck() == null || !req.mazeCheck().allowed()) {
      return null;
    }
    ParallelMazeRules.Step step = req.mazeCheck().step();
    if (step == null) {
      return new MazeConsumption("", null);
    }
    int branchIndex = req.branchIndex();
    if (req.maze() == null
        || req.maze().branches().isEmpty()
        || branchIndex < 0
        || branchIndex >= req.maze().branches().size()) {
      return null;
    }
    ParallelMazeRules.Route route =
        stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), branchIndex);
    if (step.entranceFee() > 0 && !debitGold(conn, req.characterId(), step.entranceFee())) {
      return null;
    }
    if (step.items().isEmpty()) {
      return new MazeConsumption("", route);
    }
    String ticketId = consumeRequiredItems(conn, req.characterId(), step.items());
    return ticketId == null ? null : new MazeConsumption(ticketId, route);
  }

  private static int reserveDailyPlay(Connection conn, Request req) throws SQLException {
    String dayPrefix = req.day().toString();
    String stamp = dayPrefix + " " + LocalTime.now(ZoneOffset.ofHours(8)).format(TIME_FMT);
    int inserted = req.returnPoint() != null
        ? insertDailyWithReturn(conn, req, stamp, dayPrefix)
        : insertDailyBasic(conn, req, stamp, dayPrefix);
    if (inserted != 1) {
      return -1;
    }
    String sql =
        "SELECT COUNT(*) FROM character_dungeon_entry "
            + "WHERE character_id=? AND stage_id=? AND substr(entered_at,1,10)=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, req.characterId());
      ps.setString(2, req.stageId());
      ps.setString(3, dayPrefix);
      try (ResultSet rs = ps.executeQuery()) {
        int used = rs.next() ? rs.getInt(1) : req.maxDaily();
        return Math.max(0, req.maxDaily() - used);
      }
    }
  }

  private static int insertDailyBasic(
      Connection conn, Request req, String stamp, String dayPrefix) throws SQLException {
    String sql =
        "INSERT INTO character_dungeon_entry(character_id,stage_id,difficulty,origin_village,entered_at) "
            + "SELECT ?,?,?,?,? WHERE (SELECT COUNT(*) FROM character_dungeon_entry "
            + "WHERE character_id=? AND stage_id=? AND substr(entered_at,1,10)=?)<?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, req.characterId());
      ps.setString(2, req.stageId());
      ps.setString(3, req.difficulty());
      ps.setString(4, req.originVillage());
      ps.setString(5, stamp);
      ps.setLong(6, req.characterId());
      ps.setString(7, req.stageId());
      ps.setString(8, dayPrefix);
      ps.setInt(9, req.maxDaily());
      return ps.executeUpdate();
    }
  }

  private static int insertDailyWithReturn(
      Connection conn, Request req, String stamp, String dayPrefix) throws SQLException {
    StageLicenseDao.ReturnPoint point = req.returnPoint();
    validateReturnPoint(point, req.characterId(), req.originVillage());
    String sql =
        "INSERT INTO character_dungeon_entry("
            + "character_id,stage_id,difficulty,origin_village,origin_sector,origin_x,origin_y,origin_z,entered_at) "
            + "SELECT ?,?,?,?,?,?,?,?,? WHERE (SELECT COUNT(*) FROM character_dungeon_entry "
            + "WHERE character_id=? AND stage_id=? AND substr(entered_at,1,10)=?)<?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, req.characterId());
      ps.setString(2, req.stageId());
      ps.setString(3, req.difficulty());
      ps.setString(4, req.originVillage());
      ps.setString(5, point.sector());
      ps.setFloat(6, point.x());
      ps.setFloat(7, point.y());
      ps.setFloat(8, point.z());
      ps.setString(9, stamp);
      ps.setLong(10, req.characterId());
      ps.setString(11, req.stageId());
      ps.setString(12, dayPrefix);
      ps.setInt(13, req.maxDaily());
      return ps.executeUpdate();
    }
  }

  private static void validateReturnPoint(
      StageLicenseDao.ReturnPoint point, long characterId, String originVillage) {
    if (point != null
        && (point.characterId() != characterId || !point.village().equals(originVillage))) {
      throw new IllegalArgumentException("Departure point belongs to another character or village");
    }
  }

  private static boolean debitGold(Connection conn, long characterId, long fee) throws SQLException {
    String sql = "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, fee);
      ps.setLong(2, characterId);
      ps.setLong(3, fee);
      return ps.executeUpdate() == 1;
    }
  }

  private static String consumeRequiredItems(
      Connection conn, long characterId, Map<String, Integer> items) throws SQLException {
    String firstTicket = "";
    for (var entry : new TreeMap<>(items).entrySet()) {
      if (!consumeSingleItem(conn, characterId, entry.getKey(), entry.getValue())) {
        return null;
      }
      if (firstTicket.isEmpty()) {
        firstTicket = entry.getKey();
      }
    }
    return firstTicket;
  }

  private static boolean consumeSingleItem(
      Connection conn, long characterId, String itemId, int required) throws SQLException {
    var slots = new ArrayList<long[]>();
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

  private static boolean deductSlots(
      Connection conn, long characterId, ArrayList<long[]> slots, int required) throws SQLException {
    int remaining = required;
    for (long[] slot : slots) {
      if (remaining <= 0) {
        break;
      }
      int take = (int) Math.min(slot[1], remaining);
      boolean ok = take == slot[1]
          ? deleteInventorySlot(conn, slot[0], characterId, take)
          : decrementInventorySlot(conn, slot[0], characterId, take);
      if (!ok) {
        return false;
      }
      remaining -= take;
    }
    return remaining == 0;
  }

  private static boolean deleteInventorySlot(
      Connection conn, long slotId, long characterId, int expectedStack) throws SQLException {
    String sql =
        "DELETE FROM character_inventory WHERE id=? AND character_id=? AND equipped=0 AND stack_count=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, slotId);
      ps.setLong(2, characterId);
      ps.setInt(3, expectedStack);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean decrementInventorySlot(
      Connection conn, long slotId, long characterId, int take) throws SQLException {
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
}
