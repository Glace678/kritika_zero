// 【模块职责】回归验证 StageGradedRewardStore 真实 ItemInfo 原子入包、缺失/满包回滚、经验升级同步与协议号检查点。
// 【上游入口与下游输出】独立 main 入口；驱动 P12WaveRouter/P12WaveHandlers 校验 0x7408 与数据库/回包一致性。
// 【线程模型与不变量】隔离临时 SQLite 数据库执行，退出前关闭 P12WaveRouter 批引擎与数据库连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageGradedRewardStore/Catalog/Exp 或 P12StockSyncSender 后运行本测试。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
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
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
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

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int seq) {
    byte[] framed = new byte[payload.length + 3];
    System.arraycopy(payload, 0, framed, 0, payload.length);
    framed[payload.length] = (byte) (seq & 0xFF);
    int total = FrameCodec.HEADER_LEN + framed.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF,
      (total >>> 8) & 0xFF,
      stream & 0xFF,
      (stream >>> 8) & 0xFF,
      opcode & 0xFF,
      (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crc16Step(crc, b);
    }
    for (int i = 0; i < framed.length - 2; i++) {
      crc = crc16Step(crc, framed[i] & 0xFF);
    }
    framed[framed.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    framed[framed.length - 1] = (byte) (crc & 0xFF);
    return framed;
  }

  private static int crc16Step(int crc, int input) {
    int value = crc ^ ((input & 0xFF) << 8);
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return value;
  }

  private static void verifyChaosTowerDoesNotUnlockArenaGradedReward(
      Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_clear_commit("
              + "character_id INTEGER NOT NULL, "
              + "run_id TEXT NOT NULL, "
              + "stage_id TEXT NOT NULL, "
              + "difficulty TEXT NOT NULL, "
              + "clear_time_sec REAL NOT NULL, "
              + "clear_exp INTEGER NOT NULL, "
              + "clear_gold INTEGER NOT NULL, "
              + "body_hash TEXT NOT NULL DEFAULT '', "
              + "PRIMARY KEY(character_id, run_id))");
      st.execute("INSERT INTO game_character VALUES(502, 502, 10, 0)");
      st.execute(
          "INSERT INTO stage_clear_commit "
              + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold, body_hash) "
              + "VALUES (502, 'chaos-hero-1', 'CHAOS_TOWER_HERO', 'HERO', 25.0, 5000, 3000, 'cth1')");
    }
    Session chaosHero = makeSession(502, "ChaosTowerHero");
    int synced = StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 502, chaosHero);
    check(synced == 1, "ChaosTower clear synced to cursor");
    check(
        queryLong(db, "SELECT COUNT(*) FROM g12_graded_stage_progress WHERE character_id=?", 502)
            == 0L,
        "ChaosTower clear does not populate g12_graded_stage_progress");
    StageGradedRewardStore.recordGradedClear(dao, 502, "CHAOS_TOWER_HERO", 9, 2, 25000L);
    StageGradedRewardStore.recordGradedClear(dao, 502, "ChaosTower_Infinite", 9, 2, 25000L);
    check(
        queryLong(db, "SELECT COUNT(*) FROM g12_graded_stage_progress WHERE character_id=?", 502)
            == 0L,
        "direct recordGradedClear rejects CHAOS/TOWER stageIds");
    Map<String, Object> rejected =
        dispatchAndDecode(
            db,
            chaosHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(1).toByteArray());
    check(
        asLong(rejected, "ClearedSectorCount") == 0L,
        "ChaosTower clear cannot claim ARENA_GRADED tier 1");
  }

  private static void verifyNativeEnvelopeUnwrapAndSessionOwnership(
      Database db, P12WaveStateDao dao, Session hero501) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(503, 503, 10, 0)");
    }
    StageGradedRewardStore.recordGradedClear(
        dao, 503, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 6, 2, 20000L);
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 4, "Consume_GradedPotion", 1, 300L);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session netHero = new Session("graded-net-503", channel, null);
      netHero.accountId(503);
      netHero.account("NetHero");
      netHero.characterId(503);
      netHero.playerSerial(5030);

      byte[] envelopedTier4 =
          wrapNativeEnvelope(
              P12CombatStageService.OP_REQUEST_GRADED_REWARD,
              new PacketWriter().u32(4).toByteArray(),
              7);
      check(envelopedTier4.length == 7, "native 0x7408 request has 4-byte tier + 3-byte CRC16 trailer");
      Map<String, Object> granted =
          dispatchAndDecode(
              db, netHero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, envelopedTier4);
      check(asLong(granted, "ClearedSectorCount") == 4L, "7-byte enveloped 0x7408 grants tier 4");
      check(
          Long.valueOf(300L).equals(asLongMap(granted, "Exps").get("NetHero")),
          "7-byte enveloped 0x7408 grants 300 exp");

      byte[] badCrcTier3 =
          wrapNativeEnvelope(
              P12CombatStageService.OP_REQUEST_GRADED_REWARD,
              new PacketWriter().u32(3).toByteArray(),
              8);
      badCrcTier3[badCrcTier3.length - 1] ^= 0x5A;
      List<Packet> badCrcReplies = new ArrayList<>();
      boolean badCrcHandled =
          P12WaveRouter.dispatch(
              db,
              netHero,
              new Packet(P12CombatStageService.OP_REQUEST_GRADED_REWARD, badCrcTier3),
              badCrcReplies::add);
      check(
          badCrcHandled && badCrcReplies.isEmpty(),
          "corrupted CRC16 trailer rejected and suppressed on network channel");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM g12_graded_reward_claim WHERE character_id=? AND reward_tier=?",
                  503,
                  3)
              == 0L,
          "corrupted CRC16 writes no claim row");

      Map<String, Object> spoofOverrides = new LinkedHashMap<>();
      P12CombatStageService.handleWave1(
          dao,
          503,
          hero501,
          "StageSystem",
          new Packet(
              P12CombatStageService.OP_REQUEST_GRADED_REWARD,
              new PacketWriter().u32(3).toByteArray()),
          spoofOverrides);
      check(
          Long.valueOf(0L).equals(spoofOverrides.get("ClearedSectorCount"))
              && Boolean.TRUE.equals(spoofOverrides.get("zenith.suppressUnresolvedReply")),
          "session.characterId() != characterId rejected");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM g12_graded_reward_claim WHERE character_id=? AND reward_tier=?",
                  503,
                  3)
              == 0L,
          "spoofed session writes no claim row");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMonotonicLastTierInTransactionAndRollback(
      Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(504, 504, 10, 0)");
    }
    Session monoHero = makeSession(504, "MonoHero");
    StageGradedRewardStore.recordGradedClear(
        dao, 504, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 6, 2, 19000L);

    Map<String, Object> tier5 =
        dispatchAndDecode(
            db,
            monoHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(5).toByteArray());
    check(asLong(tier5, "ClearedSectorCount") == 5L, "out-of-order tier 5 claimed first");
    check(
        queryLong(
                db,
                "SELECT level_value FROM p12_progression_state WHERE character_id=? AND state_key='graded_reward_last_tier'",
                504)
            == 5L,
        "graded_reward_last_tier recorded as 5");

    Map<String, Object> tier3 =
        dispatchAndDecode(
            db,
            monoHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(3).toByteArray());
    check(asLong(tier3, "ClearedSectorCount") == 3L, "out-of-order lower tier 3 claimed second");
    check(
        queryLong(
                db,
                "SELECT level_value FROM p12_progression_state WHERE character_id=? AND state_key='graded_reward_last_tier'",
                504)
            == 5L,
        "graded_reward_last_tier remains monotonically at 5 after claiming tier 3");

    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 6, "Missing_Rollback_Item", 1, 500L);
    Map<String, Object> tier6Rollback =
        dispatchAndDecode(
            db,
            monoHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(6).toByteArray());
    check(asLong(tier6Rollback, "ClearedSectorCount") == 0L, "invalid tier 6 rejected and rolled back");
    check(
        queryLong(
                db,
                "SELECT level_value FROM p12_progression_state WHERE character_id=? AND state_key='graded_reward_last_tier'",
                504)
            == 5L,
        "rolled-back tier 6 leaves graded_reward_last_tier unchanged at 5");
  }

  private static void verifyUnappliedExpRecordsZeroInLedgerAndReply(
      Database db, P12WaveStateDao dao) throws Exception {
    Session ghostHero = makeSession(505, "GhostHero");
    StageGradedRewardStore.recordGradedClear(
        dao, 505, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 7, 2, 18000L);
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 7, "", 0, 750L);

    Map<String, Object> reply =
        dispatchAndDecode(
            db,
            ghostHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(7).toByteArray());
    check(asLong(reply, "ClearedSectorCount") == 7L, "tier 7 claim completes without game_character row");
    check(
        asLongMap(reply, "Exps").isEmpty(),
        "unapplied exp omits phantom Exps entry from 0x33B0 reply");
    check(
        queryLong(
                db,
                "SELECT exp_granted FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                505,
                7)
            == 0L,
        "unapplied exp records exp_granted=0 in ledger");
  }

  private static void verifyEncodeSingleMapClampsU32Saturation(
      Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(506, 506, 10, 0)");
    }
    Session overflowHero = makeSession(506, "OverflowHero");
    long overU32 = 0x1_0000_0005L;
    StageGradedRewardStore.recordGradedClear(
        dao, 506, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 8, 2, 15000L);
    StageGradedRewardStore.configureTierReward(
        dao, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 8, "Consume_GradedPotion", 1, overU32);

    Map<String, Object> reply =
        dispatchAndDecode(
            db,
            overflowHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(8).toByteArray());
    check(asLong(reply, "ClearedSectorCount") == 8L, "tier 8 with >u32 exp granted");
    check(
        Long.valueOf(0xFFFFFFFFL).equals(asLongMap(reply, "Exps").get("OverflowHero")),
        "encodeSingleMap saturates >0xFFFFFFFFL value to 0xFFFFFFFFL instead of wrapping");
    check(
        queryLong(
                db,
                "SELECT exp_granted FROM g12_graded_reward_ledger WHERE character_id=? AND reward_tier=?",
                506,
                8)
            == overU32,
        "ledger preserves full 64-bit exp_granted");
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
      verifyChaosTowerDoesNotUnlockArenaGradedReward(db, dao);
      verifyNativeEnvelopeUnwrapAndSessionOwnership(db, dao, hero);
      verifyMonotonicLastTierInTransactionAndRollback(db, dao);
      verifyUnappliedExpRecordsZeroInLedgerAndReply(db, dao);
      verifyEncodeSingleMapClampsU32Saturation(db, dao);
      System.out.println("{\"stageGradedRewardAtomicityAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }
}
