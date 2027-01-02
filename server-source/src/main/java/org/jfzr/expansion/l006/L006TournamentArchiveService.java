// 【模块职责】管理锦标赛按轮次 OID 冻结快照表与跨期冠军殿堂归档展示窗口，并生成 0x8515/0x9758 回包。
// 【上游入口与下游输出】供锦标赛结算/查询路由调用；通过 L006TournamentArchiveStore 与 L006TournamentWireCodec 落库编包。
// 【线程模型与不变量】无状态服务，每次调用使用独立 SQLite 连接；冻结快照与赛季冠军一经写入不可覆盖，只读查询不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构、窗口回退或编解码逻辑后必须运行 L006TournamentArchiveTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.expansion.l006.L006TournamentWireCodec.FinalistSnapshot;
import org.jfzr.expansion.l006.L006TournamentWireCodec.HallOfFameEntry;
import org.jfzr.protocol.Packet;

/** Immutable per-round tournament finalist snapshot & cross-season Hall of Fame archive service. */
public final class L006TournamentArchiveService {
  public static final String TABLE_FINAL_SNAPSHOT = L006TournamentArchiveStore.TABLE_FINAL_SNAPSHOT;
  public static final String TABLE_HALL_OF_FAME = L006TournamentArchiveStore.TABLE_HALL_OF_FAME;

  private static final String SNAPSHOT_SELECT =
      "SELECT season_id, round_number, slot_index, red_oid, red_name_frozen, "
          + "blue_oid, blue_name_frozen, red_wins, blue_wins, frozen_at "
          + "FROM l006_tourn_final_snapshot ";
  private static final String HOF_SELECT =
      "SELECT season_id, winner_oid, winner_name_frozen, finals_wins, finals_losses, "
          + "crowned_at, display_until FROM l006_tourn_hall_of_fame ";

  private L006TournamentArchiveService() {}

