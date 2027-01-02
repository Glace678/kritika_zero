/* 【模块职责】回归验证 BuyBackService 8 张扩展养成附属表的全量快照、全额回购无损还原与级联/确定性清理。
 * 【上游入口与下游输出】构造隔离 SQLite 库，覆盖完整 8 表、序列重分配、17 件 FIFO 淘汰（FK 开/关）、精简缺表库、部分售出及 1..999 价格守恒。
 * 【线程模型与不变量】单进程独占临时库；回购后 8 张扩展表精确绑定至新 instance_id/fullSerial，票据删除与淘汰后快照表零孤儿行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 BuyBackService 扩展附属快照表结构或清理逻辑后重跑本测试。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BuyBackService;

public final class L134BuyBackExtendedCompanionsTest {
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_L134_TestBlade";
  private static final String STACK_ID = "MAT_L134_Crystal";
  private static final long START_GOLD = 5_000_000L;
  private static final long SELL_PRICE = 1_250L;

  private static final List<String> EXTENDED_SNAPSHOT_TABLES =
      List.of(
          "track2_merchant_enchants",
          "track2_merchant_jewel_sockets",
          "track2_merchant_star_engrave",
          "track2_merchant_star_engrave_pieces",
          "track2_merchant_base_status",
          "track2_merchant_dice_reforge",
          "track2_merchant_given_name",
          "track2_merchant_pending_reidentify");

  private L134BuyBackExtendedCompanionsTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l134-buyback-extended-");
    verifyFullEightTableRoundTrip(tempDir.resolve("full-roundtrip.db"));
    verifySerialReallocationRebindsGivenName(tempDir.resolve("serial-rebind.db"));
    verifyFifo17EvictionZeroOrphans(tempDir.resolve("fifo-fk-on.db"), true);
    verifyFifo17EvictionZeroOrphans(tempDir.resolve("fifo-fk-off.db"), false);
    verifyMinimalSchemaCompatibility(tempDir.resolve("minimal-schema.db"));
    verifyPartialStackSaleSkipsExtendedCompanions(tempDir.resolve("partial-stack.db"));
    verifyLegacyPendingReidentifyWithoutBaseline(tempDir.resolve("legacy-pending.db"));
    verifyStackPriceConservation1To999(tempDir.resolve("price-sweep.db"));
    System.out.println(
        "PASS L134BuyBackExtendedCompanionsTest eightTables=true serialRebind=true "
            + "fifoFkOnOff=true minimalSchema=true partialStack=true legacyPending=true "
            + "priceSweep1To999=true");
  }

  private static void verifyFullEightTableRoundTrip(Path dbFile) throws Exception {
    try (Database db = openFixtureDb(dbFile, true, true)) {
      long targetId = 1001L;
      long siblingId = 1002L;
      long targetSerialHi = 2L;
      long targetSerialLo = 50001L;
      long targetFullSerial = fullSerial(targetSerialHi, targetSerialLo);
      long siblingFullSerial = fullSerial(2L, 50002L);

      insertEquipment(db, targetId, 5, targetSerialHi, targetSerialLo);
      insertEquipment(db, siblingId, 6, 2L, 50002L);
      seedAllCompanions(db, targetId, targetFullSerial, "霜火圣剑");
      seedAllCompanions(db, siblingId, siblingFullSerial, "凛冬之盾");

      long ticket = sellFullAndPurgeSource(db, targetId, SELL_PRICE);
      assertSourceCounts(db, targetId, targetFullSerial, 0);
      assertSourceCounts(db, siblingId, siblingFullSerial, 1);

      var buyBack = new BuyBackService(db);
      List<BuyBackService.Offer> offers = buyBack.list(OWNER, VENDOR);
      require(offers.size() == 1 && offers.getFirst().ticket() == ticket, "回购列表应包含售出票据");
      require(offers.getFirst().total() == SELL_PRICE, "回购报价应严格等于 sold_for");

      BuyBackService.Restored restored = buyBack.restore(OWNER, VENDOR, ticket);
      require(restored.instance() == targetId, "整件装备回购应恢复原 instance_id");
      require(restored.slot() == 5, "整件装备回购应优先回到原槽位");
      require(restored.wallet() == START_GOLD, "售出再回购后金币应 100% 守恒");

      verifyRestoredEightTables(db, restored.instance(), targetFullSerial, "霜火圣剑");
      verifyBaseCompanions(db, restored.instance(), targetFullSerial);
      assertSnapshotZeroForTicket(db, ticket);
      assertSourceCounts(db, siblingId, siblingFullSerial, 1);

      expectIllegalArgument(
          () -> buyBack.restore(OWNER, VENDOR, ticket), "No such sale");
      require(scalarLong(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD,
          "重复回购被拒后金币不得变化");
    }
  }

  private static void verifySerialReallocationRebindsGivenName(Path dbFile) throws Exception {
    try (Database db = openFixtureDb(dbFile, true, true)) {
      long targetId = 2001L;
      long oldHi = 3L;
      long oldLo = 88001L;
      long oldFullSerial = fullSerial(oldHi, oldLo);

      insertEquipment(db, targetId, 4, oldHi, oldLo);
      seedAllCompanions(db, targetId, oldFullSerial, "星辰重刃");

      long ticket = sellFullAndPurgeSource(db, targetId, SELL_PRICE);
      assertSourceCounts(db, targetId, oldFullSerial, 0);

      // Occupy the original (serial_hi, serial_lo) with another item so restore allocates a new one.
      insertEquipment(db, 2999L, 10, oldHi, oldLo);

      BuyBackService.Restored restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
      long newFullSerial = readItemFullSerial(db, restored.instance());
      require(newFullSerial != oldFullSerial, "序列号被占用时回购必须分配新 serial");
      require(
          scalarLong(
                  db,
                  "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?",
                  OWNER,
                  oldFullSerial)
              == 0L,
          "旧 serial 不得残留冠名记录");
      verifyRestoredEightTables(db, restored.instance(), newFullSerial, "星辰重刃");
      assertSnapshotZeroForTicket(db, ticket);
    }
  }

  private static void verifyFifo17EvictionZeroOrphans(Path dbFile, boolean foreignKeysOn)
      throws Exception {
    try (Database db = openFixtureDb(dbFile, true, true)) {
      long firstTicket = -1L;
      long secondTicket = -1L;
      for (int i = 0; i < 17; i++) {
        long itemId = 3001L + i;
        long serialLo = 90001L + i;
        long fs = fullSerial(0L, serialLo);
        insertEquipment(db, itemId, i, 0L, serialLo);
        seedAllCompanions(db, itemId, fs, "装备_" + i);
        long ticket = sellFullWithFkMode(dbFile, foreignKeysOn, itemId, SELL_PRICE + i);
        if (i == 0) {
          firstTicket = ticket;
        } else if (i == 1) {
          secondTicket = ticket;
        }
      }

      require(
          scalarLong(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER)
              == BuyBackService.LIMIT,
          "连续售出 17 件后回购槽位必须严格保持 16");
      require(
          scalarLong(db, "SELECT count(*) FROM track2_merchant_sale WHERE id=?", firstTicket) == 0L,
          "第 1 件票据必须已被 FIFO 淘汰");
      assertSnapshotZeroForTicket(db, firstTicket);

      for (String table : EXTENDED_SNAPSHOT_TABLES) {
        long orphans =
            scalarLong(
                db,
                "SELECT count(*) FROM "
                    + table
                    + " WHERE sale NOT IN (SELECT id FROM track2_merchant_sale)");
        require(orphans == 0L, "快照表 " + table + " 不得存在孤儿行 (fk=" + foreignKeysOn + ")");
      }

      // Restore ticket #2 and verify its 8 companion tables remain intact and clean up after restore.
      BuyBackService.Restored restored =
          new BuyBackService(db).restore(OWNER, VENDOR, secondTicket);
      verifyRestoredEightTables(db, restored.instance(), fullSerial(0L, 90002L), "装备_1");
      assertSnapshotZeroForTicket(db, secondTicket);
    }
  }

  private static void verifyMinimalSchemaCompatibility(Path dbFile) throws Exception {
    try (Database db = openFixtureDb(dbFile, false, false)) {
      long targetId = 4001L;
      insertEquipment(db, targetId, 1, 0L, 40001L);
      long ticket = sellFullAndPurgeSource(db, targetId, SELL_PRICE);
      BuyBackService.Restored restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
      require(restored.instance() == targetId && restored.wallet() == START_GOLD,
          "精简缺表库下 remember 与 restore 应零异常通过且金币守恒");
    }
  }

  private static void verifyPartialStackSaleSkipsExtendedCompanions(Path dbFile) throws Exception {
    try (Database db = openFixtureDb(dbFile, true, true)) {
      long stackId = 5001L;
      insertStackable(db, stackId, 2, 10, 50001L);
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,"
                      + "current_value,increase_steps,override_count,block_expiration_ms,updated_at) "
                      + "VALUES(?,?,?,?,?,?,?,?)")) {
        ps.setLong(1, OWNER);
        ps.setLong(2, stackId);
        ps.setString(3, "ATK_BASE");
        ps.setDouble(4, 99.0);
        ps.setInt(5, 1);
        ps.setInt(6, 1);
        ps.setLong(7, 0L);
        ps.setLong(8, 1700000000L);
        ps.executeUpdate();
      }

      long ticket;
      try (Connection conn = db.open();
          Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        ticket = BuyBackService.remember(conn, OWNER, VENDOR, stackId, 4, 250L);
        execUpdate(
            conn,
            "UPDATE character_inventory SET stack_count=stack_count-4 WHERE id=? AND character_id=?",
            stackId,
            OWNER);
        execUpdate(conn, "UPDATE game_character SET gold=gold+1000 WHERE id=?", OWNER);
        tx.execute("COMMIT");
      }

      assertSnapshotZeroForTicket(db, ticket);
      BuyBackService.Restored restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
      require(restored.instance() != stackId, "部分售出回购应生成新堆叠实例");
      require(restored.wallet() == START_GOLD, "部分售出回购金币应精确守恒");
      require(
          scalarLong(
                  db,
                  "SELECT count(*) FROM p12_base_status_state WHERE character_id=? AND instance_id=?",
                  OWNER,
                  restored.instance())
              == 0L,
          "部分售出不得触发扩展养成表还原");
    }
  }

  private static void verifyLegacyPendingReidentifyWithoutBaseline(Path dbFile) throws Exception {
    try (Database db = openFixtureDb(dbFile, true, false)) {
      long targetId = 6001L;
      insertEquipment(db, targetId, 3, 0L, 60001L);
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO pending_reidentify_options(character_id,instance_id,"
                      + "candidate_options_json,locked_indices_json,protector_item_id,"
                      + "evaluation_item_id,catalyst_item_id,created_at_ms) "
                      + "VALUES(?,?,?,?,?,?,?,?)")) {
        ps.setLong(1, OWNER);
        ps.setLong(2, targetId);
        ps.setString(3, "[{\"k\":\"CRIT\",\"v\":12.5}]");
        ps.setString(4, "[0]");
        ps.setString(5, "Protector_01");
        ps.setString(6, "Eval_01");
        ps.setString(7, "Catalyst_01");
        ps.setLong(8, 1700000123L);
        ps.executeUpdate();
      }

      long ticket = sellFullAndPurgeSource(db, targetId, SELL_PRICE);
      BuyBackService.Restored restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
      require(
          "[{\"k\":\"CRIT\",\"v\":12.5}]"
              .equals(
                  scalarString(
                      db,
                      "SELECT candidate_options_json FROM pending_reidentify_options "
                          + "WHERE character_id=? AND instance_id=?",
                      OWNER,
                      restored.instance())),
          "缺 baseline_options_json 列的旧表应安全快照并还原");
    }
  }

  private static void verifyStackPriceConservation1To999(Path dbFile) throws Exception {
    try (Database db = openFixtureDb(dbFile, true, true)) {
      var buyBack = new BuyBackService(db);
      for (int count = 1; count <= 999; count++) {
        long itemId = 10_000L + count;
        long unitPrice = 37L;
        insertStackable(db, itemId, 0, count, 100_000L + count);
        long ticket;
        try (Connection conn = db.open();
            Statement tx = conn.createStatement()) {
          tx.execute("BEGIN IMMEDIATE");
          ticket = BuyBackService.remember(conn, OWNER, VENDOR, itemId, count, unitPrice);
          execUpdate(conn, "DELETE FROM character_inventory WHERE id=?", itemId);
          execUpdate(
              conn,
              "UPDATE game_character SET gold=gold+? WHERE id=?",
              count * unitPrice,
              OWNER);
          tx.execute("COMMIT");
        }
        BuyBackService.Restored restored = buyBack.restore(OWNER, VENDOR, ticket);
        require(restored.wallet() == START_GOLD, "堆叠数 " + count + " 售出再回购金币不得有套利偏差");
        try (Connection conn = db.open()) {
          execUpdate(conn, "DELETE FROM character_inventory WHERE id=?", restored.instance());
        }
      }
    }
  }

  private static Database openFixtureDb(
      Path dbFile, boolean withExtendedTables, boolean withPendingBaseline) throws Exception {
    Database db = new Database(dbFile.toString());
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, gold INTEGER NOT NULL, delete_at TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
              + "MaxPossessionLimit INTEGER NOT NULL, MaxStackCount INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key TEXT NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, "
              + "durability REAL NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL, "
              + "created_at TEXT NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, "
              + "option_choice TEXT NOT NULL DEFAULT '', expire_time TEXT NOT NULL DEFAULT '', "
              + "tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE solo_enhance_blessing("
              + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "misses INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE track2_merchant_sale("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
              + "vendor TEXT NOT NULL, sold_for INTEGER NOT NULL, "
              + "original_instance INTEGER NOT NULL, was_full INTEGER NOT NULL, "
              + "original_tab INTEGER NOT NULL, original_slot INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, "
              + "serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL, durability REAL NOT NULL, enhance_level INTEGER NOT NULL, "
              + "amount INTEGER NOT NULL, option_choice TEXT NOT NULL DEFAULT '', "
              + "expire_time TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL, "
              + "misses INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE track2_merchant_status("
              + "sale INTEGER NOT NULL REFERENCES track2_merchant_sale(id) ON DELETE CASCADE, "
              + "kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, "
              + "source TEXT NOT NULL, PRIMARY KEY(sale, kind, status_key))");
      if (withExtendedTables) {
        createExtendedTables(st, withPendingBaseline);
      }
      st.execute("INSERT INTO game_character(id,name,gold,delete_at) VALUES(1,'Hero'," + START_GOLD + ",NULL)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,MaxPossessionLimit,MaxStackCount) VALUES(101,'" + GEAR_ID + "',0,1)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,MaxPossessionLimit,MaxStackCount) VALUES(102,'" + STACK_ID + "',0,999)");
    }
    return db;
  }

  private static void createExtendedTables(Statement st, boolean withPendingBaseline)
      throws SQLException {
    st.execute(
        "CREATE TABLE economy_enhance_pity("
            + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, "
            + "level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    st.execute(
        "CREATE TABLE p3_dye("
            + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
            + "PRIMARY KEY(instance, channel))");
    st.execute(
        "CREATE TABLE character_item_enchants("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
            + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
            + "increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, "
            + "relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, "
            + "applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
    st.execute(
        "CREATE TABLE p12_item_jewel_sockets("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2), "
            + "primary_socket_shape_id TEXT NOT NULL DEFAULT '', "
            + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '', "
            + "primary_jewel_id TEXT NOT NULL DEFAULT '', "
            + "secondary_jewel_id TEXT NOT NULL DEFAULT '', "
            + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    st.execute(
        "CREATE TABLE p12_item_star_engrave("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0), "
            + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    st.execute(
        "CREATE TABLE p12_item_star_engrave_pieces("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0), "
            + "active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0, 1)), "
            + "attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0), "
            + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id, piece_slot))");
    st.execute(
        "CREATE TABLE p12_base_status_state("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0, "
            + "value REAL GENERATED ALWAYS AS (current_value) VIRTUAL, "
            + "increase_steps INTEGER NOT NULL DEFAULT 0, "
            + "override_count INTEGER NOT NULL DEFAULT 0, "
            + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, "
            + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
    st.execute(
        "CREATE TABLE p12_dice_reforge_state("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, "
            + "reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id, instance_id, option_slot))");
    st.execute(
        "CREATE TABLE p12_equipment_given_name("
            + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
            + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id, item_serial))");
    st.execute(
        "CREATE TABLE pending_reidentify_options("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "candidate_options_json TEXT NOT NULL,"
            + (withPendingBaseline ? " baseline_options_json TEXT NOT NULL DEFAULT ''," : "")
            + " locked_indices_json TEXT NOT NULL, "
            + "protector_item_id TEXT NOT NULL DEFAULT '', "
            + "evaluation_item_id TEXT NOT NULL DEFAULT '', "
            + "catalyst_item_id TEXT NOT NULL DEFAULT '', "
            + "created_at_ms INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
  }

  private static void insertEquipment(
      Database db, long id, int slot, long serialHi, long serialLo) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
                    + "created_at,enhance_level,option_choice,expire_time,tab) "
                    + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
      ps.setLong(1, id);
      ps.setLong(2, OWNER);
      ps.setString(3, "SLOT_" + slot);
      ps.setInt(4, slot);
      ps.setLong(5, serialLo);
      ps.setLong(6, serialHi);
      ps.setString(7, GEAR_ID);
      ps.setLong(8, 101L);
      ps.setString(9, "MYTHIC");
      ps.setDouble(10, 100.0);
      ps.setInt(11, 1);
      ps.setInt(12, 0);
      ps.setString(13, "2027-01-01T00:00:00Z");
      ps.setInt(14, 15);
      ps.setString(15, "OPT_A");
      ps.setString(16, "");
      ps.setInt(17, 0);
      ps.executeUpdate();
    }
  }

  private static void insertStackable(
      Database db, long id, int slot, int count, long serialLo) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
                    + "created_at,enhance_level,option_choice,expire_time,tab) "
                    + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
      ps.setLong(1, id);
      ps.setLong(2, OWNER);
      ps.setString(3, "SLOT_" + slot);
      ps.setInt(4, slot);
      ps.setLong(5, serialLo);
      ps.setLong(6, 0L);
      ps.setString(7, STACK_ID);
      ps.setLong(8, 102L);
      ps.setString(9, "RARE");
      ps.setDouble(10, 100.0);
      ps.setInt(11, count);
      ps.setInt(12, 0);
      ps.setString(13, "2027-01-01T00:00:00Z");
      ps.setInt(14, 0);
      ps.setString(15, "");
      ps.setString(16, "");
      ps.setInt(17, 1);
      ps.executeUpdate();
    }
  }

  private static void seedAllCompanions(
      Database db, long itemId, long fullSerial, String givenName) throws SQLException {
    try (Connection conn = db.open()) {
      execUpdate(
          conn,
          "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
              + "VALUES(?,?,?,?,?)",
          itemId, "OPTION", "ATK_POWER", 320.5, "IDENTIFY");
      execUpdate(
          conn,
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?)",
          itemId, OWNER, 4);
      execUpdate(
          conn,
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,?,?)",
          itemId, fullSerial, 15, 7);
      execUpdate(
          conn,
          "INSERT INTO p3_dye(instance,channel,color) VALUES(?,?,?)",
          itemId, 1, 0xFF3366);
      execUpdate(
          conn,
          "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
              + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,"
              + "market_product_id,applied_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
          OWNER, itemId, 0, "ENC_FIRE_01", "SCROLL_FIRE", "LEGEND", "FIRE_ATK", "PLUS",
          48.5, 0.12, 0L, 1700000010L);
      execUpdate(
          conn,
          "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
              + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,"
              + "market_product_id,applied_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
          OWNER, itemId, 1, "ENC_CRIT_02", "SCROLL_CRIT", "MYTHIC", "CRIT_DMG", "RATE",
          15.0, 0.05, 0L, 1700000011L);
      execUpdate(
          conn,
          "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
              + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,"
              + "secondary_jewel_id,updated_at) VALUES(?,?,?,?,?,?,?,?)",
          OWNER, itemId, 2, "SHAPE_ROUND", "SHAPE_SQUARE", "JEWEL_RUBY_09",
          "JEWEL_SAPPHIRE_08", 1700000020L);
      execUpdate(
          conn,
          "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
              + "VALUES(?,?,?,?)",
          OWNER, itemId, 7, 1700000030L);
      execUpdate(
          conn,
          "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,"
              + "active,attempt_count,updated_at) VALUES(?,?,?,?,?,?)",
          OWNER, itemId, 0, 1, 3, 1700000031L);
      execUpdate(
          conn,
          "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,"
              + "active,attempt_count,updated_at) VALUES(?,?,?,?,?,?)",
          OWNER, itemId, 1, 0, 5, 1700000032L);
      execUpdate(
          conn,
          "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,"
              + "current_value,increase_steps,override_count,block_expiration_ms,updated_at) "
              + "VALUES(?,?,?,?,?,?,?,?)",
          OWNER, itemId, "BASE_ATK_75", 142.5, 4, 2, 999000L, 1700000040L);
      execUpdate(
          conn,
          "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,"
              + "event_option_id,reforge_count,updated_at) VALUES(?,?,?,?,?,?)",
          OWNER, itemId, 0, "DICE_OPT_BOSS_DMG", 6, 1700000050L);
      execUpdate(
          conn,
          "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,"
              + "event_option_id,reforge_count,updated_at) VALUES(?,?,?,?,?,?)",
          OWNER, itemId, 1, "DICE_OPT_ATK_SPEED", 2, 1700000051L);
      execUpdate(
          conn,
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(?,?,?,?)",
          OWNER, fullSerial, givenName, 1700000060L);
      execUpdate(
          conn,
          "INSERT INTO pending_reidentify_options(character_id,instance_id,"
              + "candidate_options_json,baseline_options_json,locked_indices_json,"
              + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms) "
              + "VALUES(?,?,?,?,?,?,?,?,?)",
          OWNER, itemId, "[{\"k\":\"ATK\",\"v\":99}]", "[{\"k\":\"ATK\",\"v\":50}]",
          "[0,2]", "PROT_99", "EVAL_99", "CAT_99", 1700000070L);
    }
  }

  private static long sellFullAndPurgeSource(Database db, long itemId, long price)
      throws SQLException {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      long ticket = BuyBackService.remember(conn, OWNER, VENDOR, itemId, 1, price);
      InventoryActionDao.deleteItemAuxRowsInTx(conn, OWNER, itemId);
      if (tableExists(conn, "pending_reidentify_options")) {
        execUpdate(
            conn,
            "DELETE FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
            OWNER,
            itemId);
      }
      execUpdate(conn, "DELETE FROM character_inventory WHERE id=? AND character_id=?", itemId, OWNER);
      execUpdate(conn, "UPDATE game_character SET gold=gold+? WHERE id=?", price, OWNER);
      tx.execute("COMMIT");
      return ticket;
    }
  }

  private static long sellFullWithFkMode(
      Path dbFile, boolean foreignKeysOn, long itemId, long price) throws SQLException {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        Statement tx = conn.createStatement()) {
      tx.execute("PRAGMA foreign_keys=" + (foreignKeysOn ? "ON" : "OFF"));
      tx.execute("BEGIN IMMEDIATE");
      long ticket = BuyBackService.remember(conn, OWNER, VENDOR, itemId, 1, price);
      InventoryActionDao.deleteItemAuxRowsInTx(conn, OWNER, itemId);
      execUpdate(
          conn,
          "DELETE FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
          OWNER,
          itemId);
      execUpdate(conn, "DELETE FROM character_inventory WHERE id=? AND character_id=?", itemId, OWNER);
      execUpdate(conn, "UPDATE game_character SET gold=gold+? WHERE id=?", price, OWNER);
      tx.execute("COMMIT");
      return ticket;
    }
  }

  private static void assertSourceCounts(
      Database db, long itemId, long fullSerial, int expectedUnit) throws SQLException {
    int expectedTwo = expectedUnit * 2;
    require(
        scalarLong(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", itemId)
            == expectedTwo,
        "character_item_enchants 行数不符");
    require(
        scalarLong(
                db,
                "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
                OWNER,
                itemId)
            == expectedUnit,
        "p12_item_jewel_sockets 行数不符");
    require(
        scalarLong(
                db,
                "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=? AND item_row_id=?",
                OWNER,
                itemId)
            == expectedUnit,
        "p12_item_star_engrave 行数不符");
    require(
        scalarLong(
                db,
                "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id=? AND item_row_id=?",
                OWNER,
                itemId)
            == expectedTwo,
        "p12_item_star_engrave_pieces 行数不符");
    require(
        scalarLong(
                db,
                "SELECT count(*) FROM p12_base_status_state WHERE character_id=? AND instance_id=?",
                OWNER,
                itemId)
            == expectedUnit,
        "p12_base_status_state 行数不符");
    require(
        scalarLong(
                db,
                "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=? AND instance_id=?",
                OWNER,
                itemId)
            == expectedTwo,
        "p12_dice_reforge_state 行数不符");
    require(
        scalarLong(
                db,
                "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?",
                OWNER,
                fullSerial)
            == expectedUnit,
        "p12_equipment_given_name 行数不符");
    require(
        scalarLong(
                db,
                "SELECT count(*) FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
                OWNER,
                itemId)
            == expectedUnit,
        "pending_reidentify_options 行数不符");
  }

  private static void verifyRestoredEightTables(
      Database db, long instanceId, long fullSerial, String expectedName) throws SQLException {
    assertSourceCounts(db, instanceId, fullSerial, 1);
    require(
        "ENC_FIRE_01|FIRE_ATK|48.5|0.12"
            .equals(
                scalarString(
                    db,
                    "SELECT enchant_id||'|'||stat_key||'|'||stat_value||'|'||relative_rate "
                        + "FROM character_item_enchants WHERE inventory_id=? AND slot_index=0",
                    instanceId)),
        "附魔槽位 0 还原不精确");
    require(
        "2|SHAPE_ROUND|SHAPE_SQUARE|JEWEL_RUBY_09|JEWEL_SAPPHIRE_08"
            .equals(
                scalarString(
                    db,
                    "SELECT socket_count||'|'||primary_socket_shape_id||'|'||secondary_socket_shape_id"
                        + "||'|'||primary_jewel_id||'|'||secondary_jewel_id "
                        + "FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
                    OWNER,
                    instanceId)),
        "宝石孔位与镶嵌宝石还原不精确");
    require(
        scalarLong(
                db,
                "SELECT star_level FROM p12_item_star_engrave WHERE character_id=? AND item_row_id=?",
                OWNER,
                instanceId)
            == 7L,
        "星刻等级还原不精确");
    require(
        "1|3"
            .equals(
                scalarString(
                    db,
                    "SELECT active||'|'||attempt_count FROM p12_item_star_engrave_pieces "
                        + "WHERE character_id=? AND item_row_id=? AND piece_slot=0",
                    OWNER,
                    instanceId)),
        "星刻碎片进度还原不精确");
    require(
        "BASE_ATK_75|142.5|142.5|4|2|999000"
            .equals(
                scalarString(
                    db,
                    "SELECT base_status_id||'|'||current_value||'|'||value||'|'||increase_steps"
                        + "||'|'||override_count||'|'||block_expiration_ms "
                        + "FROM p12_base_status_state WHERE character_id=? AND instance_id=?",
                    OWNER,
                    instanceId)),
        "基础属性及虚拟列 value 还原不精确");
    require(
        "DICE_OPT_BOSS_DMG|6"
            .equals(
                scalarString(
                    db,
                    "SELECT event_option_id||'|'||reforge_count FROM p12_dice_reforge_state "
                        + "WHERE character_id=? AND instance_id=? AND option_slot=0",
                    OWNER,
                    instanceId)),
        "骰子重铸状态还原不精确");
    require(
        expectedName.equals(
            scalarString(
                db,
                "SELECT given_name FROM p12_equipment_given_name "
                    + "WHERE character_id=? AND item_serial=?",
                OWNER,
                fullSerial)),
        "装备冠名还原不精确");
    require(
        "[{\"k\":\"ATK\",\"v\":99}]|[{\"k\":\"ATK\",\"v\":50}]|[0,2]|PROT_99|EVAL_99|CAT_99|1700000070"
            .equals(
                scalarString(
                    db,
                    "SELECT candidate_options_json||'|'||baseline_options_json||'|'||locked_indices_json"
                        + "||'|'||protector_item_id||'|'||evaluation_item_id||'|'||catalyst_item_id"
                        + "||'|'||created_at_ms FROM pending_reidentify_options "
                        + "WHERE character_id=? AND instance_id=?",
                    OWNER,
                    instanceId)),
        "待确认重鉴定选项还原不精确");
  }

  private static void verifyBaseCompanions(Database db, long instanceId, long fullSerial)
      throws SQLException {
    require(
        scalarLong(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=?", instanceId)
            == 1L,
        "基础 equipment_instance_status 应完整还原");
    require(
        scalarLong(
                db,
                "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?",
                instanceId,
                OWNER)
            == 4L,
        "基础 solo_enhance_blessing 应完整还原");
    require(
        scalarLong(
                db,
                "SELECT misses FROM economy_enhance_pity WHERE instance_id=? AND item_uid=?",
                instanceId,
                fullSerial)
            == 7L,
        "基础 economy_enhance_pity 应完整还原");
    require(
        scalarLong(db, "SELECT color FROM p3_dye WHERE instance=? AND channel=1", instanceId)
            == 0xFF3366L,
        "基础 p3_dye 应完整还原");
  }

  private static void assertSnapshotZeroForTicket(Database db, long ticket) throws SQLException {
    for (String table : EXTENDED_SNAPSHOT_TABLES) {
      require(
          scalarLong(db, "SELECT count(*) FROM " + table + " WHERE sale=?", ticket) == 0L,
          "快照表 " + table + " 票据 " + ticket + " 必须清零");
    }
    require(
        scalarLong(db, "SELECT count(*) FROM track2_merchant_status WHERE sale=?", ticket) == 0L,
        "track2_merchant_status 票据必须清零");
    require(
        scalarLong(db, "SELECT count(*) FROM track2_merchant_pity WHERE sale=?", ticket) == 0L,
        "track2_merchant_pity 票据必须清零");
    require(
        scalarLong(db, "SELECT count(*) FROM track2_merchant_dye WHERE sale=?", ticket) == 0L,
        "track2_merchant_dye 票据必须清零");
  }

  private static long readItemFullSerial(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT item_serial_hi, item_serial FROM character_inventory WHERE id=?")) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "未找到恢复后的装备行: " + instanceId);
        return fullSerial(rs.getLong(1), rs.getLong(2));
      }
    }
  }

  private static long fullSerial(long hi, long lo) {
    return (hi << 32) | (lo & 0xffffffffL);
  }

  private static boolean tableExists(Connection conn, String table) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalarLong(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String scalarString(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String expectedMessage)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      require(
          ex.getMessage() != null && ex.getMessage().contains(expectedMessage),
          "异常信息不符: " + ex.getMessage());
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException(" + expectedMessage + ")");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
