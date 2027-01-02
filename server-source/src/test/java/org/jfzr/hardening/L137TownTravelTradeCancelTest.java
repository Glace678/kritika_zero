// 【模块职责】回归验证 TownTravelSync 切镇状态重置时自动取消活跃交易并回滚托管金币与物品。
// 【上游入口与下游输出】独立 main 入口构造隔离 SQLite 与 EmbeddedChannel，覆盖 completeVillageTravel 与 59232/60968 城镇传送。
// 【线程模型与不变量】所有状态隔离于临时目录与内存 Channel，校验结束后自动清理临时目录并保持原版回包序列不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 TownTravelSync.resetVillageTravelState 或交易取消语义后运行本回归并保持退出码为 0。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownTravelSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L137TownTravelTradeCancelTest {
  private static final String VILLAGE_A = "Village_A";
  private static final String VILLAGE_B = "Village_B";
  private static final String SECTOR_A = "Sector_A";
  private static final String SECTOR_B = "Sector_B";
  private static final String WARP_TO_B = "GateToVillageB";
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 102L;
  private static final long INITIAL_GOLD = 1000L;

  private static int checks;

  private L137TownTravelTradeCancelTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l137-town-travel-trade-cancel-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchemaAndRows(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      TradeTransactionService.installSchema(db);
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = openIsolatedContext(config, db, view)) {
        seedCharacters(ctx);
        verifyCompleteVillageTravelCancelsActiveTrade(ctx);
        verifyPacket59232CancelsActiveTrade(ctx);
        verifyPacket60968CancelsActiveTrade(ctx);
        verifyNormalTravelWithoutActiveTradeUnchanged(ctx);
      }
      System.out.println("PASS L137TownTravelTradeCancelTest checks=" + checks);
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void verifyCompleteVillageTravelCancelsActiveTrade(GameContext ctx)
      throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(ctx.database(), 10101L, 10201L, 350L, 120L);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(channel, CHAR_A);
      TownTravelSync.completeVillageTravel(ctx, session, VILLAGE_B, SECTOR_B);
      List<Packet> frames = drain(channel);
      check(frames.size() == 1, "completeVillageTravel 应返回 1 帧，实际=" + frames.size());
      assertSuccessReply18557(frames.get(0), VILLAGE_B, SECTOR_B);
      check(VILLAGE_B.equals(session.currentStage()), "会话应切换至 Village_B");
      check(session.villageEntry(), "切镇后会话仍应为城镇态");
      assertTradeRolledBackAndSettlementRejected(
          ctx.database(), trade.tradeId(), 10101L, 10201L, "completeVillageTravel");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPacket59232CancelsActiveTrade(GameContext ctx) throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(ctx.database(), 10102L, 10202L, 260L, 90L);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(channel, CHAR_A);
      boolean handled =
          TownTravelSync.onPacket(
              ctx, session, new Packet(59232, RoleListBuilder.wstr(VILLAGE_B)));
      check(handled, "59232 城镇传送请求应被处理");
      List<Packet> frames = drain(channel);
      check(frames.size() == 2, "59232 成功应返回 2 帧，实际=" + frames.size());
      check(frames.get(0).opcode() == 58399, "59232 首帧应为 58399");
      check(new PacketReader(frames.get(0).body()).u32() == 0L, "58399 状态码应为 0");
      assertSuccessReply18557(frames.get(1), VILLAGE_B, SECTOR_B);
      assertTradeRolledBackAndSettlementRejected(
          ctx.database(), trade.tradeId(), 10102L, 10202L, "OP_TOWN_TRAVEL_E760");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPacket60968CancelsActiveTrade(GameContext ctx) throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(ctx.database(), 10103L, 10203L, 410L, 180L);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(channel, CHAR_A);
      boolean handled =
          TownTravelSync.onPacket(
              ctx, session, new Packet(60968, RoleListBuilder.wstr(WARP_TO_B)));
      check(handled, "60968 城镇传送门请求应被处理");
      List<Packet> frames = drain(channel);
      check(frames.size() == 1, "60968 成功应返回 1 帧，实际=" + frames.size());
      assertSuccessReply18557(frames.get(0), VILLAGE_B, SECTOR_B);
      assertTradeRolledBackAndSettlementRejected(
          ctx.database(), trade.tradeId(), 10103L, 10203L, "OP_TOWN_TRAVEL_EE28");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNormalTravelWithoutActiveTradeUnchanged(GameContext ctx)
      throws Exception {
    resetWalletsAndInventory(ctx.database(), 10104L, 10204L);
    TradeTransactionService service = P12SocialService.tradeService(ctx.database());
    check(service.getActiveTradeForCharacter(CHAR_A) == null, "无交易场景前置：角色 101 无活跃交易");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(channel, CHAR_A);
      TownTravelSync.completeVillageTravel(ctx, session, VILLAGE_B, SECTOR_B);
      List<Packet> frames = drain(channel);
      check(frames.size() == 1, "无活跃交易切镇应返回 1 帧，实际=" + frames.size());
      assertSuccessReply18557(frames.get(0), VILLAGE_B, SECTOR_B);
      check(queryGold(ctx.database(), CHAR_A) == INITIAL_GOLD, "无活跃交易切镇不应影响角色 101 金币");
      check(inventoryItemCount(ctx.database(), CHAR_A, 10104L) == 1, "无活跃交易切镇不应影响角色 101 背包");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static TradeModels.TradeSession createEscrowedTrade(
      Database db, long itemUidA, long itemUidB, long goldA, long goldB) throws Exception {
    resetWalletsAndInventory(db, itemUidA, itemUidB);
    TradeTransactionService service = P12SocialService.tradeService(db);
    TradeModels.TradeSession trade = service.beginOpenTrade(CHAR_A, CHAR_B, "TraderB");
    service.putItem(CHAR_A, trade.tradeId(), 0, 0, 1, itemUidA);
    service.putItem(CHAR_B, trade.tradeId(), 0, 0, 1, itemUidB);
    service.putCurrency(CHAR_A, trade.tradeId(), "GOLD", goldA);
    service.putCurrency(CHAR_B, trade.tradeId(), "GOLD", goldB);
    check(service.getActiveTradeForCharacter(CHAR_A) != null, "切镇前角色 101 应存在活跃交易");
    check(queryGold(db, CHAR_A) == INITIAL_GOLD - goldA, "托管后角色 101 金币应扣减");
    check(queryGold(db, CHAR_B) == INITIAL_GOLD - goldB, "托管后角色 102 金币应扣减");
    check(inventoryItemCount(db, CHAR_A, itemUidA) == 0, "托管后角色 101 物品应移出背包");
    check(inventoryItemCount(db, CHAR_B, itemUidB) == 0, "托管后角色 102 物品应移出背包");
    return trade;
  }

  private static void assertTradeRolledBackAndSettlementRejected(
      Database db, String tradeId, long itemUidA, long itemUidB, String label) throws Exception {
    TradeTransactionService service = P12SocialService.tradeService(db);
    check(service.getActiveTradeForCharacter(CHAR_A) == null, label + " 后角色 101 不应再有活跃交易");
    check(service.getActiveTradeForCharacter(CHAR_B) == null, label + " 后角色 102 不应再有活跃交易");
    TradeModels.TradeSession after = service.getSession(tradeId);
    check("ROLLED_BACK".equals(after.status()), label + " 后原交易状态应为 ROLLED_BACK，实际=" + after.status());
    check(queryGold(db, CHAR_A) == INITIAL_GOLD, label + " 后角色 101 金币应恢复原值");
    check(queryGold(db, CHAR_B) == INITIAL_GOLD, label + " 后角色 102 金币应恢复原值");
    check(inventoryItemCount(db, CHAR_A, itemUidA) == 1, label + " 后角色 101 托管物品应退回背包");
    check(inventoryItemCount(db, CHAR_B, itemUidB) == 1, label + " 后角色 102 托管物品应退回背包");
    for (TradeModels.EscrowedItem item : service.listEscrowedItems(tradeId)) {
      check("RETURNED".equals(item.state()), label + " 后托管物品状态应为 RETURNED");
    }
    for (TradeModels.TradeCurrency currency : service.listEscrowedCurrency(tradeId)) {
      check("RETURNED".equals(currency.state()), label + " 后托管货币状态应为 RETURNED");
    }
    assertConfirmRejected(() -> service.firstConfirm(CHAR_A, tradeId, after.version()), label + " FirstConfirm");
    assertConfirmRejected(
        () -> service.secondConfirmAndSettle(CHAR_B, tradeId, after.version()), label + " SecondConfirm");
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertConfirmRejected(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError(label + " 应被拒绝并抛出异常");
    } catch (IllegalArgumentException | IllegalStateException expected) {
      check(true, label + " 已按预期拒绝: " + expected.getMessage());
    }
  }

  private static void assertSuccessReply18557(Packet packet, String village, String sector) {
    check(packet.opcode() == 18557, "成功回执应为 18557，实际=" + packet.opcode());
    PacketReader reader = new PacketReader(packet.body());
    check(reader.u32() == 0L, "18557 成功状态码应为 0");
    check(village.equals(QuestCodec.readString(reader)), "18557 目标城镇应为 " + village);
    check(sector.equals(QuestCodec.readString(reader)), "18557 起始扇区应为 " + sector);
  }

  private static Session buildVillageSession(EmbeddedChannel channel, long charId) {
    Session session = new Session("l137-town-trade-" + charId, channel, Stage.GAME);
    session.characterId((int) charId);
    session.currentStage(VILLAGE_A);
    session.combatSector(SECTOR_A);
    session.villageEntry(true);
    session.identityFrameSent(true);
    return session;
  }

  private static void seedCharacters(GameContext ctx) throws Exception {
    long accA = ctx.accounts().findOrCreate("l137_trade_acc_a", "").id();
    long accB = ctx.accounts().findOrCreate("l137_trade_acc_b", "").id();
    try (Connection conn = ctx.database().open()) {
      insertCharacter(conn, CHAR_A, accA, 0, "TraderA");
      insertCharacter(conn, CHAR_B, accB, 0, "TraderB");
      insertProgress(conn, CHAR_A);
      insertProgress(conn, CHAR_B);
    }
  }

  private static void insertCharacter(
      Connection conn, long charId, long accountId, int slot, String name) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia)"
                + " VALUES(?,?,?,?,1,10,?,0)")) {
      ps.setLong(1, charId);
      ps.setLong(2, accountId);
      ps.setInt(3, slot);
      ps.setString(4, name);
      ps.setLong(5, INITIAL_GOLD);
      ps.executeUpdate();
    }
  }

  private static void insertProgress(Connection conn, long charId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO character_progress(character_id, enter_count, tutorial_done, tutorial_stage, current_village)"
                + " VALUES(?,1,1,'Ep01Stage01',?)")) {
      ps.setLong(1, charId);
      ps.setString(2, VILLAGE_A);
      ps.executeUpdate();
    }
  }

  private static void resetWalletsAndInventory(Database db, long itemUidA, long itemUidB)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET gold=" + INITIAL_GOLD + ", dia=0 WHERE id IN (101, 102)");
      st.execute("DELETE FROM character_inventory WHERE character_id IN (101, 102)");
      insertTradableItem(conn, CHAR_A, 0, itemUidA);
      insertTradableItem(conn, CHAR_B, 0, itemUidB);
    }
  }

  private static void insertTradableItem(Connection conn, long charId, int slot, long uid)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,?,1,0,0,0,'')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      ps.setString(6, "TestTradeSword");
      ps.setLong(7, 101L);
      ps.setString(8, "RARE");
      ps.setDouble(9, 100.0);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int inventoryItemCount(Database db, long charId, long uid) throws Exception {
    String sql =
        "SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND equipped=0 "
            + "AND COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, uid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    List<Packet> result = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        check(length == data.readableBytes() + FrameCodec.HEADER_LEN, "帧长与载荷一致");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39048, 39046, 39045,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("ExpTable.xml"),
        "<allm><ExpTable><item value=\"100\"/><item value=\"200\"/></ExpTable></allm>");
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<allm><GeneralInfo><MaxLevel value=\"2\"/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static void prepareCatalogSchemaAndRows(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT,"
              + " InventoryTab TEXT, MaxStackCount INTEGER)");
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " StartingSectorId TEXT, MinimumLevelToGetLicense TEXT,"
              + " OpenAllDifficultiesByLevelUp TEXT, Level TEXT, IsStageLevelByPlayer TEXT,"
              + " EnterLevelRange TEXT, MaxDailyPlayCount TEXT, RandomSector_Enable TEXT,"
              + " src_file TEXT)");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT,"
              + " IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'WARRIOR')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, BindType, InventoryTab, MaxStackCount)"
              + " VALUES(101, 'TestTradeSword', 'NONE', 'EQUIPMENT_TAB', 1)");
      st.execute(
          "INSERT INTO StageInfo(row_id, Id, StageType, StartingSectorId, MinimumLevelToGetLicense,"
              + " OpenAllDifficultiesByLevelUp, EnterLevelRange) VALUES"
              + "(1, '" + VILLAGE_A + "', 'VILLAGE', '" + SECTOR_A + "', '1', 'false', '1-70'),"
              + "(2, '" + VILLAGE_B + "', 'VILLAGE', '" + SECTOR_B + "', '1', 'false', '1-70')");
      st.execute(
          "INSERT INTO WarpGateLinkInfo(row_id, _parent_table, _parent_row_id, Id)"
              + " VALUES(1, 'StageInfo', '1', 'LinkAToB')");
      st.execute(
          "INSERT INTO WarpGate(row_id, _parent_table, _parent_row_id, StageId, SectorId, WarpGateId) VALUES"
              + "(1, 'WarpGateLinkInfo', '1', '" + VILLAGE_A + "', '" + SECTOR_A + "', '" + WARP_TO_B + "'),"
              + "(2, 'WarpGateLinkInfo', '1', '" + VILLAGE_B + "', '" + SECTOR_B + "', 'DestB')");
    }
  }

  private static GameContext openIsolatedContext(
      ServerConfig config, Database db, WaveSpawner.View view) throws Exception {
    var ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, view);
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
              + " grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
              + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
              + " enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_default_license("
              + "class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule("
              + "stage_id TEXT, difficulty TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward("
              + "stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting("
              + "key TEXT PRIMARY KEY, value TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_license("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL,"
              + " difficulty TEXT NOT NULL, oid INTEGER NOT NULL DEFAULT 0,"
              + " license_type INTEGER NOT NULL DEFAULT 0, source TEXT,"
              + " PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 0)");
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
