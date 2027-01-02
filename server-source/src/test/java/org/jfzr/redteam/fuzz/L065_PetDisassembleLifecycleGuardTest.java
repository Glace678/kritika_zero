// 【模块职责】实弹验证 L065_PetDisassembleLifecycleGuard 的召唤/远征拦截、空闲宠物生命周期清理、旧库兼容与未接线基线 PROBE 3 缺陷对照。
// 【上游入口与下游输出】创建隔离临时 SQLite 库，直接驱动 L065_PetDisassembleLifecycleGuard 与基线 DisassembleService.executePet。
// 【线程模型与不变量】单进程独占临时库，所有写入均在真实 SQLite 事务内执行并逐项断言表行数与回滚不变式。
// 【安全修改指南】次日接线合并后可将 verifyNegativeBaselineProbe3 中对未接线 executePet 的缺陷断言切换为验证拦截闭环。
package org.jfzr.redteam.fuzz;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L065_PetDisassembleLifecycleGuard;

public final class L065_PetDisassembleLifecycleGuardTest {
  private static final long OWNER = 1L;
  private static final String PET_ID = "CN_PET_Nor_WarriorBaby_01_Bind";
  private static final String OTHER_PET_ID = "CN_PET_Nor_MageBaby_01_Bind";
  private static final String PET_COIN = "Token_PetCoin_01_ACBind";

  private L065_PetDisassembleLifecycleGuardTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p14.nativePetDisassembly", "true");
    Path resource = resolveResourceRoot(args);
    Path tempDir = Files.createTempDirectory("jfzr-l065-pet-guard-");
    Path testResource = prepareTestResource(resource, tempDir.resolve("resource"));

    verifyInvalidArguments(tempDir.resolve("invalid-args.db"));
    verifyScenarioASummonedPetBlocked(tempDir.resolve("scenario-a.db"));
    verifyScenarioBExpeditionPetBlocked(tempDir.resolve("scenario-b.db"));
    verifyScenarioCIdlePetFullCleanup(tempDir.resolve("scenario-c.db"));
    verifyScenarioDLegacyMinimalSchemaCompat(tempDir.resolve("scenario-d.db"));
    verifyNegativeBaselineProbe3(tempDir.resolve("probe3-baseline.db"), testResource);