  public static void ensureSchema(Database db) {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      L006TournamentArchiveStore.ensureSchema(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize L006 tournament archive schema", failure);
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    L006TournamentArchiveStore.ensureSchema(conn);
  }

  public static boolean freezeMatchSnapshot(
      Database db,
      int seasonId, int roundNumber, int slotIndex,
      long redOid, String redNameFrozen, long blueOid, String blueNameFrozen,
      int redWins, int blueWins, long frozenAtMs) {
    Objects.requireNonNull(db, "db");
    validateSnapshotArgs(
        seasonId, roundNumber, slotIndex, redOid, redNameFrozen,
        blueOid, blueNameFrozen, redWins, blueWins, frozenAtMs);
    try (Connection conn = db.open()) {
      return L006TournamentArchiveStore.insertSnapshotIfAbsent(
          conn, seasonId, roundNumber, slotIndex, redOid, redNameFrozen,
          blueOid, blueNameFrozen, redWins, blueWins, frozenAtMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to freeze tournament final snapshot", failure);
    }
  }

  public static int freezeRoundFromLiveMatches(
      Database db, int seasonId, int roundNumber, long frozenAtMs) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0 || roundNumber <= 0 || frozenAtMs < 0L) {
      throw new IllegalArgumentException(
          "Invalid round freeze arguments: season=" + seasonId
              + ", round=" + roundNumber + ", frozenAtMs=" + frozenAtMs);
    }
    try (Connection conn = db.open()) {
      return L006TournamentArchiveStore.insertRoundFromLiveMatches(
          conn, seasonId, roundNumber, frozenAtMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to freeze round from live matches", failure);
    }
  }

  public static Optional<FinalistSnapshot> querySnapshot(
      Database db, int seasonId, int roundNumber, int slotIndex) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0 || roundNumber <= 0 || slotIndex < 0) {
      return Optional.empty();
    }
    String sql = SNAPSHOT_SELECT + "WHERE season_id = ? AND round_number = ? AND slot_index = ?";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
        return Optional.empty();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        ps.setInt(2, roundNumber);
        ps.setInt(3, slotIndex);
        return L006TournamentArchiveStore.readSingleSnapshot(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query tournament snapshot", failure);
    }
  }

  public static List<FinalistSnapshot> queryRoundSnapshots(
      Database db, int seasonId, int roundNumber) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0 || roundNumber <= 0) {
      return List.of();
    }
    String sql = SNAPSHOT_SELECT
        + "WHERE season_id = ? AND round_number = ? ORDER BY slot_index ASC";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
        return List.of();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        ps.setInt(2, roundNumber);
        return L006TournamentArchiveStore.readSnapshotList(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query round snapshots", failure);
    }
  }

  public static List<FinalistSnapshot> querySeasonSnapshots(Database db, int seasonId) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0) {
      return List.of();
    }
    String sql = SNAPSHOT_SELECT + "WHERE season_id = ? ORDER BY round_number ASC, slot_index ASC";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
        return List.of();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        return L006TournamentArchiveStore.readSnapshotList(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query season snapshots", failure);
    }
  }

  public static Optional<FinalistSnapshot> queryLatestFinalSnapshot(Database db, int seasonId) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0) {
      return Optional.empty();
    }
    String sql = SNAPSHOT_SELECT
        + "WHERE season_id <= ? ORDER BY season_id DESC, round_number DESC, slot_index ASC LIMIT 1";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
        return Optional.empty();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        return L006TournamentArchiveStore.readSingleSnapshot(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query latest final snapshot", failure);
    }
  }

  public static List<FinalistSnapshot> querySnapshotsByPlayerOid(Database db, long playerOid) {
    Objects.requireNonNull(db, "db");
    if (playerOid <= 0L) {
      return List.of();
    }
    String sql = SNAPSHOT_SELECT
        + "WHERE red_oid = ? OR blue_oid = ? "
        + "ORDER BY season_id ASC, round_number ASC, slot_index ASC";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_FINAL_SNAPSHOT)) {
        return List.of();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, playerOid);
        ps.setLong(2, playerOid);
        return L006TournamentArchiveStore.readSnapshotList(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query snapshots by player OID", failure);
    }
  }

  public static boolean archiveSeasonChampion(
      Database db,
      int seasonId, long winnerOid, String winnerNameFrozen,
      int finalsWins, int finalsLosses, long crownedAtMs, long displayUntilMs) {
    Objects.requireNonNull(db, "db");
    validateChampionArgs(
        seasonId, winnerOid, winnerNameFrozen, finalsWins, finalsLosses,
        crownedAtMs, displayUntilMs);
    try (Connection conn = db.open()) {
      return L006TournamentArchiveStore.insertChampionIfAbsent(
          conn, seasonId, winnerOid, winnerNameFrozen,
          finalsWins, finalsLosses, crownedAtMs, displayUntilMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to archive tournament champion", failure);
    }
  }

  public static Optional<HallOfFameEntry> queryDisplayChampion(
      Database db, int currentSeasonId, long nowMs) {
    Objects.requireNonNull(db, "db");
    if (currentSeasonId <= 0 || nowMs < 0L) {
      return Optional.empty();
    }
    String sql = HOF_SELECT
        + "WHERE season_id <= ? ORDER BY season_id DESC LIMIT 1";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_HALL_OF_FAME)) {
        return Optional.empty();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, currentSeasonId);
        Optional<HallOfFameEntry> latest = L006TournamentArchiveStore.readSingleHallOfFame(ps);
        return latest.filter(
            entry -> entry.crownedAt() <= nowMs && nowMs <= entry.displayUntil());
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query display champion", failure);
    }
  }

  public static Optional<HallOfFameEntry> queryHallOfFameBySeason(Database db, int seasonId) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0) {
      return Optional.empty();
    }
    String sql = HOF_SELECT + "WHERE season_id = ?";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_HALL_OF_FAME)) {
        return Optional.empty();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        return L006TournamentArchiveStore.readSingleHallOfFame(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query Hall of Fame by season", failure);
    }
  }

  public static List<HallOfFameEntry> queryHallOfFameByWinnerOid(Database db, long winnerOid) {
    Objects.requireNonNull(db, "db");
    if (winnerOid <= 0L) {
      return List.of();
    }
    String sql = HOF_SELECT + "WHERE winner_oid = ? ORDER BY season_id ASC";
    try (Connection conn = db.open()) {
      if (!L006TournamentArchiveStore.hasTable(conn, TABLE_HALL_OF_FAME)) {
        return List.of();
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, winnerOid);
        return L006TournamentArchiveStore.readHallOfFameList(ps);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query Hall of Fame by winner OID", failure);
    }
  }

  public static Packet buildFinalPlayerIdsPacket(
      Database db, int seasonId, int roundNumber, int slotIndex) {
    Optional<FinalistSnapshot> snap = querySnapshot(db, seasonId, roundNumber, slotIndex);
    if (snap.isEmpty()) {
      return L006TournamentWireCodec.encodeFinalPlayerIds("", "");
    }
    return L006TournamentWireCodec.encodeFinalPlayerIds(
        snap.get().redNameFrozen(), snap.get().blueNameFrozen());
  }

  public static Packet buildLatestFinalPlayerIdsPacket(Database db, int seasonId) {
    Optional<FinalistSnapshot> snap = queryLatestFinalSnapshot(db, seasonId);
    if (snap.isEmpty()) {
      return L006TournamentWireCodec.encodeFinalPlayerIds("", "");
    }
    return L006TournamentWireCodec.encodeFinalPlayerIds(
        snap.get().redNameFrozen(), snap.get().blueNameFrozen());
  }

  public static Packet buildWinnerPacket(Database db, int currentSeasonId, long nowMs) {
    Optional<HallOfFameEntry> champion = queryDisplayChampion(db, currentSeasonId, nowMs);
    String name = champion.map(HallOfFameEntry::winnerNameFrozen).orElse("");
    return L006TournamentWireCodec.encodeTournamentWinner(name);
  }

  public static void populateFinalPlayerIdsOverrides(
      Database db, int seasonId, Map<String, Object> overrides) {
    Objects.requireNonNull(overrides, "overrides");
    Optional<FinalistSnapshot> snap = queryLatestFinalSnapshot(db, seasonId);
    String redName = snap.map(FinalistSnapshot::redNameFrozen).orElse("");
    String blueName = snap.map(FinalistSnapshot::blueNameFrozen).orElse("");
    overrides.put("key", redName);
    overrides.put("value", blueName);
    overrides.put("TotalCount", snap.isPresent() ? 2L : 0L);
    overrides.put("Result", 0);
  }

  public static void populateWinnerOverrides(
      Database db, int currentSeasonId, long nowMs, Map<String, Object> overrides) {
    Objects.requireNonNull(overrides, "overrides");
    Optional<HallOfFameEntry> champion = queryDisplayChampion(db, currentSeasonId, nowMs);
    String winnerName = champion.map(HallOfFameEntry::winnerNameFrozen).orElse("");
    overrides.put("WinnerPlayerId", winnerName);
    overrides.put("TotalCount", champion.isPresent() ? 1L : 0L);
    overrides.put("Result", 0);
  }

  private static void validateSnapshotArgs(
      int seasonId, int roundNumber, int slotIndex,
      long redOid, String redName, long blueOid, String blueName,
      int redWins, int blueWins, long frozenAtMs) {
    if (seasonId <= 0 || roundNumber <= 0 || slotIndex < 0) {
      throw new IllegalArgumentException(
          "Invalid snapshot key: season=" + seasonId
              + ", round=" + roundNumber + ", slot=" + slotIndex);
    }
    if (redOid <= 0L || blueOid <= 0L || redOid == blueOid) {
      throw new IllegalArgumentException(
          "Invalid contestant OIDs: red=" + redOid + ", blue=" + blueOid);
    }
    if (redName == null || redName.isBlank() || blueName == null || blueName.isBlank()) {
      throw new IllegalArgumentException("Frozen contestant names must be non-blank");
    }
    if (redWins < 0 || blueWins < 0 || frozenAtMs < 0L) {
      throw new IllegalArgumentException("Win counts and frozenAtMs must be non-negative");
    }
  }

  private static void validateChampionArgs(
      int seasonId, long winnerOid, String winnerName,
      int finalsWins, int finalsLosses, long crownedAtMs, long displayUntilMs) {
    if (seasonId <= 0 || winnerOid <= 0L) {
      throw new IllegalArgumentException(
          "Invalid champion identity: season=" + seasonId + ", oid=" + winnerOid);
    }
    if (winnerName == null || winnerName.isBlank()) {
      throw new IllegalArgumentException("Frozen winner name must be non-blank");
    }
    if (finalsWins < 0 || finalsLosses < 0 || crownedAtMs < 0L || displayUntilMs < crownedAtMs) {
      throw new IllegalArgumentException("Invalid champion record stats or display window");
    }
  }
}
