// 【模块职责】管理锦标赛按轮次 OID 冻结快照表与跨期冠军殿堂归档展示窗口，并生成 0x8515/0x9758 回包。
// 【上游入口与下游输出】供锦标赛结算/查询路由调用；通过 P12WaveStateDao.runAtomic/runRead 与 L006TournamentArchiveStore 落库编包。
// 【线程模型与不变量】无状态服务；DAO 写路径全走 BEGIN IMMEDIATE 单写事务，冻结快照与赛季冠军一经写入不可覆盖，只读查询不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构、窗口回退或编解码逻辑后必须运行 L006TournamentArchiveTest 与 L006TournamentAntiCheatTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006TournamentWireCodec.FinalistSnapshot;
import org.jfzr.expansion.l006.L006TournamentWireCodec.HallOfFameEntry;
import org.jfzr.protocol.Packet;

/** Immutable per-round tournament finalist snapshot & cross-season Hall of Fame archive service. */
public final class L006TournamentArchiveService {
  public static final String TABLE_FINAL_SNAPSHOT = L006TournamentArchiveStore.TABLE_FINAL_SNAPSHOT;
  public static final String TABLE_HALL_OF_FAME = L006TournamentArchiveStore.TABLE_HALL_OF_FAME;
  public static final long DEFAULT_HALL_OF_FAME_DISPLAY_WINDOW_MS = 14L * 24L * 60L * 60L * 1000L;

  @FunctionalInterface
  private interface SqlWork<T> {
    T run(Connection conn) throws SQLException;
  }

  private L006TournamentArchiveService() {}

  public static void ensureSchema(P12WaveStateDao dao) {
    Objects.requireNonNull(dao, "dao");
    dao.runAtomic(true, conn -> {
      L006TournamentArchiveStore.ensureSchema(conn);
      return null;
    });
  }

  public static void ensureSchema(Database db) {
    runOnDb(db, "Failed to initialize L006 tournament archive schema", conn -> {
      L006TournamentArchiveStore.ensureSchema(conn);
      return null;
    });
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    L006TournamentArchiveStore.ensureSchema(conn);
  }

  public static boolean freezeMatchSnapshot(
      P12WaveStateDao dao,
      int seasonId, int roundNumber, int slotIndex,
      long redOid, String redNameFrozen, long blueOid, String blueNameFrozen,
      int redWins, int blueWins, long frozenAtMs) {
    Objects.requireNonNull(dao, "dao");
    validateSnapshotArgs(
        seasonId, roundNumber, slotIndex, redOid, redNameFrozen,
        blueOid, blueNameFrozen, redWins, blueWins, frozenAtMs);
    return dao.runAtomic(
        true,
        conn -> L006TournamentArchiveStore.insertSnapshotIfAbsent(
            conn, seasonId, roundNumber, slotIndex, redOid, redNameFrozen,
            blueOid, blueNameFrozen, redWins, blueWins, frozenAtMs));
  }

  public static boolean freezeMatchSnapshot(
      Database db,
      int seasonId, int roundNumber, int slotIndex,
      long redOid, String redNameFrozen, long blueOid, String blueNameFrozen,
      int redWins, int blueWins, long frozenAtMs) {
    validateSnapshotArgs(
        seasonId, roundNumber, slotIndex, redOid, redNameFrozen,
        blueOid, blueNameFrozen, redWins, blueWins, frozenAtMs);
    return runOnDb(
        db,
        "Failed to freeze tournament final snapshot",
        conn -> L006TournamentArchiveStore.insertSnapshotIfAbsent(
            conn, seasonId, roundNumber, slotIndex, redOid, redNameFrozen,
            blueOid, blueNameFrozen, redWins, blueWins, frozenAtMs));
  }

  public static int freezeRoundFromLiveMatches(
      P12WaveStateDao dao, int seasonId, int roundNumber, long frozenAtMs) {
    Objects.requireNonNull(dao, "dao");
    validateFreezeRoundArgs(seasonId, roundNumber, frozenAtMs);
    return dao.runAtomic(
        true,
        conn -> L006TournamentArchiveStore.insertRoundFromLiveMatches(
            conn, seasonId, roundNumber, frozenAtMs));
  }

