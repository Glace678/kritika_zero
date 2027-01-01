// 【模块职责】为尚无已证原生报文形状的 P9 业务提供离线维护入口。
// 【上游入口与下游输出】CLI 在停服隔离条件里构建 Phase9Endgame，按明确子命令执行。
// 【线程模型与不变量】可能写指定的本地库，不能把离线成功当成在线协议已接入。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅对明确授权的合成库测试，未知命令不尝试猜测。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;

/**
 * Local-only fallback for actions whose nested packet layout has not been established. Stop server
 * first.
 */
public final class Phase9Offline {
  public static final long MAX_OFFLINE_SECONDS = 24L * 3600L;
  public static final long SECONDS_PER_REWARD_UNIT = 60L;
  public static final long GOLD_PER_MINUTE = 10L;
  private static final int REDEEM_BATCH_LIMIT = 12;

  public record SettlementResult(
      long rawElapsedSeconds,
      long effectiveSeconds,
      long goldGranted,
      long settledAtEpochSec,
      boolean clockRollbackDetected) {}

  public record SessionActiveSummary(
      SettlementResult settlement,
      boolean initializedWatermark,
      int redeemedGoodsCount,
      int readyExpeditionCount,
      int matureGardenCount) {}

  public record OnlineSessionSettlement(
      SessionActiveSummary summary,
      long goldAfter,
      List<FeatureDb.InventoryChange> inventoryChanges) {}

  private record GoodsEntry(String item, int count) {}

  private enum RedeemOutcome {
    OK,
    FULL,
    SKIP
  }

