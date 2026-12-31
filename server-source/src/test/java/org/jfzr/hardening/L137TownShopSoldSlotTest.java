// 【模块职责】验证 TownShopSync.sendSoldSlot 仅同步未穿戴槽位，不把同坐标已穿戴装备错发到背包格。
// 【上游入口与下游输出】经 TownShopSync.handle 处理 0xBE87 出售请求，通过 EmbeddedChannel 与隔离 SQLite 核验 60812 回包。
// 【线程模型与不变量】单线程独立临时 SQLite，不触碰生产库；同 (tab=0, slot=0) 下已穿戴行保持不变，售空必发空槽，部分出售必发未穿戴余量。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留部分出售与整组售空两组断言，并确保已穿戴行先于未穿戴行落库以覆盖 ORDER BY slot_index 顺序。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L137TownShopSoldSlotTest {
  private static final String VENDOR = "Ep01VillageMerchant_L137";
  private static final String ITEM_EQUIPPED = "L137_Equipped_Weapon";
  private static final String ITEM_SELLABLE = "L137_Sellable_Stack";
  private static final long INITIAL_GOLD = 10_000L;
  private static final int SELL_PRICE = 150;
  private static final int TARGET_TAB = 0;
  private static final int TARGET_SLOT = 0;

  private L137TownShopSoldSlotTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l137-town-shop-sold-slot-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = resolveResourceRoot();
    SoloBalance solo = SoloBalance.from(new Properties());

    try (var db = new Database(dbPath.toString(), solo)) {
      seedDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (var ctx = newGameContext(config, db, resourceRoot)) {
        var channel = new EmbeddedChannel();
        try {
          Session session = prepareSession(ctx, channel);
          verifyPartialSalePublishesUnequippedRemainder(ctx, db, session, channel);
          verifyFullSalePublishesEmptySlot(ctx, db, session, channel);
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      deleteTree(work);
    }
    System.out.println("L137TownShopSoldSlotTest PASS");
  }

  private static void verifyPartialSalePublishesUnequippedRemainder(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) {
    FeatureDb featureDb = new FeatureDb(db);
    FeatureDb.InvRow equippedBefore = findRow(featureDb, true);

    boolean handled = TownShopSync.handle(ctx, session, sellPacket(TARGET_TAB, TARGET_SLOT, 2));
    need(handled, "partial sell should be handled by TownShopSync");

    Packet slotUpdate = singleSlotPacket(drain(channel), "partial sell");
    FeatureDb.InvRow remainingUnequipped = findRow(featureDb, false);
    need(remainingUnequipped.count() == 3, "expected remaining unequipped count=3, got " + remainingUnequipped.count());

    byte[] expectedRemainder = BackpackSender.buildDefinition(remainingUnequipped, 3);
    byte[] wrongEquipped = BackpackSender.buildDefinition(equippedBefore, equippedBefore.count());
    need(Arrays.equals(slotUpdate.body(), expectedRemainder),
        "partial sell must publish unequipped remaining stack definition");
    need(!Arrays.equals(slotUpdate.body(), wrongEquipped),
        "partial sell must not publish equipped item definition");
  }

  private static void verifyFullSalePublishesEmptySlot(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) {
    FeatureDb featureDb = new FeatureDb(db);

    boolean handled = TownShopSync.handle(ctx, session, sellPacket(TARGET_TAB, TARGET_SLOT, 3));
    need(handled, "full sell should be handled by TownShopSync");

    Packet slotUpdate = singleSlotPacket(drain(channel), "full sell");
    byte[] expectedEmpty = BackpackSender.buildEmpty(TARGET_TAB, TARGET_SLOT);
    need(Arrays.equals(slotUpdate.body(), expectedEmpty),
        "sold-out slot must publish BackpackSender.buildEmpty(0, 0)");

    List<FeatureDb.InvRow> atCoord = featureDb.inventory(1).stream()
        .filter(row -> row.tab() == TARGET_TAB && row.slot() == TARGET_SLOT)
        .toList();
    need(atCoord.size() == 1 && atCoord.get(0).equipped(),
        "only the equipped item row should remain at (tab=0, slot=0)");
  }

  private static FeatureDb.InvRow findRow(FeatureDb featureDb, boolean equipped) {
    return featureDb.inventory(1).stream()
        .filter(row -> row.tab() == TARGET_TAB && row.slot() == TARGET_SLOT && row.equipped() == equipped)
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing inventory row equipped=" + equipped));
  }

  private static Packet singleSlotPacket(List<Packet> packets, String label) {
    List<Packet> slotPackets = packets.stream().filter(pkt -> pkt.opcode() == 60812).toList();
    need(slotPackets.size() == 1,
        label + ": expected exactly 1 opcode=60812 packet, got " + slotPackets.size());
    return slotPackets.get(0);
  }

  private static Path resolveResourceRoot() {
    for (Path candidate : List.of(Path.of("resource-minimal"), Path.of("../resource-minimal"))) {
      if (Files.isDirectory(candidate)) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    throw new IllegalStateException("Cannot locate resource-minimal directory");
  }

  private static GameContext newGameContext(ServerConfig config, Database db, Path resourceRoot)
      throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()));
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var connection = db.open(); var sql = connection.createStatement()) {
      createCatalogTables(sql);
      createInventoryTables(sql);
      ensureColumn(connection, "game_character", "dia", "dia INTEGER NOT NULL DEFAULT 0");
      insertSeedRows(sql);
    }
  }

  private static void createCatalogTables(java.sql.Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS SellItem("
        + "row_id INTEGER PRIMARY KEY, RowKind TEXT, Shop_row_id INTEGER, Id TEXT, "
        + "SellItemRef_row_id INTEGER, OutputItemId TEXT, Price_Gold INTEGER, "
        + "OutputItemStackCount INTEGER, RequiredLevelRange TEXT, "
        + "RequiredTierAttackPowerRange TEXT, VisibleClassType TEXT, "
        + "RegisterTime TEXT, UnRegisterTime TEXT, RequiredGuildLevelRange TEXT, "
        + "RequiredKirenosLevel INTEGER, Price_FriendPoint INTEGER, Price_GuildCoin INTEGER, "
        + "Price_ImprintingCoin INTEGER, Price_WarPoint INTEGER, Price_MemberSiegeCoin INTEGER, "
        + "Price_DestinyPoint INTEGER, Price_MentorPoint INTEGER, Price_MenteePoint INTEGER, "
        + "Price_Mileage INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
        + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER, "
        + "InventoryTab TEXT DEFAULT 'EQUIP', MaxPossessionLimit INTEGER DEFAULT 0, "
        + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
        + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT, "
        + "EquipInfo_Status_value TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS item_detail("
        + "equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0.0)");
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_level_status("
        + "level INTEGER, status_key TEXT, factor REAL)");
    sql.execute("CREATE TABLE IF NOT EXISTS item_status_by_level("
        + "level INTEGER PRIMARY KEY, attack_power REAL)");
  }

  private static void createInventoryTables(java.sql.Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
        + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
        + "name_cn TEXT NOT NULL, evidence TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
        + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
        + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
        + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
        + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
        + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
        + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
        + "created_at INTEGER DEFAULT 0)");
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
        + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
        + "instance_id INTEGER, character_id INTEGER, misses INTEGER DEFAULT 0)");
  }

  private static void insertSeedRows(java.sql.Statement sql) throws SQLException {
    sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
        + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗',''),"
        + "(3,'ROLE','MATERIAL','材料','')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'F_WARRIOR')");
    sql.execute("INSERT INTO ShopInfo(row_id, IsCanonical) VALUES(10, 1)");
    sql.execute("INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) "
        + "VALUES(1, '" + VENDOR + "', 'ShopInfo', 10)");
    sql.execute("INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
        + "CanSellTotheShop, MaxStackCount, InventoryTab, EquipInfo_EquipPart) VALUES"
        + "(101, '" + ITEM_EQUIPPED + "', 500, 'EQUIPMENT', 'RARE', 40, 'true', 1, 'EQUIP', 'WEAPON'),"
        + "(102, '" + ITEM_SELLABLE + "', " + SELL_PRICE + ", 'NORMAL', 'COMMON', 1, 'true', 99, 'EQUIP', 'NONE')");
    sql.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l137-shop', '')");
    sql.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) "
        + "VALUES(1, 1, 0, 'L137Tester', 1, 70, " + INITIAL_GOLD + ", 0)");
    // Insert equipped=1 row with lower id before equipped=0 row at identical (tab=0, slot=0).
    sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
        + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
        + "enhance_level, equipped) VALUES"
        + "(1, 1, 101, '" + ITEM_EQUIPPED + "', 0, 0, 0, 5001, 1, 1, 'RARE', 100.0, 7, 1),"
        + "(2, 1, 102, '" + ITEM_SELLABLE + "', 0, 0, 0, 5002, 1, 5, 'COMMON', 100.0, 0, 0)");
  }

  private static void ensureColumn(
      Connection connection, String table, String column, String declaration) throws SQLException {
    try (var query = connection.prepareStatement(
            "SELECT count(*) FROM pragma_table_info('" + table + "') WHERE name=?")) {
      query.setString(1, column);
      try (var rows = query.executeQuery()) {
        if (rows.next() && rows.getInt(1) == 0) {
          try (var alter = connection.createStatement()) {
            alter.execute("ALTER TABLE " + table + " ADD COLUMN " + declaration);
          }
        }
      }
    }
  }

  private static Session prepareSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("l137-shop", "L137Tester");
    need(role != null, "seeded character missing");
    var session = new Session("l137-shop-test", channel, Stage.GAME);
    session.account("l137-shop");
    session.accountId(role.accountId());
    ctx.sessions().claimAccountOwnership(session);
    session.selectCharacter(role);
    session.playerSerial(1);
    session.villageEntry(true);
    session.combatPlayerHp(100);
    session.questNpc(1, VENDOR);
    need(VENDOR.equals(session.visibleNpc(ItemHash.of(VENDOR))), "visible vendor not registered");
    return session;
  }

  private static Packet sellPacket(int tab, int slot, int count) {
    return new Packet(0xBE87,
        new PacketWriter().u32(ItemHash.of(VENDOR)).u32(tab).u32(slot).u32(count).toByteArray());
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        need(length == data.readableBytes() + FrameCodec.HEADER_LEN, "frame length mismatch");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
