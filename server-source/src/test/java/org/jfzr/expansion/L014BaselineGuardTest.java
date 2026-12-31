// 【模块职责】L014 独占基线守护测试：验证称号饱和上限、序列号分配器精简/完整表兼容与多宠魅力择优。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，校验 TitleSelection、InventorySerialAllocator 与 Phase9WirePetGarden。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行，全项 PASS 方可交付。

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.StockPetExpeditions;
import org.jfzr.feature.TitleLifecycle;
import org.jfzr.feature.TitleSelection;

public final class L014BaselineGuardTest {
  private static final long BASE_NOW = 1_760_000_000L;

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      check(rows.next(), "scalar row exists: " + sql);
      return rows.getLong(1);
    }
  }

  private static String queryText(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      check(rows.next(), "text row exists: " + sql);
      return rows.getString(1);
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void testTitleRenewOverflowClamp(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("title-clamp.db");
    try (Database db = openSoloDb(dbPath)) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at TEXT)");
      exec(db, "INSERT INTO game_character(id, delete_at) VALUES(1, NULL)");
      exec(
          db,
          "CREATE TABLE quest_title_definition("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      exec(
          db,
          "CREATE TABLE character_quest_title("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "title_id TEXT NOT NULL,"
              + "source_quest TEXT NOT NULL,"
              + "UNIQUE(character_id, title_id))");
      exec(
          db,
          "CREATE TABLE character_quest_title_meta("
              + "character_id INTEGER NOT NULL,"
              + "title_id TEXT NOT NULL,"
              + "event_options TEXT NOT NULL DEFAULT '',"
              + "expires_at INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(character_id, title_id))");
      exec(
          db,
          "INSERT INTO quest_title_definition VALUES('Title_Timed',"
              + "'<item><PeriodOption><Seconds value=\"3600\"/></PeriodOption></item>')");
      exec(
          db,
          "INSERT INTO character_quest_title(character_id, title_id, source_quest)"
              + " VALUES(1, 'Title_Timed', 'Q1')");
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Timed', '', " + (BASE_NOW + 3600L) + ")");

      long clamped =
          TitleSelection.renewAt(db, 1L, "Title_Timed", Long.MAX_VALUE, BASE_NOW + 600L);
      check(
          clamped == TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC,
          "TitleSelection.renewAt must clamp to TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC");
      check(clamped != Long.MAX_VALUE, "clamped expiry must not equal Long.MAX_VALUE");
      long persisted =
          queryLong(
              db,
              "SELECT expires_at FROM character_quest_title_meta"
                  + " WHERE character_id=1 AND title_id='Title_Timed'");
      check(
          persisted == TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC,
          "persisted expires_at must equal MAX_SAFE_EXPIRES_AT_SEC");
    }
    System.out.println("PASS L014BaselineGuardTest: title renew overflow clamp");
  }

  private static void testInventorySerialAllocatorMinimalSchema(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("serial-minimal.db");
    try (Database db = openSoloDb(dbPath)) {
      exec(
          db,
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER, slot_index INTEGER,"
              + "item_serial INTEGER DEFAULT 0, item_id TEXT, stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0, tab INTEGER DEFAULT 0)");
      exec(
          db,
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, tab)"
              + " VALUES(1, 1, 0, 6002, 'Pet_B', 6), (2, 1, 1, 11999, 'Pet_B', 11)");

      try (Connection conn = db.open()) {
        InventorySerialAllocator.ensureSchema(conn);
        check(
            InventorySerialAllocator.peekNextLowSerial(conn) == 12000L,
            "minimal schema peekNextLowSerial must follow max(item_serial)+1");
        check(
            InventorySerialAllocator.nextLowSerial(conn) == 12000L,
            "minimal schema nextLowSerial must return 12000");
        check(
            InventorySerialAllocator.allocateUniqueLowSerial(conn) == 12001L,
            "minimal schema allocateUniqueLowSerial must return 12001");
        check(
            InventorySerialAllocator.isUidOccupied(conn, 0L, 6002L),
            "minimal schema isUidOccupied must detect existing low serial");
        check(
            !InventorySerialAllocator.isUidOccupied(conn, 0L, 12000L),
            "minimal schema isUidOccupied must return false for unused low serial");
        check(
            !InventorySerialAllocator.isUidOccupied(conn, 1L, 6002L),
            "minimal schema isUidOccupied must return false for non-zero serialHi");
      }
    }
    System.out.println("PASS L014BaselineGuardTest: InventorySerialAllocator minimal schema");
  }

  private static void testInventorySerialAllocatorFullSchema(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("serial-full.db");
    try (Database db = openSoloDb(dbPath)) {
      exec(
          db,
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER, slot_index INTEGER,"
              + "item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT, stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0, tab INTEGER DEFAULT 0)");
      exec(
          db,
          "INSERT INTO character_inventory"
              + "(id, character_id, slot_index, item_serial, item_serial_hi, item_id, tab)"
              + " VALUES(1, 1, 0, 500, 0, 'Low_Item', 0), (2, 1, 1, 99999, 2, 'High_Item', 0)");

      try (Connection conn = db.open()) {
        InventorySerialAllocator.ensureSchema(conn);
        check(
            InventorySerialAllocator.peekNextLowSerial(conn) == 501L,
            "full schema must ignore item_serial_hi > 0 rows for low serial floor");
        check(
            InventorySerialAllocator.nextLowSerial(conn) == 501L,
            "full schema nextLowSerial must return 501");
        check(
            InventorySerialAllocator.isUidOccupied(conn, 0L, 500L),
            "full schema detects (0, 500)");
        check(
            !InventorySerialAllocator.isUidOccupied(conn, 0L, 99999L),
            "full schema must not confuse (2, 99999) with (0, 99999)");
        check(
            InventorySerialAllocator.isUidOccupied(conn, 2L, 99999L),
            "full schema detects (2, 99999)");
      }
    }
    System.out.println("PASS L014BaselineGuardTest: InventorySerialAllocator full schema");
  }

  private static String writeStockFixture(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("Common/Database"));
    String regXml =
        "<allm><DatabaseList>"
            + "<PetExplorationInfoPath type=\"resource\" value=\"/Database/PetExplorationInfo.xml\"/>"
            + "</DatabaseList></allm>";
    String petXml =
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="2"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="HIGH"/><value value="3"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="2"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
            <item><key value="Table_A2"/><value>
              <item><ItemId value="Reward_A2"/><Count value="1"/><Probability value="1.0"/>
                <IsSpecial value="true"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="120"/><!-- 분 -->
              <NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
            <item><key value="2"/><value>
              <Duration value="240"/><!-- 분 -->
              <NeedCharm value="50"/><RewardTableId value="Table_A2"/><Name value="AREA_2"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """;
    byte[] regBytes = regXml.getBytes(StandardCharsets.UTF_8);
    byte[] petBytes = petXml.getBytes(StandardCharsets.UTF_8);
    Files.write(dbDir.resolve("DBList.xml"), regBytes);
    Files.write(dbDir.resolve("PetExplorationInfo.xml"), petBytes);
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    String regHash = HexFormat.of().formatHex(sha.digest(regBytes));
    sha.reset();
    String petHash = HexFormat.of().formatHex(sha.digest(petBytes));
    return regHash + ":" + petHash;
  }

  private static void testMultiPetCharmBestFit(Path tempDir) throws Exception {
    Path stockDir = Files.createDirectories(tempDir.resolve("pet-stock"));
    String digestPair = writeStockFixture(stockDir);
    Path dbPath = tempDir.resolve("pet-best-fit.db");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_NOW), ZoneOffset.UTC);

    try (Database db = openSoloDb(dbPath)) {
      db.applySchema();
      Phase9Endgame.install(db);
      exec(db, "INSERT INTO account(id, login, password_hash) VALUES(10, 'hero', '')");
      exec(
          db,
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(1, 10, 0, 'Hero', 1, 60, 1000)");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER, category TEXT, collection_id TEXT,"
              + "PRIMARY KEY(account_id, category, collection_id))");
      exec(
          db,
          "INSERT INTO p4_account_collection VALUES"
              + "(10, 'PET', 'Pet_A'), (10, 'PET', 'Pet_B'), (10, 'PET', 'Pet_C')");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL, evidence TEXT)");
      exec(
          db,
          "INSERT OR IGNORE INTO inventory_tab_map VALUES(6, 'PET', 'PET_TAB', '宠物背包', 'test')");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER, slot_index INTEGER,"
              + "item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT, stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0, tab INTEGER DEFAULT 0)");
      exec(
          db,
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, tab)"
              + " VALUES(1, 1, 0, 7001, 'Pet_A', 6), (2, 1, 1, 7002, 'Pet_B', 6),"
              + " (3, 1, 2, 7003, 'Pet_C', 6)");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS p19_pet_instance("
              + "pet_serial INTEGER PRIMARY KEY, character_id INTEGER, pet_id TEXT,"
              + "level INTEGER, exp INTEGER, satiety INTEGER, max_satiety INTEGER,"
              + "evolve_stage INTEGER, summoned INTEGER, shape_id TEXT, updated_at INTEGER)");
      exec(
          db,
          "INSERT INTO p9_traits(owner, k, v) VALUES"
              + "(1, 'pet_charm:Pet_A', 10),"
              + "(1, 'pet_charm:Pet_B', 60),"
              + "(1, 'pet_charm:Pet_C', 60)");

      var game = new Phase9Endgame(db, 1, stockDir.toString(), clock);
      System.setProperty(StockPetExpeditions.CLOCK, digestPair);
      try {
        // Area 2 (NeedCharm=50): skips low-charm Pet_A, deterministically picks Pet_B over Pet_C (same charm 60, pet_id ASC).
        game.explore(2, 0);
        check(
            "Pet_B".equals(queryText(db, "SELECT pet_id FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")),
            "area 2 must skip Pet_A and deterministically pick Pet_B over Pet_C");
        // Area 2 again on slot 1: picks remaining qualifying Pet_C.
        game.explore(2, 1);
        check(
            "Pet_C".equals(queryText(db, "SELECT pet_id FROM p9_explore_pet_binding WHERE owner=1 AND slot=1")),
            "area 2 slot 1 must pick Pet_C");
      } finally {
        System.clearProperty(StockPetExpeditions.CLOCK);
      }
    }
    System.out.println("PASS L014BaselineGuardTest: multi-pet charm best-fit & deterministic tie-break");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-baseline-guard-");
    try {
      testTitleRenewOverflowClamp(tempDir);
      testInventorySerialAllocatorMinimalSchema(tempDir);
      testInventorySerialAllocatorFullSchema(tempDir);
      testMultiPetCharmBestFit(tempDir);
      System.out.println("ALL L014BaselineGuardTest CHECKS PASSED");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
