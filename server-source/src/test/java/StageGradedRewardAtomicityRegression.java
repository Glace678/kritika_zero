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
import java.util.Arrays;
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
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.protocol.FrameCodec;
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

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static void verifyChaosTowerIsolationAndRealStageCatalog(
      Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(502, 502, 10, 0)");
      st.execute(
          "CREATE TABLE GradedRewardInfo(StageId TEXT, Tier INT, Exp INT, ItemId TEXT, ItemCount INT)");
      st.execute(
          "INSERT INTO GradedRewardInfo VALUES('Ep05_Graded_Trial', 2, 750, 'Stock_GradedRelic', 1)");
    }
    Session chaosHero = makeSession(502, "ChaosTowerHero");
    // Chaos Tower clear must NOT pollute ARENA_GRADED bucket
    StageGradedRewardStore.recordGradedClear(dao, 502, "ChaosTower_Floor5", 5, 2, 25000L);
    StageGradedRewardStore.recordGradedClear(dao, 502, "TowerOfChaos_01", 4, 2, 20000L);
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM g12_graded_stage_progress WHERE character_id=? AND stage_id=?",
                502,
                StageGradedRewardStore.DEFAULT_GRADED_STAGE)
            == 0L,
        "ChaosTower clears do not write into ARENA_GRADED progress");

    Map<String, Object> spoofArena =
        dispatchAndDecode(
            db,
            chaosHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(2).toByteArray());
    check(
        asLong(spoofArena, "ClearedSectorCount") == 0L,
        "ChaosTower clear cannot claim ARENA_GRADED reward");
    Map<String, Object> spoofChaos =
        dispatchAndDecode(
            db,
            chaosHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().bytes(RoleListBuilder.wstr("ChaosTower_Floor5")).u32(2).toByteArray());
    check(
        asLong(spoofChaos, "ClearedSectorCount") == 0L,
        "unconfigured ChaosTower_Floor5 cannot claim graded reward");

    // Stock GradedRewardInfo real StageId lookup & isolated bucket claim
    StageGradedRewardStore.recordGradedClear(dao, 502, "Ep05_Graded_Trial", 2, 3, 18000L);
    check(
        queryLong(
                db,
                "SELECT cleared_sectors FROM g12_graded_stage_progress WHERE character_id=? AND stage_id=?",
                502,
                "Ep05_Graded_Trial")
            == 2L,
        "configured stock GradedRewardInfo stage records progress under real StageId");
    Map<String, Object> realStageClaim =
        dispatchAndDecode(
            db,
            chaosHero,
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().bytes(RoleListBuilder.wstr("Ep05_Graded_Trial")).u32(2).toByteArray());
    check(
        asLong(realStageClaim, "ClearedSectorCount") == 2L,
        "configured stock GradedRewardInfo stage grants tier 2");
    check(
        Long.valueOf(750L).equals(asLongMap(realStageClaim, "Exps").get("ChaosTowerHero")),
        "stock GradedRewardInfo Exps=750 wins over ARENA_GRADED tier 2 config");
    check(
        Long.valueOf(1L).equals(asLongMap(realStageClaim, "SectorRewardItems").get("Stock_GradedRelic")),
        "stock GradedRewardInfo ItemId=Stock_GradedRelic granted");
    check(
        StageGradedRewardStore.maxClaimedGradedTier(dao, 502, "Ep05_Graded_Trial") == 2
            && StageGradedRewardStore.maxClaimedGradedTier(
                    dao, 502, StageGradedRewardStore.DEFAULT_GRADED_STAGE)
                == 0,
        "real StageId claim remains isolated from ARENA_GRADED");
  }

  private static void verifyOnlineEnvelopeCrossCharacterAndHighWatermark(
      Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(503, 503, 10, 0)");
    }
    StageGradedRewardStore.recordGradedClear(
        dao, 503, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 4, 2, 30000L);

    // Cross-character session mismatch must be rejected
    Session attacker = makeSession(599, "Attacker");
    Map<String, Object> crossOverrides = new LinkedHashMap<>();
    P12CombatStageService.handleWave1(
        dao,
        503,
        attacker,
        "StageSystem",
        new Packet(
            P12CombatStageService.OP_REQUEST_GRADED_REWARD,
            new PacketWriter().u32(3).toByteArray()),
        crossOverrides);
    check(
        Long.valueOf(0L).equals(crossOverrides.get("ClearedSectorCount")),
        "cross-character session mismatch rejected on 0x7408");
    check(
        queryLong(db, "SELECT COUNT(*) FROM g12_graded_reward_claim WHERE character_id=?", 503) == 0L,
        "cross-character rejection leaves claim table untouched");

    // Online channel requires valid 3-byte NativeRequestEnvelope trailer
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session onlineHero = new Session("graded-online-503", channel, null);
      onlineHero.accountId(503L);
      onlineHero.account("OnlineHero");
      onlineHero.characterId(503);
      onlineHero.playerSerial(5030);

      // Bare unwrapped online packet rejected (suppressUnresolvedReply drops reply on live channel)
      List<Packet> bareReplies = new ArrayList<>();
      boolean bareHandled =
          P12WaveRouter.dispatch(
              db,
              onlineHero,
              new Packet(
                  P12CombatStageService.OP_REQUEST_GRADED_REWARD,
                  new PacketWriter().u32(3).toByteArray()),
              bareReplies::add);
      check(
          bareHandled && bareReplies.isEmpty(),
          "online bare 0x7408 without 3-byte trailer rejected with suppressed reply");

      // Corrupted CRC trailer rejected
      byte[] badCrc =
          wrapNativeEnvelope(
              P12CombatStageService.OP_REQUEST_GRADED_REWARD,
              new PacketWriter().u32(3).toByteArray(),
              1);
      badCrc[badCrc.length - 1] ^= 0x01;
      List<Packet> crcReplies = new ArrayList<>();
      boolean crcHandled =
          P12WaveRouter.dispatch(
              db,
              onlineHero,
              new Packet(P12CombatStageService.OP_REQUEST_GRADED_REWARD, badCrc),
              crcReplies::add);
      check(
          crcHandled && crcReplies.isEmpty(),
          "online 0x7408 with corrupted 3-byte trailer rejected with suppressed reply");
      check(
          queryLong(db, "SELECT COUNT(*) FROM g12_graded_reward_claim WHERE character_id=?", 503) == 0L
              && dao.loadProgressionLevel(503, "graded_reward_last_tier", 0) == 0,
          "rejected online 0x7408 packets leave claim table and graded_reward_last_tier untouched");

      // Valid 3-byte trailer claims tier 3 first -> graded_reward_last_tier = 3
      byte[] validTier3 =
          wrapNativeEnvelope(
              P12CombatStageService.OP_REQUEST_GRADED_REWARD,
              new PacketWriter().u32(3).toByteArray(),
              2);
      Map<String, Object> tier3Reply =
          dispatchAndDecode(
              db, onlineHero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, validTier3);
      check(asLong(tier3Reply, "ClearedSectorCount") == 3L, "online valid 3-byte trailer grants tier 3");
      check(
          dao.loadProgressionLevel(503, "graded_reward_last_tier", 0) == 3,
          "graded_reward_last_tier atomically recorded as 3");

      // Claiming lower tier 1 afterwards must NOT regress graded_reward_last_tier below 3
      byte[] validTier1 =
          wrapNativeEnvelope(
              P12CombatStageService.OP_REQUEST_GRADED_REWARD,
              new PacketWriter().u32(1).toByteArray(),
              3);
      Map<String, Object> tier1Reply =
          dispatchAndDecode(
              db, onlineHero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, validTier1);
      check(asLong(tier1Reply, "ClearedSectorCount") == 1L, "online valid 3-byte trailer grants tier 1");
      check(
          dao.loadProgressionLevel(503, "graded_reward_last_tier", 0) == 3,
          "claiming tier 1 after tier 3 preserves graded_reward_last_tier high-watermark at 3");
    } finally {
      channel.finishAndReleaseAll();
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
      verifyChaosTowerIsolationAndRealStageCatalog(db, dao);
      verifyOnlineEnvelopeCrossCharacterAndHighWatermark(db, dao);
      System.out.println("{\"stageGradedRewardAtomicityAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }
}