  private Phase9Offline() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      throw new IllegalArgumentException("CHARACTER_ID COMMAND [arguments]");
    }

    var config = ServerConfig.load();
    if (!Files.isRegularFile(Path.of(config.databasePath())) || !config.soloBalance().enabled()) {
      throw new IllegalStateException("Existing offline solo DB required");
    }

    try (Database db = new Database(config.databasePath(), config.soloBalance())) {
      Phase9Endgame.install(db);
      var game =
          new Phase9Endgame(db, Long.parseLong(args[0]), config.resourceRoot(), Clock.systemUTC());
      dispatch(game, args);
    }
  }

  public static long effectiveOfflineSeconds(
      long baselineEpochSec, long highWaterEpochSec, long nowEpochSec, long maxCapSeconds) {
    if (maxCapSeconds < 0) {
      throw new IllegalArgumentException("Negative offline cap");
    }
    long effectiveBase = Math.max(0L, Math.max(baselineEpochSec, highWaterEpochSec));
    if (nowEpochSec <= effectiveBase) {
      return 0L;
    }
    long elapsed = nowEpochSec - effectiveBase;
    return Math.min(elapsed, maxCapSeconds);
  }

  public static SettlementResult settleOffline(Phase9Endgame game, long lastLogoutEpochSec)
      throws Exception {
    if (game == null || lastLogoutEpochSec <= 0) {
      throw new IllegalArgumentException("Invalid offline settlement request");
    }
    return game.write(
        conn -> settleOfflineOnConnection(conn, game.who, lastLogoutEpochSec, game.now(), false, 0L));
  }

  public static SessionActiveSummary touchAndSettleOnSessionActive(Phase9Endgame game)
      throws Exception {
    if (game == null) {
      throw new IllegalArgumentException("Invalid session settlement request");
    }
    return game.write(conn -> touchAndSettleOnSessionActive(conn, game.who, game.now()));
  }

  public static SessionActiveSummary touchAndSettleOnSessionActive(
      Connection connection, long owner, long nowEpochSec) throws Exception {
    if (connection == null || owner <= 0 || nowEpochSec <= 0) {
      throw new IllegalArgumentException("Invalid session settlement request");
    }
    ensureOfflineSchema(connection);
    long[] marks = loadWatermarks(connection, owner);
    long baseline = marks[0] > 0L ? marks[0] : marks[1];
    SettlementResult settlement;
    boolean initialized = false;
    if (baseline <= 0L) {
      upsertSettlement(connection, owner, nowEpochSec, nowEpochSec, 0L);
      settlement = new SettlementResult(0L, 0L, 0L, nowEpochSec, false);
      initialized = true;
    } else {
      settlement = settleOfflineOnConnection(connection, owner, baseline, nowEpochSec, false, 0L);
    }
    int redeemed = redeemLegacyGoods(connection, owner, null);
    int readyExpeditions = countReady(connection, "p9_explore", owner, nowEpochSec);
    int matureGardens = countReady(connection, "p9_garden", owner, nowEpochSec);
    return new SessionActiveSummary(
        settlement, initialized, redeemed, readyExpeditions, matureGardens);
  }

  public static OnlineSessionSettlement touchAndSettleForOnlineSession(Phase9Endgame game)
      throws Exception {
    if (game == null) {
      throw new IllegalArgumentException("Invalid session settlement request");
    }
    return game.write(conn -> touchAndSettleForOnlineSession(conn, game.who, game.now()));
  }

  public static OnlineSessionSettlement touchAndSettleForOnlineSession(
      Connection connection, long owner, long nowEpochSec) throws Exception {
    if (connection == null || owner <= 0 || nowEpochSec <= 0) {
      throw new IllegalArgumentException("Invalid session settlement request");
    }
    ensureOfflineSchema(connection);
    long currentGold = loadGold(connection, owner);
    long[] marks = loadWatermarks(connection, owner);
    long baseline = marks[0] > 0L ? marks[0] : marks[1];
    SettlementResult settlement;
    boolean initialized = false;
    if (baseline <= 0L) {
      upsertSettlement(connection, owner, nowEpochSec, nowEpochSec, 0L);
      settlement = new SettlementResult(0L, 0L, 0L, nowEpochSec, false);
      initialized = true;
    } else {
      settlement =
          settleOfflineOnConnection(connection, owner, baseline, nowEpochSec, true, currentGold);
    }
    List<FeatureDb.InventoryChange> changes = new ArrayList<>();
    int redeemed = redeemLegacyGoods(connection, owner, changes);
    int readyExpeditions = countReady(connection, "p9_explore", owner, nowEpochSec);
    int matureGardens = countReady(connection, "p9_garden", owner, nowEpochSec);
    var summary =
        new SessionActiveSummary(
            settlement, initialized, redeemed, readyExpeditions, matureGardens);
    return new OnlineSessionSettlement(
        summary, currentGold + settlement.goldGranted(), List.copyOf(changes));
  }

  private static SettlementResult settleOfflineOnConnection(
      Connection conn,
      long owner,
      long lastLogoutEpochSec,
      long now,
      boolean capGold,
      long currentGold)
      throws SQLException {
    ensureOfflineSchema(conn);
    long[] marks = loadWatermarks(conn, owner);
    long lastSettleAt = marks[0];
    long highWater = marks[1];
    long rewardBase = Math.max(lastLogoutEpochSec, lastSettleAt);
    if (now < highWater || now < rewardBase) {
      return new SettlementResult(0L, 0L, 0L, Math.max(highWater, rewardBase), true);
    }
    long rawElapsed = now - rewardBase;
    long effectiveSeconds =
        effectiveOfflineSeconds(lastLogoutEpochSec, lastSettleAt, now, MAX_OFFLINE_SECONDS);
    long rewardUnits = effectiveSeconds / SECONDS_PER_REWARD_UNIT;
    long rawGold = Math.multiplyExact(rewardUnits, GOLD_PER_MINUTE);
    long nextHighWater = Math.max(highWater, now);
    if (rewardUnits == 0L) {
      upsertSettlement(conn, owner, lastSettleAt, nextHighWater, 0L);
      return new SettlementResult(rawElapsed, 0L, 0L, rewardBase, false);
    }
    long claimedSeconds = Math.multiplyExact(rewardUnits, SECONDS_PER_REWARD_UNIT);
    long nextSettleAt = rawElapsed >= MAX_OFFLINE_SECONDS ? now : rewardBase + claimedSeconds;
    long creditableGold =
        capGold ? Math.min(rawGold, Math.max(0L, (long) Integer.MAX_VALUE - currentGold)) : rawGold;
    upsertSettlement(conn, owner, nextSettleAt, nextHighWater, claimedSeconds);
    if (!capGold || creditableGold > 0L) {
      creditGold(conn, owner, creditableGold);
    }
    return new SettlementResult(rawElapsed, claimedSeconds, creditableGold, nextSettleAt, false);
  }

  private static long loadGold(Connection conn, long owner) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        Phase9Endgame.require(rs.next());
        return rs.getLong(1);
      }
    }
  }

  private static void creditGold(Connection conn, long owner, long delta) throws SQLException {
    int updated =
        Phase9Endgame.exec(
            conn,
            "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+? BETWEEN 0 AND 2147483647",
            delta,
            owner,
            delta);
    Phase9Endgame.require(updated == 1);
  }

  public static void ensureOfflineSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p9_offline_settlement (
            owner INTEGER PRIMARY KEY,
            last_settle_at INTEGER NOT NULL,
            high_water_at INTEGER NOT NULL,
            total_claimed_seconds INTEGER NOT NULL DEFAULT 0 CHECK(total_claimed_seconds >= 0),
            updated_at INTEGER NOT NULL
          )
          """);
    }
  }

  private static int redeemLegacyGoods(
      Connection conn, long owner, List<FeatureDb.InventoryChange> collectedChanges)
      throws Exception {
    if (!tableExists(conn, "p9_goods")
        || !tableExists(conn, "ItemInfo")
        || !tableExists(conn, "inventory_tab_map")
        || !tableExists(conn, "character_inventory")
        || !tableExists(conn, "character_inventory_expansion")) {
      return 0;
    }
    List<GoodsEntry> entries = loadRedeemableGoods(conn, owner);
    int totalRedeemed = 0;
    for (GoodsEntry entry : entries) {
      totalRedeemed +=
          redeemItemWithFallback(conn, owner, entry.item(), entry.count(), collectedChanges);
    }
    return totalRedeemed;
  }

  private static List<GoodsEntry> loadRedeemableGoods(Connection conn, long owner)
      throws SQLException {
    List<GoodsEntry> entries = new ArrayList<>();
    String sql = "SELECT item, n FROM p9_goods WHERE owner=? AND n>0 ORDER BY item";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String item = rs.getString(1);
          int count = rs.getInt(2);
          if (item != null && !item.isBlank() && !item.startsWith("P9_") && count > 0) {
            entries.add(new GoodsEntry(item, count));
          }
        }
      }
    }
    return entries;
  }

  private static int redeemItemWithFallback(
      Connection conn,
      long owner,
      String item,
      int totalCount,
      List<FeatureDb.InventoryChange> collectedChanges)
      throws Exception {
    int remaining = totalCount;
    int redeemed = 0;
    int maxBatch = REDEEM_BATCH_LIMIT;
    while (remaining > 0) {
      int batch = Math.min(remaining, maxBatch);
      RedeemOutcome outcome = redeemSingleBatch(conn, owner, item, batch, collectedChanges);
      if (outcome == RedeemOutcome.OK) {
        redeemed += batch;
        remaining -= batch;
      } else if (outcome == RedeemOutcome.FULL && batch > 1) {
        maxBatch = 1;
      } else {
        break;
      }
    }
    return redeemed;
  }

  private static RedeemOutcome redeemSingleBatch(
      Connection conn,
      long owner,
      String item,
      int batch,
      List<FeatureDb.InventoryChange> collectedChanges)
      throws Exception {
    execSavepoint(conn, "SAVEPOINT p9_auto_redeem");
    try {
      int updated =
          Phase9Endgame.exec(
              conn,
              "UPDATE p9_goods SET n=n-? WHERE owner=? AND item=? AND n>=?",
              batch,
              owner,
              item,
              batch);
      Phase9Endgame.require(updated == 1);
      List<FeatureDb.InventoryChange> batchChanges = RewardInventory.give(conn, owner, item, batch);
      execSavepoint(conn, "RELEASE SAVEPOINT p9_auto_redeem");
      if (collectedChanges != null) {
        collectedChanges.addAll(batchChanges);
      }
      return RedeemOutcome.OK;
    } catch (RewardInventory.Full full) {
      rollbackSavepoint(conn);
      return RedeemOutcome.FULL;
    } catch (IllegalArgumentException invalidItem) {
      rollbackSavepoint(conn);
      return RedeemOutcome.SKIP;
    } catch (Exception ex) {
      rollbackSavepoint(conn);
      throw ex;
    }
  }

  private static void execSavepoint(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void rollbackSavepoint(Connection conn) throws SQLException {
    execSavepoint(conn, "ROLLBACK TO SAVEPOINT p9_auto_redeem");
    execSavepoint(conn, "RELEASE SAVEPOINT p9_auto_redeem");
  }

  private static int countReady(Connection conn, String tableName, long owner, long nowEpochSec)
      throws SQLException {
    if (!tableExists(conn, tableName)) {
      return 0;
    }
    String sql = "SELECT COUNT(*) FROM " + tableName + " WHERE owner=? AND ready<=?";
    return (int) Phase9Endgame.one(conn, sql, owner, nowEpochSec);
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    return Phase9Endgame.one(
            conn,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?",
            tableName)
        > 0L;
  }

  private static long[] loadWatermarks(Connection conn, long owner) throws SQLException {
    String sql = "SELECT last_settle_at, high_water_at FROM p9_offline_settlement WHERE owner=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new long[] {0L, 0L};
        }
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static void upsertSettlement(
      Connection conn, long owner, long settledAt, long highWaterAt, long claimedSeconds)
      throws SQLException {
    String sql =
        "INSERT INTO p9_offline_settlement(owner,last_settle_at,high_water_at,total_claimed_seconds,updated_at) "
            + "VALUES(?,?,?,?,?) ON CONFLICT(owner) DO UPDATE SET "
            + "last_settle_at=MAX(p9_offline_settlement.last_settle_at, excluded.last_settle_at), "
            + "high_water_at=MAX(p9_offline_settlement.high_water_at, excluded.high_water_at), "
            + "total_claimed_seconds=p9_offline_settlement.total_claimed_seconds + excluded.total_claimed_seconds, "
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, settledAt);
      ps.setLong(3, highWaterAt);
      ps.setLong(4, claimedSeconds);
      ps.setLong(5, settledAt);
      ps.executeUpdate();
    }
  }

  private static void requireArgs(String[] args, int minArgs) {
    if (args == null || args.length < minArgs) {
      throw new IllegalArgumentException("Missing command arguments");
    }
  }

  static void dispatch(Phase9Endgame game, String[] inputCount) throws Exception {
    requireArgs(inputCount, 2);
    switch (inputCount[1]) {
      case "list" -> game.market().forEach(System.out::println);
      case "count" -> {
        requireArgs(inputCount, 3);
        System.out.println(game.count(inputCount[2]));
      }
      case "buy" -> {
        requireArgs(inputCount, 5);
        game.buy(
            Long.parseLong(inputCount[2]),
            Integer.parseInt(inputCount[3]),
            UUID.fromString(inputCount[4]));
      }
      case "redeem" -> {
        requireArgs(inputCount, 4);
        game.redeem(inputCount[2], Integer.parseInt(inputCount[3]));
      }
      case "explore" -> {
        requireArgs(inputCount, 4);
        game.explore(Integer.parseInt(inputCount[2]), Integer.parseInt(inputCount[3]));
      }
      case "return" -> {
        requireArgs(inputCount, 3);
        System.out.println(game.returnPet(Integer.parseInt(inputCount[2])));
      }
      case "sow" -> {
        requireArgs(inputCount, 3);
        game.sow(inputCount[2]);
      }
      case "harvest" -> {
        requireArgs(inputCount, 3);
        game.harvest(Integer.parseInt(inputCount[2]));
      }
      case "collect" -> {
        requireArgs(inputCount, 3);
        System.out.println(game.collect(inputCount[2]));
      }
      case "unlock" -> {
        requireArgs(inputCount, 3);
        game.unlock(Integer.parseInt(inputCount[2]));
      }
      case "activate" -> {
        requireArgs(inputCount, 4);
        game.activate(Integer.parseInt(inputCount[2]), Integer.parseInt(inputCount[3]));
      }
      case "change" -> {
        requireArgs(inputCount, 4);
        game.change(Integer.parseInt(inputCount[2]), Integer.parseInt(inputCount[3]));
      }
      case "save" -> {
        requireArgs(inputCount, 3);
        game.save(Integer.parseInt(inputCount[2]));
      }
      case "force-discard" -> {
        requireArgs(inputCount, 3);
        game.discardForce(Integer.parseInt(inputCount[2]));
      }
      case "enhance" -> {
        requireArgs(inputCount, 3);
        System.out.println(game.enhance(Integer.parseInt(inputCount[2])));
      }
      case "offline" -> {
        requireArgs(inputCount, 3);
        System.out.println(settleOffline(game, Long.parseLong(inputCount[2])));
      }
      default -> throw new IllegalArgumentException("Unknown local command");
    }
  }
}
