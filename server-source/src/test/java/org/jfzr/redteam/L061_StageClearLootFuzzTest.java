// 【模块职责】L061 红队复现与防护验证套件：实证 ChaosTower_Rank+HERO 跨模式入榜与 1..9 档越级领奖，并验证胶囊拦截与正常 Arena 放行。
// 【上游入口与下游输出】独立 main 入口；驱动 StageG12LifecycleBridge、StageRankingStore、StageGradedRewardStore 与 P12WaveRouter。
// 【线程模型与不变量】所有用例在隔离临时 SQLite 库中执行，退出前关闭 P12WaveRouter 批引擎与数据库连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_StageSettlementModeGuard 或跨模式结算链路后运行本测试。

package org.jfzr.redteam;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard.RankingMode;
import org.jfzr.session.Session;

public final class L061_StageClearLootFuzzTest {
  private static int assertions = 0;

  private L061_StageClearLootFuzzTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L061 FAILED: " + label);
    }
    assertions++;
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("l061-" + charId, null, null);
    session.accountId(charId);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(charId * 10);
    return session;
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INT, name TEXT, class_id INT, "
              + "level INT NOT NULL, exp INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
              + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
              + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute("CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
      st.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE stage_clear_commit("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
              + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL, "
              + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL, "
              + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
              + "PRIMARY KEY(character_id, run_id))");
      st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level', '70')");
      st.execute("INSERT INTO character_exp_curve VALUES(60, 10000), (61, 12000), (62, 15000), (70, 50000)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(101, 'Consume_ArenaTierBox', 'CONSUME_TAB', 999, 0, 'HIGH', 0.0)");
      StageRankingStore.ensureSchema(conn);
      StageGradedRewardStore.ensureSchema(conn);
    }
  }

  private static void seedCharacterAndTiers(Database db, P12WaveStateDao dao, int charId, String name)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR IGNORE INTO game_character(id, account_id, name, class_id, level, exp) "
                    + "VALUES(?, ?, ?, 2, 60, 0)")) {
      ps.setInt(1, charId);
      ps.setInt(2, charId);
      ps.setString(3, name);
      ps.executeUpdate();
    }
    for (int tier = 1; tier <= 9; tier++) {
      StageGradedRewardStore.configureTierReward(
          dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, tier, "Consume_ArenaTierBox", tier, tier * 100L);
    }
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add);
    check(handled, "opcode 0x" + Integer.toHexString(opcode) + " handled");
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(schema != null && replies.size() == 1, "single S2C reply emitted");
    PacketReader reader = new PacketReader(replies.get(0).body());
    LinkedHashMap<String, Object> decoded = new LinkedHashMap<>();
    for (P12BinaryWireCodec.FieldSpec field : schema.fields()) {
      decoded.put(field.name(), readField(field, reader));
    }
    return decoded;
  }

  private static Object readField(P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    return switch (field.type()) {
      case "wstring" -> QuestCodec.readString(reader);
      case "u32", "i32" -> reader.u32();
      case "map" -> readMapField(field, reader);
      default -> throw new IllegalArgumentException("Unexpected field type: " + field.type());
    };
  }

  private static Map<String, Long> readMapField(
      P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "map tag " + field.name());
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map type " + field.name());
    int count = (int) reader.u32();
    LinkedHashMap<String, Long> out = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = QuestCodec.readString(reader);
      out.put(key, reader.u32());
    }
    return out;
  }

  private static long asLong(Map<String, Object> decoded, String field) {
    Object val = decoded.get(field);
    return val instanceof Number n ? n.longValue() : -1L;
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  /**
   * Part 1: Reproduces the unpatched vulnerability in StageG12LifecycleBridge where
   * ChaosTower_Rank + HERO pollutes BOARD_ARENA with clear_sector_count=9 and unlocks 1..9 graded tiers.
   */
  private static void verifyBaselineExploitReproduction(Path tempDir) throws Exception {
    Database db = new Database(tempDir.resolve("l061_baseline_exploit.db").toString());
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    try {
      seedDatabase(db);
      seedCharacterAndTiers(db, dao, 6101, "ExploitTowerHero");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO stage_clear_commit "
                + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold, body_hash) "
                + "VALUES (6101, 'run-chaos-hero-01', 'ChaosTower_Rank', 'HERO', 25.0, 3000, 2000, 'h-exploit')");
      }
      Session attacker = makeSession(6101, "ExploitTowerHero");
      int synced = StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 6101, attacker);
      check(synced == 1, "baseline unpatched bridge consumed ChaosTower_Rank commit");
      long arenaSectors =
          queryLong(
              db,
              "SELECT clear_sector_count FROM g12_stage_wave_rank WHERE board_type=? AND character_id=?",
              StageRankingStore.BOARD_ARENA,
              6101);
      check(arenaSectors == 9L, "baseline exploit: ChaosTower_Rank+HERO polluted BOARD_ARENA=9");
      long gradedSectors =
          queryLong(
              db,
              "SELECT cleared_sectors FROM g12_graded_stage_progress WHERE character_id=? AND stage_id=?",
              6101,
              StageGradedRewardStore.DEFAULT_GRADED_STAGE);
      check(gradedSectors == 9L, "baseline exploit: ARENA_GRADED escalated to 9 tiers");
      int claimedTiers = countClaimedGradedTiers(db, attacker, 1, 9);
      check(claimedTiers == 9, "baseline exploit: 0x7408 granted all 1..9 tiers from ChaosTower_Rank+HERO");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static int countClaimedGradedTiers(Database db, Session session, int fromTier, int toTier) {
    int claimed = 0;
    for (int tier = fromTier; tier <= toTier; tier++) {
      Map<String, Object> reply =
          dispatchAndDecode(
              db, session, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(tier).toByteArray());
      if (asLong(reply, "ClearedSectorCount") == (long) tier) {
        claimed++;
      }
    }
    return claimed;
  }

  private static void verifyIndependentAndDecoyRejection() {
    String[] blockedIndependent = {
      ChaosTower.ID, "chaostower_rank", " CHAOSTOWER_RANK ", "ChaosTower_Rank\t", "", "   ", null
    };
    for (String stageId : blockedIndependent) {
      check(
          !L061_StageSettlementModeGuard.isStandardClearEligible(stageId),
          "isStandardClearEligible rejects independent/blank stage: " + stageId);
      check(
          L061_StageSettlementModeGuard.classifyRankingMode(stageId) == RankingMode.STANDARD,
          "classifyRankingMode never routes independent/blank to ARENA/MONSTER_WAVE: " + stageId);
    }

    String[] substringDecoys = {
      "ChaosTower_Rank",
      "Event_ChaosTrial",
      "Chaos_Stage01",
      "Tower_Floor99",
      "DarkTower_Boss",
      "Infinite_Dungeon01",
      "Graded_FakeStage",
      "Arena_Village01",
      "Pvp_Arena01",
      "MonsterWave_Town01",
      "Wave_Fake01",
      "Ep01Stage01",
      "Ep09_Chaos_Tower_Infinite_Graded_Arena"
    };
    for (String decoy : substringDecoys) {
      check(
          L061_StageSettlementModeGuard.classifyRankingMode(decoy) == RankingMode.STANDARD,
          "substring decoy classified as STANDARD: " + decoy);
      check(!L061_StageSettlementModeGuard.isArenaStage(decoy), "decoy not Arena: " + decoy);
      check(!L061_StageSettlementModeGuard.isMonsterWaveStage(decoy), "decoy not MonsterWave: " + decoy);
    }
  }

  private static void verifyWhitelistAndSectorAuthority() {
    String[] validArena = {"ARENA_GRADED", "arena_graded", "Arena_Stage01", " arena_stage02 ", "Arena_Stage03"};
    for (String arena : validArena) {
      check(L061_StageSettlementModeGuard.isStandardClearEligible(arena), "arena clear eligible: " + arena);
      check(
          L061_StageSettlementModeGuard.classifyRankingMode(arena) == RankingMode.ARENA,
          "arena classified as ARENA: " + arena);
    }
    String[] validWave = {
      "MonsterWave_Stage01", "monsterwave_stage02", "MonsterWave_Stage03", "Event_MonsterWave"
    };
    for (String wave : validWave) {
      check(L061_StageSettlementModeGuard.isStandardClearEligible(wave), "wave clear eligible: " + wave);
      check(
          L061_StageSettlementModeGuard.classifyRankingMode(wave) == RankingMode.MONSTER_WAVE,
          "wave classified as MONSTER_WAVE: " + wave);
    }

    check(L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(Integer.MIN_VALUE) == 1, "min int -> 1");
    check(L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(-3) == 1, "negative -> 1");
    check(L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(0) == 1, "zero -> 1");
    check(L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(1) == 1, "HERO 1 sector -> 1 (not 9)");
    check(L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(4) == 4, "4 sectors -> 4");
    check(
        L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(999_999)
            == StageRankingStore.MAX_CLEAR_SECTORS,
        "overflow clamped to MAX_CLEAR_SECTORS");

    Set<String> mixedRoomSectors = new LinkedHashSet<>();
    mixedRoomSectors.add("Arena_Stage01/Sector01");
    mixedRoomSectors.add("ChaosTower_Rank/Floor1");
    mixedRoomSectors.add("ChaosTower_Rank/Floor2");
    check(
        L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(mixedRoomSectors, "Arena_Stage01") == 1,
        "room sector counter isolates Arena_Stage01 prefix from ChaosTower floors");
  }

  /**
   * Simulates the 1-line guarded settlement & G12 sync pipeline documented in L061_exploit_dossier.md.
   */
  private static boolean guardedBridgeRecord(
      P12WaveStateDao dao,
      int characterId,
      String playerName,
      String stageId,
      int recordedRoomSectors,
      long clearTimeMs) {
    if (!L061_StageSettlementModeGuard.isStandardClearEligible(stageId)) {
      return false;
    }
    RankingMode mode = L061_StageSettlementModeGuard.classifyRankingMode(stageId);
    int clearedSectors = L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(recordedRoomSectors);
    int score = clearedSectors * 1000;
    boolean overcome = clearedSectors >= 4;
    if (mode == RankingMode.ARENA) {
      StageRankingStore.recordArenaClear(
          dao, characterId, playerName, 2, 60, clearedSectors, score, clearTimeMs, 1000L, overcome);
      StageGradedRewardStore.recordGradedClear(
          dao, characterId, StageGradedRewardStore.DEFAULT_GRADED_STAGE, clearedSectors, 2, clearTimeMs);
      return true;
    }
    if (mode == RankingMode.MONSTER_WAVE) {
      StageRankingStore.recordMonsterWaveClear(
          dao, characterId, playerName, 2, 60, clearedSectors, score, clearTimeMs, 1000L, overcome);
      return true;
    }
    return false;
  }

  private static void verifyChaosTowerBlockedEndToEnd(Database db, P12WaveStateDao dao) throws Exception {
    boolean towerAccepted = guardedBridgeRecord(dao, 6201, "BlockedTowerUser", ChaosTower.ID, 5, 25_000L);
    check(!towerAccepted, "guarded pipeline rejects ChaosTower_Rank + HERO");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_stage_wave_rank WHERE board_type=? AND character_id=?",
                StageRankingStore.BOARD_ARENA,
                6201)
            == 0L,
        "ChaosTower_Rank wrote 0 rows to BOARD_ARENA");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_graded_stage_progress WHERE character_id=? AND stage_id=?",
                6201,
                StageGradedRewardStore.DEFAULT_GRADED_STAGE)
            == 0L,
        "ChaosTower_Rank wrote 0 rows to ARENA_GRADED");
    Session blockedSession = makeSession(6201, "BlockedTowerUser");
    Map<String, Object> blockedClaim =
        dispatchAndDecode(
            db, blockedSession, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(1).toByteArray());
    check(asLong(blockedClaim, "ClearedSectorCount") == 0L, "0x7408 rejects tier 1 for blocked ChaosTower user");
  }

  private static void verifyLegitArenaAndWaveProgression(Database db, P12WaveStateDao dao) throws Exception {
    check(guardedBridgeRecord(dao, 6202, "LegitArenaHero", "Arena_Stage01", 1, 20_000L), "legit Arena 1 sector");
    check(
        queryLong(
                db,
                "SELECT clear_sector_count FROM g12_stage_wave_rank WHERE board_type=? AND character_id=?",
                StageRankingStore.BOARD_ARENA,
                6202)
            == 1L,
        "Arena HERO with 1 actual cleared sector records clear_sector_count=1 (no HERO->9 escalation)");

    Session arenaSession = makeSession(6202, "LegitArenaHero");
    Map<String, Object> tier1 =
        dispatchAndDecode(
            db, arenaSession, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(1).toByteArray());
    check(asLong(tier1, "ClearedSectorCount") == 1L, "legit Arena tier 1 granted");
    Map<String, Object> tier2Blocked =
        dispatchAndDecode(
            db, arenaSession, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(2).toByteArray());
    check(asLong(tier2Blocked, "ClearedSectorCount") == 0L, "legit Arena tier 2 blocked when only 1 sector cleared");
    Map<String, Object> tier9Blocked =
        dispatchAndDecode(
            db, arenaSession, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(9).toByteArray());
    check(asLong(tier9Blocked, "ClearedSectorCount") == 0L, "legit Arena tier 9 blocked (HERO->9 prevented)");

    check(guardedBridgeRecord(dao, 6202, "LegitArenaHero", "Arena_Stage01", 3, 45_000L), "legit Arena 3 sectors");
    Map<String, Object> tier3 =
        dispatchAndDecode(
            db, arenaSession, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(3).toByteArray());
    check(asLong(tier3, "ClearedSectorCount") == 3L, "legit Arena tier 3 granted after 3 real sectors");
    Map<String, Object> tier4Blocked =
        dispatchAndDecode(
            db, arenaSession, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(4).toByteArray());
    check(asLong(tier4Blocked, "ClearedSectorCount") == 0L, "legit Arena tier 4 still blocked");

    check(guardedBridgeRecord(dao, 6203, "LegitWaveHero", "MonsterWave_Stage01", 6, 55_000L), "legit MonsterWave");
    check(
        queryLong(
                db,
                "SELECT clear_sector_count FROM g12_stage_wave_rank WHERE board_type=? AND character_id=?",
                StageRankingStore.BOARD_MONSTER_WAVE,
                6203)
            == 6L,
        "MonsterWave recorded 6 real sectors on BOARD_MONSTER_WAVE");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_stage_wave_rank WHERE board_type=? AND character_id=?",
                StageRankingStore.BOARD_ARENA,
                6203)
            == 0L,
        "MonsterWave did not pollute BOARD_ARENA");
  }

  private static void verifyGuardedIsolationAndLegitimateFlow(Path tempDir) throws Exception {
    Database db = new Database(tempDir.resolve("l061_guarded_flow.db").toString());
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    try {
      seedDatabase(db);
      seedCharacterAndTiers(db, dao, 6201, "BlockedTowerUser");
      seedCharacterAndTiers(db, dao, 6202, "LegitArenaHero");
      seedCharacterAndTiers(db, dao, 6203, "LegitWaveHero");
      verifyChaosTowerBlockedEndToEnd(db, dao);
      verifyLegitArenaAndWaveProgression(db, dao);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l061-stage-settlement-guard-");
    try {
      verifyBaselineExploitReproduction(tempDir);
      verifyIndependentAndDecoyRejection();
      verifyWhitelistAndSectorAuthority();
      verifyGuardedIsolationAndLegitimateFlow(tempDir);
      System.out.println("{\"l061Assertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        List<Path> paths = stream.sorted(java.util.Comparator.reverseOrder()).toList();
        for (Path path : paths) {
          Files.deleteIfExists(path);
        }
      }
    }
  }
}