    System.out.println(
        "PASS L065_PetDisassembleLifecycleGuardTest scenarios=A,B,C,D,probe3 all green");
  }

  private static void verifyInvalidArguments(Path dbFile) throws Exception {
    expectIllegalArgument(
        () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
            null, OWNER, 100L, PET_ID),
        "Database connection is required");
    expectIllegalArgument(
        () -> L065_PetDisassembleLifecycleGuard.resolvePetSerialInTx(null, OWNER, 1L),
        "Database connection is required");
    expectIllegalArgument(
        () -> L065_PetDisassembleLifecycleGuard.cleanupPetLifecycleInTx(null, OWNER, 100L),
        "Database connection is required");

    try (Database db = new Database(dbFile.toString(), soloBalance());
        Connection conn = db.open()) {
      expectIllegalArgument(
          () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
              conn, 0L, 100L, PET_ID),
          "Invalid owner id");
      expectIllegalArgument(
          () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
              conn, OWNER, 0L, PET_ID),
          "Invalid pet serial");
      expectIllegalArgument(
          () -> L065_PetDisassembleLifecycleGuard.resolvePetSerialInTx(conn, -1L, 1L),
          "Invalid owner id");
      expectIllegalArgument(
          () -> L065_PetDisassembleLifecycleGuard.resolvePetSerialInTx(conn, OWNER, 0L),
          "Invalid inventory row id");
      expectIllegalArgument(
          () -> L065_PetDisassembleLifecycleGuard.cleanupPetLifecycleInTx(conn, 0L, 100L),
          "Invalid owner id");
      expectIllegalArgument(
          () -> L065_PetDisassembleLifecycleGuard.cleanupPetLifecycleInTx(conn, OWNER, -5L),
          "Invalid pet serial");
    }
    System.out.println("PASS invalid-argument validation");
  }

  private static void verifyScenarioASummonedPetBlocked(Path dbFile) throws Exception {
    long petSerial = 9001001L;
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        PetAndServantLifecycleService.ensureSchemaInTx(conn);
        insertPetLifecycleRows(conn, OWNER, petSerial, PET_ID, 1, true);
        tx.commit();
      }

      expectIllegalArgument(
          () -> {
            try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
              L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
                  conn, OWNER, petSerial, PET_ID);
              tx.commit();
            }
          },
          "Cannot disassemble a summoned pet");

      try (Connection conn = db.open()) {
        require(
            count(conn, "SELECT count(*) FROM p19_pet_instance WHERE pet_serial=? AND summoned=1",
                petSerial) == 1,
            "summoned pet instance must remain untouched after rejection");
        require(
            count(conn, "SELECT count(*) FROM p19_pet_transform_state WHERE pet_serial=?",
                petSerial) == 1,
            "summoned pet transform state must remain untouched");
        require(
            count(conn, "SELECT count(*) FROM p19_pet_inventory_link WHERE pet_serial=?",
                petSerial) == 1,
            "summoned pet inventory link must remain untouched");
      }
    }
    System.out.println("PASS Scenario A: summoned pet blocked with zero mutation");
  }

  private static void verifyScenarioBExpeditionPetBlocked(Path dbFile) throws Exception {
    // Variant B1: p9_explore_pet_binding(owner, pet_id, pet_serial, state) matched by pet_serial
    long serialB1 = 9002001L;
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
        PetAndServantLifecycleService.ensureSchemaInTx(conn);
        insertPetLifecycleRows(conn, OWNER, serialB1, PET_ID, 0, false);
        st.execute("""
            CREATE TABLE p9_explore_pet_binding(
              owner INTEGER NOT NULL,
              pet_id TEXT NOT NULL,
              pet_serial INTEGER NOT NULL DEFAULT 0,
              state TEXT NOT NULL DEFAULT 'ACTIVE'
            )
            """);
        st.execute("INSERT INTO p9_explore_pet_binding VALUES(1, '" + PET_ID + "', " + serialB1 + ", 'ACTIVE')");
        tx.commit();
      }

      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        expectIllegalArgument(
            () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
                conn, OWNER, serialB1, PET_ID),
            "Cannot disassemble a pet on expedition");
        // Even with null petId, p19_pet_instance lookup + pet_serial still blocks.
        expectIllegalArgument(
            () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
                conn, OWNER, serialB1, null),
            "Cannot disassemble a pet on expedition");
        tx.commit();
      }

      // Variant B2: no p19_pet_instance row, matched by (owner, pet_id) with pet_serial=0
      long serialB2 = 9002002L;
      try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
        st.execute("DELETE FROM p9_explore_pet_binding");
        st.execute("INSERT INTO p9_explore_pet_binding VALUES(1, '" + OTHER_PET_ID + "', 0, 'ACTIVE')");
        tx.commit();
      }
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        expectIllegalArgument(
            () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
                conn, OWNER, serialB2, OTHER_PET_ID),
            "Cannot disassemble a pet on expedition");
        tx.commit();
      }

      // Variant B5: COMPLETED state should not falsely block an idle pet
      try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
        st.execute("UPDATE p9_explore_pet_binding SET state='COMPLETED'");
        tx.commit();
      }
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
            conn, OWNER, serialB2, OTHER_PET_ID);
        tx.commit();
      }
    }

    // Variant B3: owner_character_id + pet_id schema without p19_pet_instance table
    Path dbB3 = dbFile.getParent().resolve("scenario-b3-owner-char-id.db");
    try (Database db = new Database(dbB3.toString(), soloBalance())) {
      try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE p9_explore_pet_binding(
              owner_character_id INTEGER NOT NULL,
              pet_id TEXT NOT NULL,
              pet_serial INTEGER NOT NULL DEFAULT 0,
              state TEXT NOT NULL DEFAULT 'ACTIVE'
            )
            """);
        st.execute("INSERT INTO p9_explore_pet_binding VALUES(1, '" + PET_ID + "', 0, 'ACTIVE')");
        tx.commit();
      }
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        expectIllegalArgument(
            () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
                conn, OWNER, 9002003L, PET_ID),
            "Cannot disassemble a pet on expedition");
        tx.commit();
      }
    }

    // Variant B4: character_id + pet_id schema without state column or p19_pet_instance table
    Path dbB4 = dbFile.getParent().resolve("scenario-b4-character-id.db");
    try (Database db = new Database(dbB4.toString(), soloBalance())) {
      try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE p9_explore_pet_binding(
              character_id INTEGER NOT NULL,
              pet_id TEXT NOT NULL,
              pet_serial INTEGER NOT NULL DEFAULT 0
            )
            """);
        st.execute("INSERT INTO p9_explore_pet_binding VALUES(1, '" + PET_ID + "', 0)");
        tx.commit();
      }
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        expectIllegalArgument(
            () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
                conn, OWNER, 9002004L, PET_ID),
            "Cannot disassemble a pet on expedition");
        tx.commit();
      }
    }

    System.out.println("PASS Scenario B: expedition-bound pet blocked across schema variants");
  }

  private static void verifyScenarioCIdlePetFullCleanup(Path dbFile) throws Exception {
    long hi = 7L;
    long lo = 0x80000123L;
    long targetSerial = (hi << 32) | (lo & 0xFFFFFFFFL);
    long siblingSerial = 9003999L;

    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
        PetAndServantLifecycleService.ensureSchemaInTx(conn);
        st.execute("""
            CREATE TABLE character_inventory(
              id INTEGER PRIMARY KEY,
              character_id INTEGER NOT NULL,
              item_serial INTEGER NOT NULL,
              item_serial_hi INTEGER DEFAULT 0
            )
            """);
        st.execute(
            "INSERT INTO character_inventory(id,character_id,item_serial,item_serial_hi) VALUES(501,1,"
                + (int) lo
                + ","
                + hi
                + ")");
        st.execute("""
            CREATE TABLE p9_explore_pet_binding(
              owner INTEGER NOT NULL,
              pet_id TEXT NOT NULL,
              pet_serial INTEGER NOT NULL DEFAULT 0,
              state TEXT NOT NULL DEFAULT 'ACTIVE'
            )
            """);
        // Sibling pet is on expedition; target pet is idle.
        st.execute(
            "INSERT INTO p9_explore_pet_binding VALUES(1, '" + OTHER_PET_ID + "', " + siblingSerial + ", 'ACTIVE')");

        insertPetLifecycleRows(conn, OWNER, targetSerial, PET_ID, 0, true);
        insertPetLifecycleRows(conn, OWNER, siblingSerial, OTHER_PET_ID, 0, false);
        tx.commit();
      }

      boolean cleaned;
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        long resolved = L065_PetDisassembleLifecycleGuard.resolvePetSerialInTx(conn, OWNER, 501L);
        require(
            resolved == targetSerial,
            "expected 64-bit resolved petSerial=" + targetSerial + " got=" + resolved);
        L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
            conn, OWNER, resolved, PET_ID);
        cleaned = L065_PetDisassembleLifecycleGuard.cleanupPetLifecycleInTx(conn, OWNER, resolved);
        tx.commit();
      }
      require(cleaned, "cleanupPetLifecycleInTx should return true when p19_pet_instance row deleted");

      try (Connection conn = db.open()) {
        require(count(conn, "SELECT count(*) FROM p19_pet_instance WHERE pet_serial=?", targetSerial) == 0,
            "target p19_pet_instance should be deleted");
        require(count(conn, "SELECT count(*) FROM p19_pet_transform_state WHERE pet_serial=?", targetSerial) == 0,
            "target p19_pet_transform_state should be deleted");
        require(count(conn, "SELECT count(*) FROM p19_pet_inventory_link WHERE pet_serial=?", targetSerial) == 0,
            "target p19_pet_inventory_link should be deleted");
        require(
            count(conn, "SELECT riding FROM p19_servant_ride_state WHERE character_id=? AND servant_serial=?",
                OWNER, targetSerial) == 0,
            "target p19_servant_ride_state.riding should be reset to 0");

        // Sibling pet and expedition binding must remain completely intact.
        require(count(conn, "SELECT count(*) FROM p19_pet_instance WHERE pet_serial=?", siblingSerial) == 1,
            "sibling p19_pet_instance must remain intact");
        require(count(conn, "SELECT count(*) FROM p19_pet_transform_state WHERE pet_serial=?", siblingSerial) == 1,
            "sibling p19_pet_transform_state must remain intact");
        require(count(conn, "SELECT count(*) FROM p19_pet_inventory_link WHERE pet_serial=?", siblingSerial) == 1,
            "sibling p19_pet_inventory_link must remain intact");
        require(count(conn, "SELECT count(*) FROM p9_explore_pet_binding WHERE pet_serial=?", siblingSerial) == 1,
            "p9_explore_pet_binding must never be deleted by cleanupPetLifecycleInTx");
      }
    }
    System.out.println("PASS Scenario C: idle pet lifecycle cleaned and sibling/expedition preserved");
  }

  private static void verifyScenarioDLegacyMinimalSchemaCompat(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
        // Legacy character_inventory without item_serial_hi, and no p19_* or p9_* tables at all.
        st.execute("""
            CREATE TABLE character_inventory(
              id INTEGER PRIMARY KEY,
              character_id INTEGER NOT NULL,
              item_serial INTEGER NOT NULL
            )
            """);
        st.execute("INSERT INTO character_inventory(id,character_id,item_serial) VALUES(701,1,424242)");
        tx.commit();
      }

      boolean cleaned;
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        long serial = L065_PetDisassembleLifecycleGuard.resolvePetSerialInTx(conn, OWNER, 701L);
        require(serial == 424242L, "legacy resolvePetSerialInTx should return item_serial");
        long missing = L065_PetDisassembleLifecycleGuard.resolvePetSerialInTx(conn, OWNER, 999L);
        require(missing == 0L, "missing inventory row should resolve to 0");
        L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
            conn, OWNER, serial, PET_ID);
        cleaned = L065_PetDisassembleLifecycleGuard.cleanupPetLifecycleInTx(conn, OWNER, serial);
        tx.commit();
      }
      require(!cleaned, "cleanupPetLifecycleInTx should safely return false on legacy schema without p19_*");
    }
    System.out.println("PASS Scenario D: legacy/minimal schema compatibility without SQLException");
  }

  private static void verifyNegativeBaselineProbe3(Path dbFile, Path resource) throws Exception {
    long petSerial = 100001L;
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedProbe3Database(db, resource, petSerial);

      // Guard blocks the summoned & expedition-bound pet before disassembly.
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        expectIllegalArgument(
            () -> L065_PetDisassembleLifecycleGuard.assertPetNotSummonedOrExpeditionInTx(
                conn, OWNER, petSerial, PET_ID),
            "Cannot disassemble a summoned pet");
        tx.commit();
      }

      // Unwired baseline DisassembleService.executePet still exhibits PROBE 3 defect.
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      DisassembleService.Result baselineResult =
          invokeExecutePet(service, OWNER, List.of(new DisassembleService.Slot(6, 0)));
      require(baselineResult.removed().size() == 1, "baseline executePet should remove pet slot");

      try (Connection conn = db.open()) {
        require(count(conn, "SELECT count(*) FROM character_inventory WHERE item_id=?", PET_ID) == 0,
            "baseline executePet deletes pet inventory row");
        require(
            count(conn, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?",
                PET_COIN) == 2,
            "baseline executePet grants Token_PetCoin_01_ACBind x2");
        require(
            count(conn, "SELECT count(*) FROM p19_pet_instance WHERE pet_serial=? AND summoned=1",
                petSerial) == 1,
            "baseline leaves orphan p19_pet_instance(summoned=1)");
        require(count(conn, "SELECT count(*) FROM p19_pet_transform_state WHERE pet_serial=?", petSerial) == 1,
            "baseline leaves orphan p19_pet_transform_state");
        require(count(conn, "SELECT count(*) FROM p19_pet_inventory_link WHERE pet_serial=?", petSerial) == 1,
            "baseline leaves orphan p19_pet_inventory_link");
        require(count(conn, "SELECT count(*) FROM p9_explore_pet_binding WHERE pet_serial=?", petSerial) == 1,
            "baseline leaves orphan p9_explore_pet_binding");
      }
    }
    System.out.println("PASS Negative Baseline PROBE 3 reproduced and contrasted with guard block");
  }

  private static void seedProbe3Database(Database db, Path resource, long petSerial) throws Exception {
    try (Connection conn = db.open(); var tx = new WriteTxn(conn); Statement sql = conn.createStatement()) {
      PetAndServantLifecycleService.ensureSchemaInTx(conn);
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT, password_hash TEXT)");
      sql.execute("""
          CREATE TABLE game_character(
            id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER,
            name TEXT, class_id INTEGER, level INTEGER, gold INTEGER
          )
          """);
      sql.execute("""
          CREATE TABLE character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,
            expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0
          )
          """);
      sql.execute("CREATE TABLE character_equipment(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER)");
      sql.execute("CREATE TABLE p3_worn(instance INTEGER PRIMARY KEY REFERENCES character_inventory(id))");
      sql.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      sql.execute("CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      sql.execute("""
          CREATE TABLE ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT
          )
          """);
      sql.execute("CREATE TABLE ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      sql.execute("CREATE TABLE DisassemblyOutput(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, ItemId TEXT, QuantityRange TEXT)");
      sql.execute("CREATE TABLE p9_explore_pet_binding(owner INTEGER NOT NULL, pet_id TEXT NOT NULL, pet_serial INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'ACTIVE')");

      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'probe3-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(1,1,0,'Probe3Hero',0,75,500000)");
      sql.execute("INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES('EQUIPMENT_TAB',0,'ROLE'),('PET_TAB',6,'PET'),('PET_MATERIAL_TAB',8,'PET')");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (2,'CN_PET_Nor_WarriorBaby_01_Bind',1,'RARE','PET_TAB','PET','true',1,0,100.0,'Item/CN_Pet.xml',NULL,NULL),
            (3,'Token_PetCoin_01_ACBind',1,'LOW','PET_MATERIAL_TAB','','false',999,0,100.0,'Item/CN_Material.xml',NULL,NULL)
          """);
      String src = invokeDisassemblySource(new SalvageFormulas(resource));
      sql.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'PetCoin_Base','" + src + "')");
      sql.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + PET_COIN + "','(2,2)')");
      sql.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
              + "VALUES(1,1,0,0," + petSerial + ",0,'" + PET_ID + "',2,'RARE',100.0,1,0,0,'',6)");
      insertPetLifecycleRows(conn, OWNER, petSerial, PET_ID, 1, false);
      sql.execute("INSERT INTO p9_explore_pet_binding VALUES(1,'" + PET_ID + "'," + petSerial + ",'ACTIVE')");
      tx.commit();
    }
  }

  private static void insertPetLifecycleRows(
      Connection conn, long owner, long petSerial, String petId, int summoned, boolean riding)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p19_pet_instance(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,"
                + "evolve_stage,summoned,shape_id,updated_at) VALUES(?,?,?,1,0,100,100,0,?,'',1000)")) {
      ps.setLong(1, petSerial);
      ps.setLong(2, owner);
      ps.setString(3, petId);
      ps.setInt(4, summoned);
      ps.executeUpdate();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p19_pet_transform_state(pet_serial,base_shape_id,talent_data,status_percentage,updated_at) "
                + "VALUES(?,'','',100,1000)")) {
      ps.setLong(1, petSerial);
      ps.executeUpdate();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p19_pet_inventory_link(pet_serial,character_id,created_at) VALUES(?,?,1000)")) {
      ps.setLong(1, petSerial);
      ps.setLong(2, owner);
      ps.executeUpdate();
    }
    if (riding) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR REPLACE INTO p19_servant_ride_state(character_id,servant_id,servant_serial,riding,updated_at) "
                  + "VALUES(?,?,?,1,1000)")) {
        ps.setLong(1, owner);
        ps.setString(2, petId);
        ps.setLong(3, petSerial);
        ps.executeUpdate();
      }
    }
  }

  private static String invokeDisassemblySource(SalvageFormulas formulas) throws Exception {
    Method method = SalvageFormulas.class.getDeclaredMethod("disassemblySource");
    method.setAccessible(true);
    return (String) method.invoke(formulas);
  }

  private static DisassembleService.Result invokeExecutePet(
      DisassembleService service, long owner, List<DisassembleService.Slot> slots) throws Exception {
    Method method = DisassembleService.class.getDeclaredMethod("executePet", long.class, List.class);
    method.setAccessible(true);
    try {
      return (DisassembleService.Result) method.invoke(service, owner, slots);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      throw new RuntimeException(cause);
    }
  }

  private static Path resolveResourceRoot(String[] args) {
    if (args.length > 0) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    Path direct = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(direct)) {
      return direct;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static Path prepareTestResource(Path source, Path target) throws Exception {
    Path formulaDst = target.resolve("Common/Script/Formula");
    Path dbDst = target.resolve("Common/Database");
    Files.createDirectories(formulaDst);
    Files.createDirectories(dbDst);
    for (String script : List.of(
        "PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "GetDisassembleOutputId.lua")) {
      Files.copy(source.resolve("Common/Script/Formula").resolve(script), formulaDst.resolve(script));
    }
    Files.copy(source.resolve("Common/Database/DBList.xml"), dbDst.resolve("DBList.xml"));
    Files.writeString(dbDst.resolve("ItemDisassemblyInfo_CN.xml"), "<ItemDisassemblyInfo/>\n");
    return target;
  }

  private static SoloBalance soloBalance() {
    var props = new Properties();
    props.setProperty("solo.enabled", "true");
    return SoloBalance.from(props);
  }

  private static long count(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "expected scalar result for: " + sql);
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String expectedMessage)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(
          expectedMessage.equals(expected.getMessage()),
          "expected '" + expectedMessage + "' but got '" + expected.getMessage() + "'");
      return;
    }
    throw new AssertionError("expected IllegalArgumentException: " + expectedMessage);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