  public static int freezeRoundFromLiveMatches(
      Database db, int seasonId, int roundNumber, long frozenAtMs) {
    validateFreezeRoundArgs(seasonId, roundNumber, frozenAtMs);
    return runOnDb(
        db,
        "Failed to freeze round from live matches",
        conn -> L006TournamentArchiveStore.insertRoundFromLiveMatches(
            conn, seasonId, roundNumber, frozenAtMs));
  }

  public static boolean archiveSeasonChampion(
      P12WaveStateDao dao,
      int seasonId, long winnerOid, String winnerNameFrozen,
      int finalsWins, int finalsLosses, long crownedAtMs, long displayUntilMs) {
    Objects.requireNonNull(dao, "dao");
    validateChampionArgs(
        seasonId, winnerOid, winnerNameFrozen, finalsWins, finalsLosses,
        crownedAtMs, displayUntilMs);
    return dao.runAtomic(
        true,
        conn -> L006TournamentArchiveStore.insertChampionIfAbsent(
            conn, seasonId, winnerOid, winnerNameFrozen,
            finalsWins, finalsLosses, crownedAtMs, displayUntilMs));
  }

  public static boolean archiveSeasonChampion(
      Database db,
      int seasonId, long winnerOid, String winnerNameFrozen,
      int finalsWins, int finalsLosses, long crownedAtMs, long displayUntilMs) {
    validateChampionArgs(
        seasonId, winnerOid, winnerNameFrozen, finalsWins, finalsLosses,
        crownedAtMs, displayUntilMs);
    return runOnDb(
        db,
        "Failed to archive tournament champion",
        conn -> L006TournamentArchiveStore.insertChampionIfAbsent(
            conn, seasonId, winnerOid, winnerNameFrozen,
            finalsWins, finalsLosses, crownedAtMs, displayUntilMs));
  }

  public static Optional<FinalistSnapshot> querySnapshot(
      P12WaveStateDao dao, int seasonId, int roundNumber, int slotIndex) {
    Objects.requireNonNull(dao, "dao");
    if (seasonId <= 0 || roundNumber <= 0 || slotIndex < 0) {
      return Optional.empty();
    }
    return dao.runRead(
        conn -> L006TournamentArchiveStore.querySnapshot(conn, seasonId, roundNumber, slotIndex));
  }

