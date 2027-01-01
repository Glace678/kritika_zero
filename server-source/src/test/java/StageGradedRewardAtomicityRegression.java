// 【模块职责】回归验证 StageGradedRewardStore 真实 ItemInfo 原子入包、缺失/满包回滚、经验升级同步与协议号检查点。
// 【上游入口与下游输出】独立 main 入口；驱动 P12WaveRouter/P12WaveHandlers 校验 0x7408 与数据库/回包一致性。
// 【线程模型与不变量】隔离临时 SQLite 数据库执行，退出前关闭 P12WaveRouter 批引擎与数据库连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageGradedRewardStore/Catalog/Exp 或 P12StockSyncSender 后运行本测试。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class StageGradedRewardAtomicityRegression {
  private static int assertions = 0;

  private StageGradedRewardAtomicityRegression() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("graded-atomic-" + charId, null, null);
    session.accountId(charId);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(charId * 10);
    return session;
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
      Object value =
          switch (field.type()) {
            case "wstring" -> QuestCodec.readString(reader);
            case "u32", "i32" -> reader.u32();
            case "map" -> readMapField(field, reader);
            default -> throw new IllegalArgumentException("Unexpected field type: " + field.type());
          };
      decoded.put(field.name(), value);
    }
    check(reader.remaining() == 0, "no trailing bytes in 0x33B0 reply");
    return decoded;
  }

  private static Map<String, Long> readMapField(
      P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "map tag " + field.name());
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map type " + field.name());
    int count = (int) reader.u32();
    LinkedHashMap<String, Long> out = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = QuestCodec.readString(reader);
      long val = reader.u32();
      out.put(key, val);
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Long> asLongMap(Map<String, Object> decoded, String field) {
    Object raw = decoded.get(field);
    check(raw instanceof Map<?, ?>, field + " decoded as map");
    return (Map<String, Long>) raw;
  }

  private static long asLong(Map<String, Object> decoded, String field) {
    Object val = decoded.get(field);
    return val instanceof Number n ? n.longValue() : -1L;
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, exp INTEGER NOT NULL DEFAULT 0)");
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

      st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level', '70')");
      st.execute("INSERT INTO character_exp_curve VALUES(10, 1000), (11, 1500), (12, 2000), (13, 3000)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(101, 'Consume_GradedPotion', 'CONSUME_TAB', 99, 0, 'MIDDLE', 0.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(102, 'Capped_GradedItem', 'CONSUME_TAB', 99, 2, 'HIGH', 0.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(103, 'Stock_GradedRelic', 'CONSUME_TAB', 99, 0, 'HIGH', 0.0)");
      st.execute("INSERT INTO game_character VALUES(501, 501, 10, 600)");
    }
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

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void verifyRealItemGrantAndIdempotency(Database db, P12WaveStateDao dao, Session hero)
      throws Exception {
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 2, "Consume_GradedPotion", 4, 200L);
    Map<String, Object> reply = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(2).toByteArray());
    check(asLong(reply, "ClearedSectorCount") == 2L, "tier 2 granted");
    check(Long.valueOf(200L).equals(asLongMap(reply, "Exps").get("AtomicHero")), "tier 2 Exps=200");
    check(
        Long.valueOf(4L).equals(asLongMap(reply, "SectorRewardItems").get("Consume_GradedPotion")),
        "tier 2 SectorRewardItems matches real ItemInfo item");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=? AND item_id=?",
                501,
                "Consume_GradedPotion")
            == 4L,
        "tier 2 real item atomically inserted into character_inventory");
    check(
        "Consume_GradedPotion"
            .equals(
                queryString(
                    db,
                    "SELECT item_id FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                    501,
                    2)),
        "tier 2 ledger records real item_id");
    check(
        queryLong(db, "SELECT level FROM game_character WHERE id=?", 501) == 10L
            && queryLong(db, "SELECT exp FROM game_character WHERE id=?", 501) == 800L,
        "tier 2 exp updated to 800 without premature level-up");

    // Duplicate claim rejected
    Map<String, Object> dup = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(2).toByteArray());
    check(asLong(dup, "ClearedSectorCount") == 0L, "duplicate tier 2 rejected");
    check(asLongMap(dup, "SectorRewardItems").isEmpty(), "duplicate tier 2 emits empty items");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=? AND item_id=?",
                501,
                "Consume_GradedPotion")
            == 4L,
        "duplicate tier 2 does not double-grant inventory item");
  }

  private static void verifyMissingItemInfoRollsBackAtomically(
      Database db, P12WaveStateDao dao, Session hero) throws Exception {
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 3, "Missing_Fake_Item_999", 2, 500L);
    Map<String, Object> rejected = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(3).toByteArray());
    check(asLong(rejected, "ClearedSectorCount") == 0L, "missing ItemInfo item rejected");
    check(asLongMap(rejected, "Exps").isEmpty(), "missing ItemInfo emits empty Exps");
    check(asLongMap(rejected, "SectorRewardItems").isEmpty(), "missing ItemInfo emits no fake SectorRewardItems");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_graded_reward_claim WHERE character_id=? AND reward_tier=?",
                501,
                3)
            == 0L,
        "missing ItemInfo rolls back claim row");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                501,
                3)
            == 0L,
        "missing ItemInfo rolls back ledger row");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=?", 501) == 800L,
        "missing ItemInfo rolls back exp mutation");

    // After fixing config to a valid ItemInfo item, tier 3 can be claimed cleanly
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 3, "Consume_GradedPotion", 2, 100L);
    Map<String, Object> fixed = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(3).toByteArray());
    check(asLong(fixed, "ClearedSectorCount") == 3L, "re-configured tier 3 succeeds after rollback");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=? AND item_id=?",
                501,
                "Consume_GradedPotion")
            == 6L,
        "tier 3 stacks onto existing inventory item (4 + 2 = 6)");
  }

  private static void verifyFullInventoryRollsBackAtomically(
      Database db, P12WaveStateDao dao, Session hero) throws Exception {
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 4, "Capped_GradedItem", 5, 500L);
    Map<String, Object> fullReject = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(4).toByteArray());
    check(asLong(fullReject, "ClearedSectorCount") == 0L, "over MaxPossessionLimit rejected");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_graded_reward_claim WHERE character_id=? AND reward_tier=?",
                501,
                4)
            == 0L,
        "inventory Full rolls back claim row");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                501,
                4)
            == 0L,
        "inventory Full rolls back ledger row");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=?", 501) == 900L,
        "inventory Full leaves exp untouched at 900");
  }

  private static void verifyUnconfiguredTierHasNoFakeItem(Database db, Session hero) throws Exception {
    Map<String, Object> tier1 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(1).toByteArray());
    check(asLong(tier1, "ClearedSectorCount") == 1L, "unconfigured tier 1 grants exp-only reward");
    check(
        asLongMap(tier1, "SectorRewardItems").isEmpty(),
        "unconfigured tier 1 never fabricates GradedReward_Tier1 in SectorRewardItems");
    check(
        "".equals(
            queryString(
                db,
                "SELECT item_id FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                501,
                1)),
        "unconfigured tier 1 ledger stores empty item_id");
    // exp was 900 + 1000 = 1900 -> level 10 costs 1000 -> level 11 with exp 900
    check(
        queryLong(db, "SELECT level FROM game_character WHERE id=?", 501) == 11L
            && queryLong(db, "SELECT exp FROM game_character WHERE id=?", 501) == 900L,
        "tier 1 exp 1000 levels character from 10(900) to 11(900)");
  }

  private static void verifyLevelUpAndOnlineSyncOverrides(
      Database db, P12WaveStateDao dao, Session hero) throws Exception {
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 5, "Stock_GradedRelic", 1, 2800L);
    // Current state: level 11, exp 900. +2800 = 3700 -> lv11 costs 1500 (rem 2200) -> lv12 costs 2000 (rem 200) -> lv13 exp 200
    P12BinaryWireCodec.RouteSchema schema =
        P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_GRADED_REWARD);
    Map<String, Object> overrides =
        P12WaveHandlers.applyBusinessLogic(
            dao,
            hero,
            schema,
            new Packet(
                P12CombatStageService.OP_REQUEST_GRADED_REWARD,
                new PacketWriter().u32(5).toByteArray()));
    check(Long.valueOf(5L).equals(overrides.get("ClearedSectorCount")), "tier 5 granted via WaveHandlers");
    check(
        queryLong(db, "SELECT level FROM game_character WHERE id=?", 501) == 13L
            && queryLong(db, "SELECT exp FROM game_character WHERE id=?", 501) == 200L,
        "tier 5 multi-level-up updates game_character to level 13 exp 200");
    Object syncChange = overrides.get(P12StockSaveBridge.PROGRESSION_SYNC_KEY);
    check(
        syncChange instanceof CharacterProgressionDao.Change change
            && change.applied()
            && change.before().level() == 11
            && change.after().level() == 13
            && change.after().exp() == 200L
            && change.amount() == 2800L,
        "online progression sync override carries exact multi-level-up Change");
    Object syncItems = overrides.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY);
    check(
        syncItems instanceof List<?> items
            && items.size() == 1
            && items.get(0) instanceof FeatureDb.InventoryChange inv
            && "Stock_GradedRelic".equals(inv.item().itemId())
            && inv.added() == 1,
        "online inventory sync override carries acquired Stock_GradedRelic change");
  }

  private static void verifyOpcodeDivergenceCheckpoints() {
    P12BinaryWireCodec.RouteSchema graded =
        P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_GRADED_REWARD);
    check(
        P12CombatStageService.OP_REQUEST_GRADED_REWARD == 0x7408
            && graded != null
            && graded.s2cOpcode() == 0x33B0,
        "RequestGradedReward retains 0x7408 -> 0x33B0 wire schema");
    P12BinaryWireCodec.RouteSchema stageLimit =
        P12BinaryWireCodec.route(P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT);
    check(
        P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT == 0xD9DC
            && stageLimit != null
            && stageLimit.s2cOpcode() == 0x70C4,
        "ListAccountStageLimit retains 0xD9DC -> 0x70C4 wire schema");
    List<StageGradedRewardStore.OpcodeAliasCheckpoint> checkpoints =
        StageGradedRewardStore.opcodeAliasCheckpoints();
    check(checkpoints.size() == 3, "3 opcode divergence checkpoints registered");
    check(
        checkpoints.get(0).wireSchemaOpcode() == 0x7408
            && checkpoints.get(0).formulaHashOpcode() == 0xA97D,
        "checkpoint[0] records RequestGradedReward 0x7408 vs 0xA97D");
    check(
        checkpoints.get(1).wireSchemaOpcode() == 0x33B0
            && checkpoints.get(1).formulaHashOpcode() == 0x8FF0,
        "checkpoint[1] records GradedRewardStageEnd 0x33B0 vs 0x8FF0");
    check(
        checkpoints.get(2).wireSchemaOpcode() == 0x70C4
            && checkpoints.get(2).formulaHashOpcode() == 0x6040,
        "checkpoint[2] records ListAccountStageLimit 0x70C4 vs 0x6040");
  }

  private static void verifyMissingExpColumnFallsBackToZero() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-graded-no-exp-");
    Database db = new Database(dir.resolve("no-exp.db").toString());
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL)");
        st.execute("INSERT INTO game_character VALUES(601, 601, 10)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = makeSession(601, "NoExpHero");
      StageGradedRewardStore.recordGradedClear(
          dao, 601, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 2, 1, 20000L);
      StageGradedRewardStore.configureTierReward(
          dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 2, "", 0, 500L);

      Map<String, Object> reply = dispatchAndDecode(
          db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(2).toByteArray());
      check(asLong(reply, "ClearedSectorCount") == 2L, "missing exp column still grants tier 2");
      check(asLongMap(reply, "Exps").isEmpty(), "missing exp column emits empty Exps instead of 500");
      check(
          queryLong(
                  db,
                  "SELECT exp_granted FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                  601,
                  2)
              == 0L,
          "missing exp column records exp_granted=0 in ledger");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyDuplicateEventKeyExpNotAppliedFallsBackToZero() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-graded-dup-expkey-");
    Database db = new Database(dir.resolve("dup-expkey.db").toString());
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, "
                + "exp INTEGER NOT NULL DEFAULT 0, class_id INT NOT NULL DEFAULT 1, updated_at TEXT)");
        st.execute("CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY, skill_points INT, updated_at TEXT)");
        st.execute(
            "CREATE TABLE character_exp_event(character_id INTEGER, event_key TEXT, amount INTEGER, "
                + "source TEXT, base_amount INTEGER)");
        st.execute("CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
        st.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        st.execute("CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INT)");
        st.execute("CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
        st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)");
        st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level', '70')");
        st.execute("INSERT INTO character_exp_curve VALUES(10, 1000)");
        st.execute("INSERT INTO game_character VALUES(602, 602, 10, 100, 1, '2026-01-01')");
        st.execute("INSERT INTO character_progression VALUES(602, 0, '2026-01-01')");
        st.execute(
            "INSERT INTO character_exp_event VALUES(602, 'graded_reward:ARENA_GRADED:1', 1000, 'GRADED_REWARD', 1000)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = makeSession(602, "DupKeyHero");
      StageGradedRewardStore.recordGradedClear(
          dao, 602, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1, 1, 15000L);
      Map<String, Object> reply = dispatchAndDecode(
          db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(1).toByteArray());
      check(asLong(reply, "ClearedSectorCount") == 1L, "duplicate exp eventKey still completes tier 1 claim");
      check(asLongMap(reply, "Exps").isEmpty(), "duplicate exp eventKey emits empty Exps");
      check(
          queryLong(
                  db,
                  "SELECT exp_granted FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                  602,
                  1)
              == 0L,
          "duplicate exp eventKey records exp_granted=0 in ledger");
      check(queryLong(db, "SELECT exp FROM game_character WHERE id=?", 602) == 100L, "duplicate exp eventKey keeps exp unchanged");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyExpNearLongMaxSaturatesWithoutOverflow() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-graded-exp-sat-");
    Database db = new Database(dir.resolve("exp-sat.db").toString());
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, exp INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character VALUES(701, 701, 50, " + (Long.MAX_VALUE - 50L) + ")");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = makeSession(701, "CapExpHero");
      StageGradedRewardStore.recordGradedClear(
          dao, 701, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 2, 1, 18000L);
      StageGradedRewardStore.configureTierReward(
          dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1, "", 0, 200L);
      StageGradedRewardStore.configureTierReward(
          dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 2, "", 0, 200L);

      Map<String, Object> tier1 = dispatchAndDecode(
          db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(1).toByteArray());
      check(asLong(tier1, "ClearedSectorCount") == 1L, "near-Long.MAX_VALUE exp does not throw ArithmeticException");
      check(Long.valueOf(50L).equals(asLongMap(tier1, "Exps").get("CapExpHero")), "near-max exp reports saturated delta 50");
      check(queryLong(db, "SELECT exp FROM game_character WHERE id=?", 701) == Long.MAX_VALUE, "exp saturates at Long.MAX_VALUE");
      check(
          queryLong(db, "SELECT exp_granted FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?", 701, 1)
              == 50L,
          "near-max exp ledger records exact delta 50");

      Map<String, Object> tier2 = dispatchAndDecode(
          db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(2).toByteArray());
      check(asLong(tier2, "ClearedSectorCount") == 2L, "at-Long.MAX_VALUE exp still claims tier 2 without throwing");
      check(asLongMap(tier2, "Exps").isEmpty(), "at-Long.MAX_VALUE exp emits empty Exps");
      check(
          queryLong(db, "SELECT exp_granted FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?", 701, 2)
              == 0L,
          "at-Long.MAX_VALUE exp ledger records 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyHuntingGoldNearAndAtCapSaturatesAndMatchesLedger() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-hunting-gold-sat-");
    Database db = new Database(dir.resolve("gold-sat.db").toString());
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, "
                + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES(801, 801, 20, 0, " + (Integer.MAX_VALUE - 47) + ")");
        st.execute("INSERT INTO game_character VALUES(802, 802, 20, 0, " + Integer.MAX_VALUE + ")");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      StageEventLimitStore.configureStageLimitRule(dao, "Event_GoldCap", 5, 10, true, 10);
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T10:00:00Z"), ZoneOffset.UTC));
      Session nearCap = makeSession(801, "NearCapGold");
      Session fullCap = makeSession(802, "FullCapGold");
      byte[] startBody = RoleListBuilder.wstr("Event_GoldCap");
      P12BinaryWireCodec.RouteSchema startSchema = P12BinaryWireCodec.route(P12CombatStageService.OP_START_EVENT_STAGE);
      P12BinaryWireCodec.RouteSchema endSchema = P12BinaryWireCodec.route(P12CombatStageService.OP_NPC_HUNTING_END);
      P12WaveHandlers.applyBusinessLogic(dao, nearCap, startSchema, new Packet(P12CombatStageService.OP_START_EVENT_STAGE, startBody));
      P12WaveHandlers.applyBusinessLogic(dao, fullCap, startSchema, new Packet(P12CombatStageService.OP_START_EVENT_STAGE, startBody));

      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T10:00:10Z"), ZoneOffset.UTC));
      byte[] clearBody = new PacketWriter().u32(0).toByteArray();
      Map<String, Object> nearOverrides =
          P12WaveHandlers.applyBusinessLogic(dao, nearCap, endSchema, new Packet(P12CombatStageService.OP_NPC_HUNTING_END, clearBody));
      check(Boolean.TRUE.equals(nearOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "near-cap gold emits gold sync");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=?", 801) == Integer.MAX_VALUE, "near-cap gold saturates to 2147483647");
      check(queryLong(db, "SELECT gold_granted FROM g12_npc_hunting_reward_ledger WHERE character_id=?", 801) == 47L, "near-cap gold ledger records 47");

      Map<String, Object> fullOverrides =
          P12WaveHandlers.applyBusinessLogic(dao, fullCap, endSchema, new Packet(P12CombatStageService.OP_NPC_HUNTING_END, clearBody));
      check(!Boolean.TRUE.equals(fullOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "full-cap gold suppresses redundant gold sync");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=?", 802) == Integer.MAX_VALUE, "full-cap gold stays 2147483647");
      check(queryLong(db, "SELECT gold_granted FROM g12_npc_hunting_reward_ledger WHERE character_id=?", 802) == 0L, "full-cap gold ledger records 0");
      check(queryLong(db, "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id=?", 802) == 1L, "full-cap still writes idempotency ledger row");
    } finally {
      StageEventLimitStore.resetClock();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-graded-atomic-");
    Path dbPath = tempDir.resolve("graded.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = makeSession(501, "AtomicHero");
      StageGradedRewardStore.recordGradedClear(
          dao, 501, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 5, 2, 35000L);

      verifyRealItemGrantAndIdempotency(db, dao, hero);
      verifyMissingItemInfoRollsBackAtomically(db, dao, hero);
      verifyFullInventoryRollsBackAtomically(db, dao, hero);
      verifyUnconfiguredTierHasNoFakeItem(db, hero);
      verifyLevelUpAndOnlineSyncOverrides(db, dao, hero);
      verifyOpcodeDivergenceCheckpoints();
      verifyMissingExpColumnFallsBackToZero();
      verifyDuplicateEventKeyExpNotAppliedFallsBackToZero();
      verifyExpNearLongMaxSaturatesWithoutOverflow();
      verifyHuntingGoldNearAndAtCapSaturatesAndMatchesLedger();
      System.out.println("{\"stageGradedRewardAtomicityAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }
}
