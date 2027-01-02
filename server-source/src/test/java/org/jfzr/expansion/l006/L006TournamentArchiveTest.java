// 【模块职责】验证 L006 锦标赛按轮次 OID 冻结快照、改名断线追溯、跨期冠军殿堂展示窗口及 0x8515/0x9758 逐字节编解码。
// 【上游入口与下游输出】独立使用临时 SQLite 库测试 L006TournamentArchiveService 与 L006TournamentWireCodec，并对拍 P12BinaryWireCodec。
// 【线程模型与不变量】单 JVM 串行断言空库零建表、快照不可变、窗口边界精确、线协议逐字节一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L006 归档或线协议逻辑后必须运行本测试套件。
package org.jfzr.expansion.l006;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.expansion.l006.L006TournamentWireCodec.FinalPlayerPair;
import org.jfzr.expansion.l006.L006TournamentWireCodec.FinalistSnapshot;
import org.jfzr.expansion.l006.L006TournamentWireCodec.HallOfFameEntry;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;

public final class L006TournamentArchiveTest {
  private L006TournamentArchiveTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l006-tourn-archive-test-");
    Path dbPath = dir.resolve("l006_tourn.db");
    Path fallbackDbPath = dir.resolve("l006_tourn_window_fallback.db");
    try (Database db = new Database(dbPath.toString());
        Database fallbackDb = new Database(fallbackDbPath.toString())) {
      testEmptyDbReadOnly(db);
      testMultiRoundFreezeAndImmutability(db);
      testRenameDisconnectAndLiveTableTraceability(db);
      testHallOfFameCrossSeasonWindow(db);
      testWireCodecByteExactParity(db);
      testInputAndWireValidation(db);
      testExpiredLatestChampionDoesNotResurrectOlder(fallbackDb);
      testChampionLowerBoundBeforeCrownedAt(fallbackDb);
      testCrossSeasonLatestFinalSnapshotFallback(fallbackDb);
    } finally {
      deleteDbFiles(dbPath);
      deleteDbFiles(fallbackDbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L006TournamentArchiveTest (all 9 suites passed)");
  }

  private static void testEmptyDbReadOnly(Database db) throws Exception {
    check(L006TournamentArchiveService.queryRoundSnapshots(db, 1, 1).isEmpty(), "empty round list");
    check(L006TournamentArchiveService.querySeasonSnapshots(db, 1).isEmpty(), "empty season list");
    check(L006TournamentArchiveService.queryLatestFinalSnapshot(db, 1).isEmpty(), "empty latest");
    check(L006TournamentArchiveService.querySnapshotsByPlayerOid(db, 1001L).isEmpty(), "empty oid");
    check(L006TournamentArchiveService.queryDisplayChampion(db, 1, 1000L).isEmpty(), "empty champ");

    Packet emptyFinal = L006TournamentArchiveService.buildLatestFinalPlayerIdsPacket(db, 1);
    check(emptyFinal.opcode() == L006TournamentWireCodec.OP_S2C_FINAL_PLAYER_IDS, "0x8515 opcode");
    FinalPlayerPair decodedPair = L006TournamentWireCodec.decodeFinalPlayerIds(emptyFinal.body());
    check("".equals(decodedPair.redName()) && "".equals(decodedPair.blueName()), "empty 0x8515");

    Packet emptyWinner = L006TournamentArchiveService.buildWinnerPacket(db, 1, 1000L);
    check(emptyWinner.opcode() == L006TournamentWireCodec.OP_S2C_TOURNAMENT_WINNER, "0x9758 opcode");
    check("".equals(L006TournamentWireCodec.decodeTournamentWinner(emptyWinner.body())), "empty 0x9758");

    try (Connection conn = db.open()) {
      check(!tableExists(conn, L006TournamentArchiveService.TABLE_FINAL_SNAPSHOT), "no snap table");
      check(!tableExists(conn, L006TournamentArchiveService.TABLE_HALL_OF_FAME), "no hof table");
    }
  }

  private static void testMultiRoundFreezeAndImmutability(Database db) {
    // Round 1 (semifinals): 2 slots
    boolean r1s0 = L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 1, 0, 1001L, "剑魔Alpha", 1002L, "霜语Beta", 2, 1, 100_000L);
    boolean r1s1 = L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 1, 1, 1003L, "影刃Gamma", 1004L, "天狼Delta", 2, 0, 100_500L);
    // Round 2 (finals): 1 slot
    boolean r2s0 = L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 2, 0, 1001L, "剑魔Alpha", 1003L, "影刃Gamma", 3, 2, 200_000L);
    check(r1s0 && r1s1 && r2s0, "all 3 slots newly frozen");

    // Attempt to overwrite frozen Round 2 Slot 0 after rename/disconnect -> must be ignored
    boolean overwrite = L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 2, 0, 1001L, "改名后的Alpha", 1003L, "断线重连Gamma", 0, 3, 250_000L);
    check(!overwrite, "re-freeze must not overwrite immutable snapshot");

    List<FinalistSnapshot> round1 = L006TournamentArchiveService.queryRoundSnapshots(db, 1, 1);
    check(round1.size() == 2, "round 1 has 2 slots");
    check(round1.get(0).slotIndex() == 0 && "剑魔Alpha".equals(round1.get(0).redNameFrozen()), "r1s0");
    check(round1.get(1).slotIndex() == 1 && "天狼Delta".equals(round1.get(1).blueNameFrozen()), "r1s1");

    Optional<FinalistSnapshot> finals = L006TournamentArchiveService.querySnapshot(db, 1, 2, 0);
    check(finals.isPresent(), "round 2 slot 0 exists");
    check("剑魔Alpha".equals(finals.get().redNameFrozen()), "frozen red name preserved");
    check("影刃Gamma".equals(finals.get().blueNameFrozen()), "frozen blue name preserved");
    check(finals.get().redWins() == 3 && finals.get().blueWins() == 2, "frozen score preserved");
    check(finals.get().frozenAt() == 200_000L, "frozen timestamp preserved");

    Optional<FinalistSnapshot> latest = L006TournamentArchiveService.queryLatestFinalSnapshot(db, 1);
    check(latest.isPresent() && latest.get().roundNumber() == 2, "latest is round 2 finals");
  }

  private static void testRenameDisconnectAndLiveTableTraceability(Database db) throws Exception {
    // Seed live pvp_tournament_match for Season 2 Round 1, freeze it, then mutate & delete live rows
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS pvp_tournament_match ("
          + "match_id INTEGER PRIMARY KEY AUTOINCREMENT, season_id INTEGER NOT NULL, "
          + "round_number INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "red_character_id INTEGER NOT NULL, red_player_name TEXT NOT NULL, "
          + "blue_character_id INTEGER NOT NULL, blue_player_name TEXT NOT NULL, "
          + "red_wins INTEGER NOT NULL, blue_wins INTEGER NOT NULL)");
      st.execute("INSERT INTO pvp_tournament_match "
          + "(season_id, round_number, slot_index, red_character_id, red_player_name, "
          + "blue_character_id, blue_player_name, red_wins, blue_wins) "
          + "VALUES (2, 1, 0, 1001, 'AlphaRenamedS2', 2005, 'OmegaS2', 2, 0)");
    }

    int frozenCount = L006TournamentArchiveService.freezeRoundFromLiveMatches(db, 2, 1, 300_000L);
    check(frozenCount == 1, "froze 1 live match slot");
    int repeatCount = L006TournamentArchiveService.freezeRoundFromLiveMatches(db, 2, 1, 301_000L);
    check(repeatCount == 0, "repeat freeze from live matches is idempotent");

    // Simulate player rename + disconnect + live table wipe
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE pvp_tournament_match SET red_player_name='DisconnectedGhost' WHERE season_id=2");
      st.execute("DELETE FROM pvp_tournament_match WHERE season_id=2");
    }

    // OID 1001 should trace across Season 1 R1, Season 1 R2, and Season 2 R1 with original frozen names
    List<FinalistSnapshot> oidHistory = L006TournamentArchiveService.querySnapshotsByPlayerOid(db, 1001L);
    check(oidHistory.size() == 3, "OID 1001 traced across 3 frozen matches");
    check(oidHistory.get(0).seasonId() == 1 && "剑魔Alpha".equals(oidHistory.get(0).redNameFrozen()), "s1r1");
    check(oidHistory.get(1).seasonId() == 1 && "剑魔Alpha".equals(oidHistory.get(1).redNameFrozen()), "s1r2");
    check(oidHistory.get(2).seasonId() == 2 && "AlphaRenamedS2".equals(oidHistory.get(2).redNameFrozen()), "s2r1");

    Packet s2Packet = L006TournamentArchiveService.buildFinalPlayerIdsPacket(db, 2, 1, 0);
    FinalPlayerPair s2Pair = L006TournamentWireCodec.decodeFinalPlayerIds(s2Packet.body());
    check("AlphaRenamedS2".equals(s2Pair.redName()) && "OmegaS2".equals(s2Pair.blueName()),
        "frozen 0x8515 unaffected by live table wipe");
  }

  private static void testHallOfFameCrossSeasonWindow(Database db) {
    long s1Crowned = 1_000_000L;
    long s1WindowEnd = 2_000_000L;
    boolean archivedS1 = L006TournamentArchiveService.archiveSeasonChampion(
        db, 1, 1001L, "剑魔Alpha", 3, 2, s1Crowned, s1WindowEnd);
    check(archivedS1, "season 1 champion archived");

    // Duplicate season 1 archive must not overwrite
    boolean dupS1 = L006TournamentArchiveService.archiveSeasonChampion(
        db, 1, 9999L, "FakeWinner", 3, 0, s1Crowned + 10L, s1WindowEnd + 10L);
    check(!dupS1, "season 1 archive is immutable");

    // Season 2 started (no S2 champion yet): inside window -> fallback to S1 champion
    Optional<HallOfFameEntry> midWindow =
        L006TournamentArchiveService.queryDisplayChampion(db, 2, 1_500_000L);
    check(midWindow.isPresent() && midWindow.get().seasonId() == 1
        && midWindow.get().winnerOid() == 1001L
        && "剑魔Alpha".equals(midWindow.get().winnerNameFrozen()),
        "season 2 falls back to season 1 champion within window");

    // Exact boundary nowMs == display_until -> still valid
    Optional<HallOfFameEntry> boundary =
        L006TournamentArchiveService.queryDisplayChampion(db, 2, s1WindowEnd);
    check(boundary.isPresent() && "剑魔Alpha".equals(boundary.get().winnerNameFrozen()),
        "exact display_until boundary is inclusive");

    Packet boundaryPacket = L006TournamentArchiveService.buildWinnerPacket(db, 2, s1WindowEnd);
    check("剑魔Alpha".equals(L006TournamentWireCodec.decodeTournamentWinner(boundaryPacket.body())),
        "0x9758 returns archived S1 champion at boundary");

    // Expired window (nowMs == display_until + 1) -> safely cleared
    Optional<HallOfFameEntry> expired =
        L006TournamentArchiveService.queryDisplayChampion(db, 2, s1WindowEnd + 1L);
    check(expired.isEmpty(), "expired display window returns empty");
    Packet expiredPacket = L006TournamentArchiveService.buildWinnerPacket(db, 2, s1WindowEnd + 1L);
    check("".equals(L006TournamentWireCodec.decodeTournamentWinner(expiredPacket.body())),
        "0x9758 safely cleared after window expires");

    // Season 2 crowns a new champion while S1 window is still active -> seamlessly switches to S2
    boolean archivedS2 = L006TournamentArchiveService.archiveSeasonChampion(
        db, 2, 1001L, "AlphaRenamedS2", 3, 1, 1_700_000L, 3_000_000L);
    check(archivedS2, "season 2 champion archived");

    Optional<HallOfFameEntry> switched =
        L006TournamentArchiveService.queryDisplayChampion(db, 2, 1_800_000L);
    check(switched.isPresent() && switched.get().seasonId() == 2
        && "AlphaRenamedS2".equals(switched.get().winnerNameFrozen()),
        "seamlessly switched to season 2 champion");

    Packet switchedPacket = L006TournamentArchiveService.buildWinnerPacket(db, 2, 1_800_000L);
    check("AlphaRenamedS2".equals(L006TournamentWireCodec.decodeTournamentWinner(switchedPacket.body())),
        "0x9758 returns new S2 champion");

    // OID traceability across multiple Hall of Fame seasons
    List<HallOfFameEntry> byOid = L006TournamentArchiveService.queryHallOfFameByWinnerOid(db, 1001L);
    check(byOid.size() == 2 && byOid.get(0).seasonId() == 1 && byOid.get(1).seasonId() == 2,
        "Hall of Fame traceable by winner OID across rename");
  }

  private static void testWireCodecByteExactParity(Database db) {
    // Verify tag hashes match p12_s2c_catalog.tsv:652
    check(OpcodeHash.hash16("PrevFinalPlayerIds") == L006TournamentWireCodec.TAG_PREV_FINAL_PLAYER_IDS,
        "PrevFinalPlayerIds hash16 == 32084");
    check(OpcodeHash.hash16("pair") == L006TournamentWireCodec.TYPE_PAIR,
        "pair hash16 == 45978");

    // 1. Byte-exact 0x8515 check against P12BinaryWireCodec
    Packet l006Final = L006TournamentArchiveService.buildLatestFinalPlayerIdsPacket(db, 1);
    Map<String, Object> finalOverrides = new LinkedHashMap<>();
    L006TournamentArchiveService.populateFinalPlayerIdsOverrides(db, 1, finalOverrides);
    Packet p12Final = P12BinaryWireCodec.encodeS2c(
        L006TournamentWireCodec.OP_S2C_FINAL_PLAYER_IDS, finalOverrides);
    check(Arrays.equals(l006Final.body(), p12Final.body()),
        "0x8515 bytes match P12BinaryWireCodec byte-for-byte");

    // Verify manual wire layout: u16(32084), u16(45978), u16(len+1), utf16le + 0x0000, ...
    byte[] expected8515 = new PacketWriter()
        .u16(32084)
        .u16(45978)
        .u16("剑魔Alpha".length() + 1)
        .bytes("剑魔Alpha".getBytes(StandardCharsets.UTF_16LE))
        .u16(0)
        .u16("影刃Gamma".length() + 1)
        .bytes("影刃Gamma".getBytes(StandardCharsets.UTF_16LE))
        .u16(0)
        .toByteArray();
    check(Arrays.equals(l006Final.body(), expected8515), "0x8515 matches exact raw wire bytes");

    Map<String, Object> p12DecodedFinal = P12BinaryWireCodec.decodeS2c(
        L006TournamentWireCodec.OP_S2C_FINAL_PLAYER_IDS, l006Final.body());
    check("剑魔Alpha".equals(p12DecodedFinal.get("key"))
        && "影刃Gamma".equals(p12DecodedFinal.get("value")),
        "P12BinaryWireCodec decodes 0x8515 cleanly");

    // 2. Byte-exact 0x9758 check against P12BinaryWireCodec
    Packet l006Winner = L006TournamentArchiveService.buildWinnerPacket(db, 2, 1_800_000L);
    Map<String, Object> winnerOverrides = new LinkedHashMap<>();
    L006TournamentArchiveService.populateWinnerOverrides(db, 2, 1_800_000L, winnerOverrides);
    Packet p12Winner = P12BinaryWireCodec.encodeS2c(
        L006TournamentWireCodec.OP_S2C_TOURNAMENT_WINNER, winnerOverrides);
    check(Arrays.equals(l006Winner.body(), p12Winner.body()),
        "0x9758 bytes match P12BinaryWireCodec byte-for-byte");

    Map<String, Object> p12DecodedWinner = P12BinaryWireCodec.decodeS2c(
        L006TournamentWireCodec.OP_S2C_TOURNAMENT_WINNER, l006Winner.body());
    check("AlphaRenamedS2".equals(p12DecodedWinner.get("WinnerPlayerId")),
        "P12BinaryWireCodec decodes 0x9758 cleanly");
  }

  private static void testInputAndWireValidation(Database db) {
    expectThrows(() -> L006TournamentArchiveService.freezeMatchSnapshot(
        db, 0, 1, 0, 1L, "A", 2L, "B", 1, 0, 1L), "season <= 0 rejected");
    expectThrows(() -> L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 1, 0, 10L, "A", 10L, "B", 1, 0, 1L), "duplicate red/blue OID rejected");
    expectThrows(() -> L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 1, 0, 10L, " ", 11L, "B", 1, 0, 1L), "blank frozen name rejected");
    expectThrows(() -> L006TournamentArchiveService.archiveSeasonChampion(
        db, 3, 10L, "Champ", 3, 0, 2000L, 1000L), "displayUntil < crownedAt rejected");

    // Corrupt wire packets rejected
    byte[] badTag = new PacketWriter().u16(12345).u16(45978).u16(1).u16(0).u16(1).u16(0).toByteArray();
    expectThrows(() -> L006TournamentWireCodec.decodeFinalPlayerIds(badTag), "bad 0x8515 tag");
    byte[] trailing = new PacketWriter().u16(1).u16(0).u8(0xFF).toByteArray();
    expectThrows(() -> L006TournamentWireCodec.decodeTournamentWinner(trailing), "trailing 0x9758 byte");
    byte[] unterminated = new PacketWriter().u16(1).u16(0x0041).toByteArray();
    expectThrows(() -> L006TournamentWireCodec.decodeTournamentWinner(unterminated), "unterminated wstring");
  }

  private static void testExpiredLatestChampionDoesNotResurrectOlder(Database db) {
    long dayMs = 86_400_000L;
    long s1Crowned = 10_000_000L;
    long s1DisplayUntil = s1Crowned + 30L * dayMs;
    long s2Crowned = s1Crowned + 5L * dayMs;
    long s2DisplayUntil = s2Crowned + 14L * dayMs;

    check(L006TournamentArchiveService.archiveSeasonChampion(
        db, 1, 3001L, "S1LongWindowChamp", 3, 1, s1Crowned, s1DisplayUntil), "archive S1 long window");
    check(L006TournamentArchiveService.archiveSeasonChampion(
        db, 2, 3002L, "S2ShortWindowChamp", 3, 2, s2Crowned, s2DisplayUntil), "archive S2 short window");

    Optional<HallOfFameEntry> activeS2 =
        L006TournamentArchiveService.queryDisplayChampion(db, 2, s2DisplayUntil);
    check(activeS2.isPresent() && activeS2.get().seasonId() == 2
        && "S2ShortWindowChamp".equals(activeS2.get().winnerNameFrozen()),
        "S2 champion active at exact display_until");

    long afterS2ExpiredBeforeS1Ends = s2DisplayUntil + 1L;
    check(afterS2ExpiredBeforeS1Ends < s1DisplayUntil, "S1 window still open when S2 expires");
    Optional<HallOfFameEntry> expiredS2 =
        L006TournamentArchiveService.queryDisplayChampion(db, 2, afterS2ExpiredBeforeS1Ends);
    check(expiredS2.isEmpty(), "expired S2 must return empty and never resurrect S1 champion");

    Packet expiredWinner = L006TournamentArchiveService.buildWinnerPacket(db, 2, afterS2ExpiredBeforeS1Ends);
    check("".equals(L006TournamentWireCodec.decodeTournamentWinner(expiredWinner.body())),
        "0x9758 returns empty string once latest season champion expires");
    Map<String, Object> winnerOverrides = new LinkedHashMap<>();
    L006TournamentArchiveService.populateWinnerOverrides(
        db, 2, afterS2ExpiredBeforeS1Ends, winnerOverrides);
    check("".equals(winnerOverrides.get("WinnerPlayerId"))
        && Long.valueOf(0L).equals(winnerOverrides.get("TotalCount")),
        "winner overrides cleared when latest season champion expires");
  }

  private static void testChampionLowerBoundBeforeCrownedAt(Database db) {
    long s3Crowned = 50_000_000_000L;
    long s3DisplayUntil = s3Crowned + 14L * 86_400_000L;
    check(L006TournamentArchiveService.archiveSeasonChampion(
        db, 3, 3003L, "S3FutureChamp", 3, 0, s3Crowned, s3DisplayUntil), "archive S3 champion");

    Optional<HallOfFameEntry> beforeCrowned =
        L006TournamentArchiveService.queryDisplayChampion(db, 3, s3Crowned - 1L);
    check(beforeCrowned.isEmpty(), "nowMs < crowned_at must return empty");

    Optional<HallOfFameEntry> atCrowned =
        L006TournamentArchiveService.queryDisplayChampion(db, 3, s3Crowned);
    check(atCrowned.isPresent() && atCrowned.get().seasonId() == 3
        && "S3FutureChamp".equals(atCrowned.get().winnerNameFrozen()),
        "nowMs == crowned_at is inclusive lower bound");
  }

  private static void testCrossSeasonLatestFinalSnapshotFallback(Database db) {
    check(L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 1, 0, 4001L, "S1SemiRed", 4002L, "S1SemiBlue", 2, 1, 100_000L), "freeze S1 R1");
    check(L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 2, 0, 4001L, "S1FinalRed", 4003L, "S1FinalBlue", 3, 2, 200_000L), "freeze S1 R2");

    // Switched to Season 2 with no Season 2 snapshots yet -> fallback to Season 1 finals
    Optional<FinalistSnapshot> fallback = L006TournamentArchiveService.queryLatestFinalSnapshot(db, 2);
    check(fallback.isPresent() && fallback.get().seasonId() == 1
        && fallback.get().roundNumber() == 2
        && "S1FinalRed".equals(fallback.get().redNameFrozen())
        && "S1FinalBlue".equals(fallback.get().blueNameFrozen()),
        "queryLatestFinalSnapshot(db, 2) falls back to Season 1 finals snapshot");

    Packet packet = L006TournamentArchiveService.buildLatestFinalPlayerIdsPacket(db, 2);
    FinalPlayerPair pair = L006TournamentWireCodec.decodeFinalPlayerIds(packet.body());
    check("S1FinalRed".equals(pair.redName()) && "S1FinalBlue".equals(pair.blueName()),
        "0x8515 packet falls back to Season 1 finalists");

    Map<String, Object> overrides = new LinkedHashMap<>();
    L006TournamentArchiveService.populateFinalPlayerIdsOverrides(db, 2, overrides);
    check("S1FinalRed".equals(overrides.get("key"))
        && "S1FinalBlue".equals(overrides.get("value"))
        && Long.valueOf(2L).equals(overrides.get("TotalCount")),
        "populateFinalPlayerIdsOverrides falls back to Season 1 finalists");

    // Single-season exact query semantics remain unchanged
    check(L006TournamentArchiveService.querySeasonSnapshots(db, 2).isEmpty(),
        "querySeasonSnapshots(db, 2) remains strictly scoped to Season 2");
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static boolean tableExists(Connection conn, String tableName) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void expectThrows(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