  public static Optional<FinalistSnapshot> querySnapshot(
      Database db, int seasonId, int roundNumber, int slotIndex) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0 || roundNumber <= 0 || slotIndex < 0) {
      return Optional.empty();
    }
    return runOnDb(
        db,
        "Failed to query tournament snapshot",
        conn -> L006TournamentArchiveStore.querySnapshot(conn, seasonId, roundNumber, slotIndex));
  }

  public static List<FinalistSnapshot> queryRoundSnapshots(
      P12WaveStateDao dao, int seasonId, int roundNumber) {
    Objects.requireNonNull(dao, "dao");
    if (seasonId <= 0 || roundNumber <= 0) {
      return List.of();
    }
    return dao.runRead(
        conn -> L006TournamentArchiveStore.queryRoundSnapshots(conn, seasonId, roundNumber));
  }

  public static List<FinalistSnapshot> queryRoundSnapshots(
      Database db, int seasonId, int roundNumber) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0 || roundNumber <= 0) {
      return List.of();
    }
    return runOnDb(
        db,
        "Failed to query round snapshots",
        conn -> L006TournamentArchiveStore.queryRoundSnapshots(conn, seasonId, roundNumber));
  }

  public static List<FinalistSnapshot> querySeasonSnapshots(P12WaveStateDao dao, int seasonId) {
    Objects.requireNonNull(dao, "dao");
    if (seasonId <= 0) {
      return List.of();
    }
    return dao.runRead(conn -> L006TournamentArchiveStore.querySeasonSnapshots(conn, seasonId));
  }

  public static List<FinalistSnapshot> querySeasonSnapshots(Database db, int seasonId) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0) {
      return List.of();
    }
    return runOnDb(
        db,
        "Failed to query season snapshots",
        conn -> L006TournamentArchiveStore.querySeasonSnapshots(conn, seasonId));
  }

  public static Optional<FinalistSnapshot> queryLatestFinalSnapshot(
      P12WaveStateDao dao, int seasonId) {
    Objects.requireNonNull(dao, "dao");
    if (seasonId <= 0) {
      return Optional.empty();
    }
    return dao.runRead(conn -> L006TournamentArchiveStore.queryLatestFinalSnapshot(conn, seasonId));
  }

  public static Optional<FinalistSnapshot> queryLatestFinalSnapshot(Database db, int seasonId) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0) {
      return Optional.empty();
    }
    return runOnDb(
        db,
        "Failed to query latest final snapshot",
        conn -> L006TournamentArchiveStore.queryLatestFinalSnapshot(conn, seasonId));
  }

  public static List<FinalistSnapshot> querySnapshotsByPlayerOid(
      P12WaveStateDao dao, long playerOid) {
    Objects.requireNonNull(dao, "dao");
    if (playerOid <= 0L) {
      return List.of();
    }
    return dao.runRead(
        conn -> L006TournamentArchiveStore.querySnapshotsByPlayerOid(conn, playerOid));
  }

  public static List<FinalistSnapshot> querySnapshotsByPlayerOid(Database db, long playerOid) {
    Objects.requireNonNull(db, "db");
    if (playerOid <= 0L) {
      return List.of();
    }
    return runOnDb(
        db,
        "Failed to query snapshots by player OID",
        conn -> L006TournamentArchiveStore.querySnapshotsByPlayerOid(conn, playerOid));
  }

  public static Optional<HallOfFameEntry> queryDisplayChampion(
      P12WaveStateDao dao, int currentSeasonId, long nowMs) {
    Objects.requireNonNull(dao, "dao");
    if (currentSeasonId <= 0 || nowMs < 0L) {
      return Optional.empty();
    }
    return dao.runRead(
        conn -> L006TournamentArchiveStore.queryDisplayChampion(conn, currentSeasonId, nowMs));
  }

  public static Optional<HallOfFameEntry> queryDisplayChampion(
      Database db, int currentSeasonId, long nowMs) {
    Objects.requireNonNull(db, "db");
    if (currentSeasonId <= 0 || nowMs < 0L) {
      return Optional.empty();
    }
    return runOnDb(
        db,
        "Failed to query display champion",
        conn -> L006TournamentArchiveStore.queryDisplayChampion(conn, currentSeasonId, nowMs));
  }

  public static Optional<HallOfFameEntry> resolveWinnerDisplay(
      P12WaveStateDao dao, int currentSeasonId, long nowMs) {
    return queryDisplayChampion(dao, currentSeasonId, nowMs);
  }

  public static Optional<HallOfFameEntry> resolveWinnerDisplay(
      Database db, int currentSeasonId, long nowMs) {
    return queryDisplayChampion(db, currentSeasonId, nowMs);
  }

  public static Optional<HallOfFameEntry> queryHallOfFameBySeason(
      P12WaveStateDao dao, int seasonId) {
    Objects.requireNonNull(dao, "dao");
    if (seasonId <= 0) {
      return Optional.empty();
    }
    return dao.runRead(conn -> L006TournamentArchiveStore.queryHallOfFameBySeason(conn, seasonId));
  }

  public static Optional<HallOfFameEntry> queryHallOfFameBySeason(Database db, int seasonId) {
    Objects.requireNonNull(db, "db");
    if (seasonId <= 0) {
      return Optional.empty();
    }
    return runOnDb(
        db,
        "Failed to query Hall of Fame by season",
        conn -> L006TournamentArchiveStore.queryHallOfFameBySeason(conn, seasonId));
  }

  public static List<HallOfFameEntry> queryHallOfFameByWinnerOid(
      P12WaveStateDao dao, long winnerOid) {
    Objects.requireNonNull(dao, "dao");
    if (winnerOid <= 0L) {
      return List.of();
    }
    return dao.runRead(
        conn -> L006TournamentArchiveStore.queryHallOfFameByWinnerOid(conn, winnerOid));
  }

  public static List<HallOfFameEntry> queryHallOfFameByWinnerOid(Database db, long winnerOid) {
    Objects.requireNonNull(db, "db");
    if (winnerOid <= 0L) {
      return List.of();
    }
    return runOnDb(
        db,
        "Failed to query Hall of Fame by winner OID",
        conn -> L006TournamentArchiveStore.queryHallOfFameByWinnerOid(conn, winnerOid));
  }

  public static Packet buildFinalPlayerIdsPacket(
      P12WaveStateDao dao, int seasonId, int roundNumber, int slotIndex) {
    return encodeFinalPlayerIdsPacket(querySnapshot(dao, seasonId, roundNumber, slotIndex));
  }

  public static Packet buildFinalPlayerIdsPacket(
      Database db, int seasonId, int roundNumber, int slotIndex) {
    return encodeFinalPlayerIdsPacket(querySnapshot(db, seasonId, roundNumber, slotIndex));
  }

  public static Packet buildLatestFinalPlayerIdsPacket(P12WaveStateDao dao, int seasonId) {
    return encodeFinalPlayerIdsPacket(queryLatestFinalSnapshot(dao, seasonId));
  }

  public static Packet buildLatestFinalPlayerIdsPacket(Database db, int seasonId) {
    return encodeFinalPlayerIdsPacket(queryLatestFinalSnapshot(db, seasonId));
  }

  public static Packet buildWinnerPacket(P12WaveStateDao dao, int currentSeasonId, long nowMs) {
    return encodeWinnerPacket(queryDisplayChampion(dao, currentSeasonId, nowMs));
  }

  public static Packet buildWinnerPacket(Database db, int currentSeasonId, long nowMs) {
    return encodeWinnerPacket(queryDisplayChampion(db, currentSeasonId, nowMs));
  }

  public static void populateFinalPlayerIdsOverrides(
      P12WaveStateDao dao, int seasonId, Map<String, Object> overrides) {
    Objects.requireNonNull(overrides, "overrides");
    writeFinalPlayerIdsOverrides(queryLatestFinalSnapshot(dao, seasonId), overrides);
  }

  public static void populateFinalPlayerIdsOverrides(
      Database db, int seasonId, Map<String, Object> overrides) {
    Objects.requireNonNull(overrides, "overrides");
    writeFinalPlayerIdsOverrides(queryLatestFinalSnapshot(db, seasonId), overrides);
  }

  public static void populateWinnerOverrides(
      P12WaveStateDao dao, int currentSeasonId, long nowMs, Map<String, Object> overrides) {
    Objects.requireNonNull(overrides, "overrides");
    writeWinnerOverrides(queryDisplayChampion(dao, currentSeasonId, nowMs), overrides);
  }

  public static void populateWinnerOverrides(
      Database db, int currentSeasonId, long nowMs, Map<String, Object> overrides) {
    Objects.requireNonNull(overrides, "overrides");
    writeWinnerOverrides(queryDisplayChampion(db, currentSeasonId, nowMs), overrides);
  }

  private static <T> T runOnDb(Database db, String errorMessage, SqlWork<T> work) {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      return work.run(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException(errorMessage, failure);
    }
  }

  private static Packet encodeFinalPlayerIdsPacket(Optional<FinalistSnapshot> snap) {
    if (snap.isEmpty()) {
      return L006TournamentWireCodec.encodeFinalPlayerIds("", "");
    }
    return L006TournamentWireCodec.encodeFinalPlayerIds(
        snap.get().redNameFrozen(), snap.get().blueNameFrozen());
  }

  private static Packet encodeWinnerPacket(Optional<HallOfFameEntry> champion) {
    String name = champion.map(HallOfFameEntry::winnerNameFrozen).orElse("");
    return L006TournamentWireCodec.encodeTournamentWinner(name);
  }

  private static void writeFinalPlayerIdsOverrides(
      Optional<FinalistSnapshot> snap, Map<String, Object> overrides) {
    overrides.put("key", snap.map(FinalistSnapshot::redNameFrozen).orElse(""));
    overrides.put("value", snap.map(FinalistSnapshot::blueNameFrozen).orElse(""));
    overrides.put("TotalCount", snap.isPresent() ? 2L : 0L);
    overrides.put("Result", 0);
  }

  private static void writeWinnerOverrides(
      Optional<HallOfFameEntry> champion, Map<String, Object> overrides) {
    overrides.put("WinnerPlayerId", champion.map(HallOfFameEntry::winnerNameFrozen).orElse(""));
    overrides.put("TotalCount", champion.isPresent() ? 1L : 0L);
    overrides.put("Result", 0);
  }

  private static void validateFreezeRoundArgs(int seasonId, int roundNumber, long frozenAtMs) {
    if (seasonId <= 0 || roundNumber <= 0 || frozenAtMs < 0L) {
      throw new IllegalArgumentException(
          "Invalid round freeze arguments: season=" + seasonId
              + ", round=" + roundNumber + ", frozenAtMs=" + frozenAtMs);
    }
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
