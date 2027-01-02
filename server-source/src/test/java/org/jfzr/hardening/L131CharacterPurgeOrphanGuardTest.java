/* 【模块职责】验证 InventoryDao.purgeCharacterAssetsInTx 的事务内全链路角色资产清理与孤儿守卫契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中调用 InventoryDao 与 CharacterDao，不触碰生产存档或网络。
 * 【线程模型与不变量】所有隔离库均开启 PRAGMA foreign_keys=ON；清理仅作用于目标角色且严格服从外部事务边界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录创建并回收合成库，变更后复测全链路清理、回滚与缺表兼容。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryDao;

public final class L131CharacterPurgeOrphanGuardTest {
  private static final List<String> ANCILLARY_TABLES =
      List.of(
          "character_item_enchants",
          "p12_item_jewel_sockets",
          "p12_item_star_engrave",
          "p12_item_star_engrave_pieces",
          "p12_base_status_state",
          "p12_dice_reforge_state",
          "p12_equipment_given_name",
          "pending_reidentify_options",
          "p12_avatar_quickslot",
          "p19_pet_inventory_link");

  private static final int EXPECTED_FULL_DIRECT_DELETES = 6 + ANCILLARY_TABLES.size();

  private L131CharacterPurgeOrphanGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("l131-character-purge-orphan-guard-");
    boolean ownDir = args.length == 0;
    Path fullDb = workDir.resolve("full-purge.fixture.db");
    Path rollbackDb = workDir.resolve("rollback-purge.fixture.db");
    Path minimalDb = workDir.resolve("minimal-schema.fixture.db");
    Path emptyDb = workDir.resolve("empty-schema.fixture.db");
    Path baselineDb = workDir.resolve("orphan-baseline.fixture.db");
    try {
      checkArgumentValidation(fullDb);
      checkPurgeAndSiblingIsolation(fullDb);
      checkTransactionRollback(rollbackDb);
      checkMissingOptionalTables(minimalDb, emptyDb);
      checkCurrentCharacterDaoOrphanBaseline(baselineDb);
      System.out.println(
          "L131_CHARACTER_PURGE_ORPHAN_GUARD_OK: validation, full-purge, sibling-isolation, "
              + "tx-rollback, missing-optional-tables, orphan-baseline");
    } finally {
      deleteDbFiles(fullDb);
      deleteDbFiles(rollbackDb);
      deleteDbFiles(minimalDb);
      deleteDbFiles(emptyDb);
      deleteDbFiles(baselineDb);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void checkArgumentValidation(Path fixture) throws Exception {
    try (Database db = new Database(fixture.toString());
        Connection conn = db.open()) {
      requireForeignKeysEnabled(conn);
      assertThrowsIllegalArgument(
          () -> InventoryDao.purgeCharacterAssetsInTx(null, 1L), "null connection");
      assertThrowsIllegalArgument(
          () -> InventoryDao.purgeCharacterAssetsInTx(conn, 0L), "zero characterId");
      assertThrowsIllegalArgument(
          () -> InventoryDao.purgeCharacterAssetsInTx(conn, -99L), "negative characterId");
    }
  }

  private static void checkPurgeAndSiblingIsolation(Path fixture) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      db.applySchema();
      createAssetSchema(db, true);
      long accId = new AccountDao(db).findOrCreate("l131_acc", "").id();
      CharacterDao characters = new CharacterDao(db);
      CharacterDao.Character charA = characters.create(accId, 0, "hero_delete_a", 1);
      CharacterDao.Character charB = characters.create(accId, 1, "hero_keep_b", 1);
      require(charA != null && charB != null, "seed characters failed");

      SeededAssets assetsA = seedCharacterAssets(db, charA.id(), 1001L, 0x112233, "IMP_A");
      SeededAssets assetsB = seedCharacterAssets(db, charB.id(), 2001L, 0x445566, "IMP_B");

      int deleted = purgeInImmediateTx(db, charA.id(), false);
      require(
          deleted == EXPECTED_FULL_DIRECT_DELETES,
          "expected " + EXPECTED_FULL_DIRECT_DELETES + " direct deleted rows for charA, got "
              + deleted);

      assertAssetCounts(db, charA.id(), assetsA, 0, 0, 0, 0, 0, 0, "charA after commit");
      assertAssetCounts(db, charB.id(), assetsB, 2, 2, 1, 2, 1, 1, "charB after charA purge");
      assertSiblingPayloadIntact(db, charB.id(), assetsB, 0x445566, "IMP_B");
    }
  }

  private static void checkTransactionRollback(Path fixture) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      db.applySchema();
      createAssetSchema(db, true);
      long accId = new AccountDao(db).findOrCreate("l131_rollback_acc", "").id();
      CharacterDao.Character charA = new CharacterDao(db).create(accId, 0, "hero_rollback", 1);
      require(charA != null, "seed rollback character failed");

      SeededAssets assetsA = seedCharacterAssets(db, charA.id(), 3001L, 0x778899, "IMP_RB");
      int deleted = purgeInImmediateTx(db, charA.id(), true);
      require(
          deleted == EXPECTED_FULL_DIRECT_DELETES,
          "expected " + EXPECTED_FULL_DIRECT_DELETES + " deleted rows before rollback, got "
              + deleted);

      assertAssetCounts(db, charA.id(), assetsA, 2, 2, 1, 2, 1, 1, "charA after rollback");
    }
  }

  private static void checkMissingOptionalTables(Path minimalDb, Path emptyDb) throws Exception {
    try (Database db = new Database(minimalDb.toString())) {
      db.applySchema();
      createAssetSchema(db, false);
      long accId = new AccountDao(db).findOrCreate("l131_minimal_acc", "").id();
      CharacterDao characters = new CharacterDao(db);
      CharacterDao.Character charA = characters.create(accId, 0, "minimal_a", 1);
      CharacterDao.Character charB = characters.create(accId, 1, "minimal_b", 1);
      require(charA != null && charB != null, "seed minimal characters failed");

      seedMinimalAssets(db, charA.id(), 4001L);
      seedMinimalAssets(db, charB.id(), 5001L);

      int deleted = purgeInImmediateTx(db, charA.id(), false);
      require(deleted == 3, "expected 3 deleted rows in minimal schema, got " + deleted);
      require(countByChar(db, "character_inventory", charA.id()) == 0, "minimal charA inv != 0");
      require(countByChar(db, "character_equipment", charA.id()) == 0, "minimal charA eq != 0");
      require(countByChar(db, "character_inventory", charB.id()) == 2, "minimal charB inv != 2");
      require(countByChar(db, "character_equipment", charB.id()) == 1, "minimal charB eq != 1");
    }

    try (Database db = new Database(emptyDb.toString())) {
      int deleted = purgeInImmediateTx(db, 1L, false);
      require(deleted == 0, "expected 0 deleted rows when no asset tables exist, got " + deleted);
    }
  }

  private static void checkCurrentCharacterDaoOrphanBaseline(Path fixture) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      db.applySchema();
      createAssetSchema(db, true);
      long accId = new AccountDao(db).findOrCreate("l131_baseline_acc", "").id();
      CharacterDao characters = new CharacterDao(db);
      CharacterDao.Character expired = characters.create(accId, 0, "expired_hero", 1);
      CharacterDao.Character alive = characters.create(accId, 1, "alive_hero", 1);
      require(expired != null && alive != null, "seed baseline characters failed");

      SeededAssets expiredAssets = seedCharacterAssets(db, expired.id(), 6001L, 0xABCDEF, "IMP_EX");
      SeededAssets aliveAssets = seedCharacterAssets(db, alive.id(), 7001L, 0x123456, "IMP_AL");
      LocalDateTime expiredAt = LocalDateTime.now().minusHours(2);
      markExpired(db, expired.id(), expiredAt.toString());

      int purgedChars = characters.purgeExpiredByLogin("l131_baseline_acc", expiredAt);
      require(purgedChars == 1, "expected 1 expired character purged, got " + purgedChars);
      require(characters.findByName("l131_baseline_acc", "expired_hero") == null, "role remained");

      // 基线对比：现网 CharacterDao 尚未挂接资产清理，全部 14 张非级联资产表与 p3_dye 仍存在孤儿记录
      assertAssetCounts(db, expired.id(), expiredAssets, 2, 2, 1, 2, 1, 1, "baseline orphans");

      // 使用 L131 清理接口在同一事务内可将孤儿记录彻底归零，且不影响同账号存活角色
      int cleaned = purgeInImmediateTx(db, expired.id(), false);
      require(
          cleaned == EXPECTED_FULL_DIRECT_DELETES,
          "expected " + EXPECTED_FULL_DIRECT_DELETES + " orphan rows cleaned, got " + cleaned);
      assertAssetCounts(db, expired.id(), expiredAssets, 0, 0, 0, 0, 0, 0, "orphans cleaned");
      assertAssetCounts(db, alive.id(), aliveAssets, 2, 2, 1, 2, 1, 1, "alive sibling intact");
    }
  }

  private static int purgeInImmediateTx(Database db, long charId, boolean rollback)
      throws SQLException {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      requireForeignKeysEnabled(conn);
      tx.execute("BEGIN IMMEDIATE");
      int deleted = InventoryDao.purgeCharacterAssetsInTx(conn, charId);
      tx.execute(rollback ? "ROLLBACK" : "COMMIT");
      return deleted;
    }
  }

  private static void createAssetSchema(Database db, boolean includeOptionalTables)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,"
              + "source TEXT,note TEXT,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
      if (!includeOptionalTables) {
        return;
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER NOT NULL,"
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
              + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
              + "PRIMARY KEY(instance_id,kind,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye("
              + "instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,"
              + "channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),"
              + "color INTEGER NOT NULL,PRIMARY KEY(instance,channel))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p8_imprinting_slot("
              + "character_id INTEGER NOT NULL,slot_type INTEGER NOT NULL,"
              + "imprinting_id TEXT NOT NULL,imprinting_grade INTEGER NOT NULL,"
              + "instance_id INTEGER,PRIMARY KEY(character_id,slot_type))");
      createAncillarySchema(st);
    }
  }

  private static void createAncillarySchema(Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_item_enchants("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "inventory_id INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
            + "enchant_id TEXT NOT NULL,scroll_item_id TEXT NOT NULL,"
            + "grade TEXT NOT NULL DEFAULT '',stat_key TEXT NOT NULL DEFAULT '',"
            + "increase_type TEXT NOT NULL DEFAULT 'PLUS',stat_value REAL NOT NULL DEFAULT 0.0,"
            + "relative_rate REAL NOT NULL DEFAULT 0.0,market_product_id INTEGER NOT NULL DEFAULT 0,"
            + "applied_at INTEGER NOT NULL,UNIQUE(inventory_id,slot_index))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
            + "character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,"
            + "socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2),"
            + "primary_socket_shape_id TEXT NOT NULL DEFAULT '',"
            + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '',"
            + "primary_jewel_id TEXT NOT NULL DEFAULT '',"
            + "secondary_jewel_id TEXT NOT NULL DEFAULT '',"
            + "updated_at INTEGER NOT NULL,PRIMARY KEY(character_id,item_row_id))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
            + "character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,"
            + "star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),"
            + "updated_at INTEGER NOT NULL,PRIMARY KEY(character_id,item_row_id))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
            + "character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,"
            + "piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0),"
            + "active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0,1)),"
            + "attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),"
            + "updated_at INTEGER NOT NULL,PRIMARY KEY(character_id,item_row_id,piece_slot))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_base_status_state("
            + "character_id INTEGER NOT NULL,instance_id INTEGER NOT NULL,"
            + "base_status_id TEXT NOT NULL,current_value REAL NOT NULL DEFAULT 0,"
            + "value REAL GENERATED ALWAYS AS (current_value) VIRTUAL,"
            + "increase_steps INTEGER NOT NULL DEFAULT 0,override_count INTEGER NOT NULL DEFAULT 0,"
            + "block_expiration_ms INTEGER NOT NULL DEFAULT 0,updated_at INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,instance_id))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state("
            + "character_id INTEGER NOT NULL,instance_id INTEGER NOT NULL,"
            + "option_slot INTEGER NOT NULL,event_option_id TEXT NOT NULL,"
            + "reforge_count INTEGER NOT NULL DEFAULT 1,updated_at INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,instance_id,option_slot))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
            + "character_id INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "given_name TEXT NOT NULL,updated_at INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,item_serial))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS pending_reidentify_options("
            + "character_id INTEGER NOT NULL,instance_id INTEGER NOT NULL,"
            + "candidate_options_json TEXT NOT NULL,baseline_options_json TEXT NOT NULL DEFAULT '',"
            + "locked_indices_json TEXT NOT NULL,protector_item_id TEXT NOT NULL DEFAULT '',"
            + "evaluation_item_id TEXT NOT NULL DEFAULT '',catalyst_item_id TEXT NOT NULL DEFAULT '',"
            + "created_at_ms INTEGER NOT NULL,PRIMARY KEY(character_id,instance_id))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_avatar_quickslot("
            + "character_id INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
            + "part_slot INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "updated_at INTEGER NOT NULL,PRIMARY KEY(character_id,slot_index,part_slot))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p19_pet_inventory_link("
            + "pet_serial INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,"
            + "created_at INTEGER NOT NULL)");
  }

  private static SeededAssets seedCharacterAssets(
      Database db, long charId, long serialBase, int dyeColor, String imprintingId)
      throws SQLException {
    try (Connection conn = db.open()) {
      long inv1 = insertInventoryRow(conn, charId, 0, serialBase, "SWORD_01", 1);
      long inv2 = insertInventoryRow(conn, charId, 1, serialBase + 1L, "POTION_01", 0);
      insertInstanceStatus(conn, inv1, "ATK", 120.5);
      insertInstanceStatus(conn, inv2, "HP", 50.0);
      insertEquipment(conn, charId, "WEAPON", 9001, inv1);
      insertDye(conn, inv1, 0, dyeColor);
      insertDye(conn, inv1, 1, dyeColor + 1);
      insertImprinting(conn, charId, 1, imprintingId, 3, inv1);
      seedAncillaryAssets(conn, charId, inv1, serialBase, imprintingId);
      return new SeededAssets(inv1, inv2);
    }
  }

  private static void seedAncillaryAssets(
      Connection conn, long charId, long invId, long serialBase, String tag) throws SQLException {
    exec(
        conn,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,applied_at) VALUES (?,?,0,?,'SCROLL_01',1000)",
        charId,
        invId,
        "ENC_" + tag);
    exec(
        conn,
        "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
            + "primary_jewel_id,updated_at) VALUES (?,?,1,?,1000)",
        charId,
        invId,
        "JEWEL_" + tag);
    exec(
        conn,
        "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
            + "VALUES (?,?,3,1000)",
        charId,
        invId);
    exec(
        conn,
        "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,"
            + "attempt_count,updated_at) VALUES (?,?,0,1,2,1000)",
        charId,
        invId);
    exec(
        conn,
        "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,current_value,"
            + "updated_at) VALUES (?,?,?,15.5,1000)",
        charId,
        invId,
        "BASE_" + tag);
    exec(
        conn,
        "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,event_option_id,"
            + "updated_at) VALUES (?,?,0,?,1000)",
        charId,
        invId,
        "DICE_" + tag);
    exec(
        conn,
        "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
            + "VALUES (?,?,?,1000)",
        charId,
        serialBase,
        "NAME_" + tag);
    exec(
        conn,
        "INSERT INTO pending_reidentify_options(character_id,instance_id,candidate_options_json,"
            + "locked_indices_json,created_at_ms) VALUES (?,?,'[]','[]',1000)",
        charId,
        invId);
    exec(
        conn,
        "INSERT INTO p12_avatar_quickslot(character_id,slot_index,part_slot,item_serial,"
            + "updated_at) VALUES (?,0,1,?,1000)",
        charId,
        serialBase);
    exec(
        conn,
        "INSERT INTO p19_pet_inventory_link(pet_serial,character_id,created_at) VALUES (?,?,1000)",
        serialBase + 100L,
        charId);
  }

  private static void exec(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void seedMinimalAssets(Database db, long charId, long serialBase)
      throws SQLException {
    try (Connection conn = db.open()) {
      long inv1 = insertInventoryRow(conn, charId, 0, serialBase, "SWORD_MIN", 1);
      insertInventoryRow(conn, charId, 1, serialBase + 1L, "RING_MIN", 0);
      insertEquipment(conn, charId, "WEAPON", 9002, inv1);
    }
  }

  private static long insertInventoryRow(
      Connection conn, long charId, int slotIndex, long serial, String itemId, int equipped)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_id,equipped) VALUES (?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, charId);
      ps.setInt(2, InventoryDao.SLOT_KEY_BASE + slotIndex);
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, equipped);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        require(keys.next(), "failed to read generated inventory id");
        return keys.getLong(1);
      }
    }
  }

  private static void insertInstanceStatus(
      Connection conn, long instanceId, String statusKey, double value) throws SQLException {
    String sql =
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
            + "VALUES (?,'STATUS',?,?,'test')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setString(2, statusKey);
      ps.setDouble(3, value);
      ps.executeUpdate();
    }
  }

  private static void insertEquipment(
      Connection conn, long charId, String slot, int equipId, long instanceId) throws SQLException {
    String sql =
        "INSERT INTO character_equipment(character_id,slot,equip_id,source,instance_id) "
            + "VALUES (?,?,?,'test',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, slot);
      ps.setInt(3, equipId);
      ps.setLong(4, instanceId);
      ps.executeUpdate();
    }
  }

  private static void insertDye(Connection conn, long instanceId, int channel, int color)
      throws SQLException {
    String sql = "INSERT INTO p3_dye(instance,channel,color) VALUES (?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, channel);
      ps.setInt(3, color);
      ps.executeUpdate();
    }
  }

  private static void insertImprinting(
      Connection conn, long charId, int slotType, String id, int grade, long instanceId)
      throws SQLException {
    String sql =
        "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,"
            + "imprinting_grade,instance_id) VALUES (?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, slotType);
      ps.setString(3, id);
      ps.setInt(4, grade);
      ps.setLong(5, instanceId);
      ps.executeUpdate();
    }
  }

  private static void markExpired(Database db, long charId, String deleteAt) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static void assertAssetCounts(
      Database db,
      long charId,
      SeededAssets assets,
      int inv,
      int status,
      int equip,
      int dye,
      int imprinting,
      int ancillaryEach,
      String label)
      throws SQLException {
    require(countByChar(db, "character_inventory", charId) == inv, label + " inventory mismatch");
    require(
        countByInstances(db, "equipment_instance_status", "instance_id", assets) == status,
        label + " status mismatch");
    require(countByChar(db, "character_equipment", charId) == equip, label + " equipment mismatch");
    require(countByInstances(db, "p3_dye", "instance", assets) == dye, label + " p3_dye mismatch");
    require(
        countByChar(db, "p8_imprinting_slot", charId) == imprinting,
        label + " imprinting mismatch");
    for (String table : ANCILLARY_TABLES) {
      int actual = countByChar(db, table, charId);
      require(
          actual == ancillaryEach,
          label + " " + table + " mismatch: expected " + ancillaryEach + ", got " + actual);
    }
  }

  private static void assertSiblingPayloadIntact(
      Database db, long charId, SeededAssets assets, int expectedDyeColor, String expectedImprint)
      throws SQLException {
    try (Connection conn = db.open()) {
      int dyeColor =
          queryInt(
              conn,
              "SELECT color FROM p3_dye WHERE instance = ? AND channel = 0",
              assets.firstInvId());
      require(dyeColor == expectedDyeColor, "sibling p3_dye color mutated: " + dyeColor);
      String imprint =
          queryString(
              conn,
              "SELECT imprinting_id FROM p8_imprinting_slot WHERE character_id = ? AND slot_type=1",
              charId);
      require(expectedImprint.equals(imprint), "sibling imprinting mutated: " + imprint);
      String givenName =
          queryString(
              conn,
              "SELECT given_name FROM p12_equipment_given_name WHERE character_id = ?",
              charId);
      require(
          ("NAME_" + expectedImprint).equals(givenName),
          "sibling given_name mutated: " + givenName);
      String enchantId =
          queryString(
              conn,
              "SELECT enchant_id FROM character_item_enchants WHERE character_id = ?",
              charId);
      require(
          ("ENC_" + expectedImprint).equals(enchantId),
          "sibling enchant_id mutated: " + enchantId);
    }
  }

  private static int countByChar(Database db, String table, long charId) throws SQLException {
    try (Connection conn = db.open()) {
      return queryInt(conn, "SELECT COUNT(*) FROM " + table + " WHERE character_id = ?", charId);
    }
  }

  private static int countByInstances(
      Database db, String table, String column, SeededAssets assets) throws SQLException {
    String sql = "SELECT COUNT(*) FROM " + table + " WHERE " + column + " IN (?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, assets.firstInvId());
      ps.setLong(2, assets.secondInvId());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryInt(Connection conn, String sql, long param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static String queryString(Connection conn, String sql, long param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void requireForeignKeysEnabled(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA foreign_keys")) {
      require(rs.next() && rs.getInt(1) == 1, "PRAGMA foreign_keys must be ON");
    }
  }

  private static void assertThrowsIllegalArgument(SqlAction action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(label + " must throw IllegalArgumentException");
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private record SeededAssets(long firstInvId, long secondInvId) {}

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }
}
