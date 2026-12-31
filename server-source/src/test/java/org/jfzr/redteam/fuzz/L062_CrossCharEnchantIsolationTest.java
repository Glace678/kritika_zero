/* 【模块职责】实弹复现与回归验证 L062 跨角色附魔泄露防线及邮件预览耐久/强化参数位对齐。
 * 【上游入口与下游输出】独立运行于临时 SQLite 数据库，覆盖 NativeItemCodec、EnchantService 与 L062_CrossCharEnchantIsolationGuard。
 * 【线程模型与不变量】每次运行使用独立临时库并在 finally 中清理与复位 EnchantService 默认库；断言零跨角色泄露、仓库自有附魔保留及邮件字段不错位。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L062 守卫或附魔线协议编码后独立编译并运行本套件。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.redteam.guards.L062_CrossCharEnchantIsolationGuard;

public final class L062_CrossCharEnchantIsolationTest {
  private static final long CHAR_A = 100L;
  private static final long CHAR_B = 200L;
  private static final long COLLIDING_ID = 1L;
  private static final long NO_LOCK =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long NEVER =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(9999, 12, 31, 0, 0));
  private static int assertions;

  private L062_CrossCharEnchantIsolationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l062-enchant-isolation-");
    Path dbPath = tempDir.resolve("l062_test.db");
    try (Database db = new Database(dbPath.toString())) {
      seedSchemaAndCollisionData(db);
      EnchantService.installDefaultDatabase(db);
      try {
        testBaselineVuln4CrossCharLeakRepro();
        testRequireScopedOwnerFailClosed();
        testBankGuardBlocksCrossCharLeak(db);
        testBankGuardPreservesOwnExtAttrEnchants(db);
        testMailPreviewGuardBlocksLeakAndAlignsFields();
        testScopedSerialQueryIsolation();
        testRandomizedCrossCharCollisionFuzz(db);
      } finally {
        EnchantService.clearDefaultDatabase();
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("L062_CROSS_CHAR_ENCHANT_ISOLATION_PASS assertions=" + assertions);
  }

  private static void seedSchemaAndCollisionData(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + "item_id TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE character_item_enchants ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "inventory_id INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,"
            + "enchant_id TEXT NOT NULL,"
            + "scroll_item_id TEXT NOT NULL,"
            + "grade TEXT NOT NULL DEFAULT '',"
            + "stat_key TEXT NOT NULL DEFAULT '',"
            + "increase_type TEXT NOT NULL DEFAULT 'PLUS',"
            + "stat_value REAL NOT NULL DEFAULT 0.0,"
            + "relative_rate REAL NOT NULL DEFAULT 0.0,"
            + "market_product_id INTEGER NOT NULL DEFAULT 0,"
            + "applied_at INTEGER NOT NULL,"
            + "UNIQUE(inventory_id, slot_index))");
    exec(
        db,
        "CREATE TABLE p8_bank_item_ext_attr ("
            + "bank_item_id INTEGER NOT NULL,"
            + "attr_table TEXT NOT NULL,"
            + "row_seq INTEGER NOT NULL,"
            + "payload_json TEXT NOT NULL,"
            + "PRIMARY KEY (bank_item_id, attr_table, row_seq))");

    // Character B (id=200) owns inventory row 5001 with item_serial=1 and a live enchant.
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,item_serial,item_serial_hi,item_id) "
            + "VALUES(5001,200,1,0,'Weapon_CharB_Secret')");
    exec(
        db,
        "INSERT INTO character_item_enchants("
            + "character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,"
            + "stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
            + "VALUES(200,5001,0,'Enchant_CharB_Secret_ATK','Scroll_B','LEGEND',"
            + "'AttackPower','ADD',999.0,0.0,0,1700000000)");
  }

  private static void testBaselineVuln4CrossCharLeakRepro() {
    // Confirm the legacy 9-arg NativeItemCodec.basic reproduces VULN-4 cross-char leak.
    Map<String, Object> legacyMap =
        NativeItemCodec.basic(
            ItemHash.of("Sword_CharA_Bank"),
            COLLIDING_ID,
            1,
            "RARE",
            80.0f,
            80.0f,
            Map.of(),
            NO_LOCK,
            NEVER);
    NativeWireCodec.Decoded decoded = NativeItemCodec.decode(NativeItemCodec.encode(legacyMap));
    List<?> leakedEnchants = (List<?>) decoded.values().get("Enchants");
    check(
        leakedEnchants.size() == 1,
        "Baseline 9-arg NativeItemCodec.basic must reproduce VULN-4 leak of Char B's enchant");
  }

  private static void testRequireScopedOwnerFailClosed() {
    expectIllegalArg(() -> L062_CrossCharEnchantIsolationGuard.requireScopedOwner(0L), "owner=0");
    expectIllegalArg(() -> L062_CrossCharEnchantIsolationGuard.requireScopedOwner(-5L), "owner=-5");
    check(
        L062_CrossCharEnchantIsolationGuard.requireScopedOwner(CHAR_A) == CHAR_A,
        "Valid positive characterId must pass requireScopedOwner");

    BankService.BankItem sampleBank =
        new BankService.BankItem(COLLIDING_ID, 0, 0, 10L, "Sword_CharA_Bank", 1, 12, "RARE", 85.0, "");
    expectIllegalArg(
        () -> L062_CrossCharEnchantIsolationGuard.encodeScopedBankItem(0L, sampleBank),
        "bank encode with owner=0");

    MailService.AttachmentItem sampleMail =
        new MailService.AttachmentItem(COLLIDING_ID, "Sword_Mail_Att", 1, "EPIC", 15, 0, 2);
    expectIllegalArg(
        () -> L062_CrossCharEnchantIsolationGuard.encodeScopedMailPreview(-1L, sampleMail, ""),
        "mail encode with owner=-1");
  }

  private static void testBankGuardBlocksCrossCharLeak(Database db) {
    BankService.BankItem charABankItem =
        new BankService.BankItem(COLLIDING_ID, 0, 0, 10L, "Sword_CharA_Bank", 1, 11, "RARE", 77.5, "");

    byte[] wireNoDb = L062_CrossCharEnchantIsolationGuard.encodeScopedBankItem(CHAR_A, charABankItem);
    assertCleanBankWire(wireNoDb, 11L, 77.5f);

    byte[] wireWithDb =
        L062_CrossCharEnchantIsolationGuard.encodeScopedBankItem(CHAR_A, charABankItem, db);
    assertCleanBankWire(wireWithDb, 11L, 77.5f);

    byte[] wireIsolated = L062_CrossCharEnchantIsolationGuard.encodeIsolatedBankItem(charABankItem);
    assertCleanBankWire(wireIsolated, 11L, 77.5f);

    // Null bank slot must still encode empty item cleanly.
    byte[] emptyWire = L062_CrossCharEnchantIsolationGuard.encodeScopedBankItem(CHAR_A, null, db);
    NativeWireCodec.Decoded emptyDecoded = NativeItemCodec.decode(emptyWire);
    check(
        Long.valueOf(0L).equals(emptyDecoded.values().get("ItemHash")),
        "Null bank item must encode ItemHash=0");
  }

  private static void testBankGuardPreservesOwnExtAttrEnchants(Database db) throws Exception {
    // Store a legitimate own enchant for Char A's bank_item_id=1 in p8_bank_item_ext_attr.
    insertBankExtEnchant(
        db,
        COLLIDING_ID,
        0,
        "[0,\"Enchant_CharA_Bank_Own\",\"Scroll_A\",\"RARE\",\"CriticalRating\",\"ADD\",42.5,0.0,0,1700000001]");

    BankService.BankItem charABankItem =
        new BankService.BankItem(COLLIDING_ID, 0, 0, 10L, "Sword_CharA_Bank", 1, 9, "RARE", 90.0, "");
    byte[] wire = L062_CrossCharEnchantIsolationGuard.encodeScopedBankItem(CHAR_A, charABankItem, db);
    NativeWireCodec.Decoded decoded = NativeItemCodec.decode(wire);
    List<?> enchants = (List<?>) decoded.values().get("Enchants");
    check(enchants.size() == 1, "Bank item with own ext_attr enchant must decode 1 enchant");

    @SuppressWarnings("unchecked")
    Map<String, Object> entry = (Map<String, Object>) enchants.get(0);
    @SuppressWarnings("unchecked")
    Map<String, Object> enchantData = (Map<String, Object>) entry.get("Value");
    check(
        "Enchant_CharA_Bank_Own".equals(enchantData.get("Id")),
        "Bank item must decode its own p8_bank_item_ext_attr enchant, not Char B's: "
            + enchantData.get("Id"));
    check(
        !"Enchant_CharB_Secret_ATK".equals(enchantData.get("Id")),
        "Char B enchant must never appear in Char A bank wire");

    // Clean up ext attr row so subsequent tests see empty ext attrs for bank_item_id=1.
    exec(db, "DELETE FROM p8_bank_item_ext_attr WHERE bank_item_id=" + COLLIDING_ID);
  }

  private static void testMailPreviewGuardBlocksLeakAndAlignsFields() {
    MailService.AttachmentItem att =
        new MailService.AttachmentItem(COLLIDING_ID, "Sword_Mail_Preview", 3, "EPIC", 15, 0, 4);
    byte[] wire =
        L062_CrossCharEnchantIsolationGuard.encodeScopedMailPreview(
            CHAR_A, att, 64.5f, 100.0f, "BIND_ON_PICKUP", List.of());
    NativeWireCodec.Decoded decoded = NativeItemCodec.decode(wire);
    Map<String, Object> v = decoded.values();

    List<?> enchants = (List<?>) v.get("Enchants");
    check(
        enchants.isEmpty(),
        "Mail preview for Char A (itemUid=1) must not leak Char B's enchant: " + enchants);
    check(
        Float.valueOf(64.5f).equals(v.get("Durability")),
        "Mail preview Durability must be 64.5f (not enhanceLevel=15): " + v.get("Durability"));
    check(
        Float.valueOf(100.0f).equals(v.get("MaxDurability")),
        "Mail preview MaxDurability must be 100.0f: " + v.get("MaxDurability"));
    check(
        Long.valueOf(15L).equals(v.get("EnhanceLevel")),
        "Mail preview EnhanceLevel must be 15L (not 0): " + v.get("EnhanceLevel"));
    check(
        Long.valueOf(3L).equals(v.get("StackCount")),
        "Mail preview StackCount must be 3: " + v.get("StackCount"));
    check(
        "BIND_ON_PICKUP".equals(v.get("BindType")),
        "Mail preview BindType must be BIND_ON_PICKUP: " + v.get("BindType"));
    check(
        Long.valueOf(0L).equals(v.get("IsTradable")),
        "Mail preview BIND_ON_PICKUP must force IsTradable=0: " + v.get("IsTradable"));

    // Convenience overload with default 0f durability must still preserve EnhanceLevel=15.
    byte[] defaultDurWire =
        L062_CrossCharEnchantIsolationGuard.encodeScopedMailPreview(CHAR_A, att, "NONE");
    Map<String, Object> dv = NativeItemCodec.decode(defaultDurWire).values();
    check(Float.valueOf(0.0f).equals(dv.get("Durability")), "Default durability must be 0.0f");
    check(Long.valueOf(15L).equals(dv.get("EnhanceLevel")), "EnhanceLevel must stay 15L");
    check(Long.valueOf(1L).equals(dv.get("IsTradable")), "Non-BOP mail item stays tradable");

    // Invalid durability must fail closed.
    expectIllegalArg(
        () ->
            L062_CrossCharEnchantIsolationGuard.encodeScopedMailPreview(
                CHAR_A, att, -1.0f, 100.0f, "", List.of()),
        "negative durability");
    expectIllegalArg(
        () ->
            L062_CrossCharEnchantIsolationGuard.encodeScopedMailPreview(
                CHAR_A, att, Float.NaN, 100.0f, "", List.of()),
        "NaN durability");
  }

  private static void testScopedSerialQueryIsolation() {
    List<Map<String, Object>> charAEnchants =
        L062_CrossCharEnchantIsolationGuard.loadScopedWireEnchantsBySerial(CHAR_A, COLLIDING_ID);
    check(charAEnchants.isEmpty(), "Scoped query for Char A serial=1 must return empty");

    List<Map<String, Object>> charBEnchants =
        L062_CrossCharEnchantIsolationGuard.loadScopedWireEnchantsBySerial(CHAR_B, COLLIDING_ID);
    check(charBEnchants.size() == 1, "Scoped query for Char B serial=1 must return Char B's enchant");

    expectIllegalArg(
        () -> L062_CrossCharEnchantIsolationGuard.loadScopedWireEnchantsBySerial(0L, COLLIDING_ID),
        "scoped serial query with characterId=0");
  }

  private static void testRandomizedCrossCharCollisionFuzz(Database db) throws Exception {
    Random rng = new Random(62_2026L);
    for (int round = 0; round < 50; round++) {
      long victimChar = 1000L + round;
      long attackerChar = 2000L + round;
      long sharedSerial = 10L + round;
      int enhance = rng.nextInt(21);
      float durability = Math.round(rng.nextFloat() * 1000f) / 10.0f;

      long invId = 9000L + round;
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,item_serial,item_serial_hi,item_id) "
              + "VALUES(" + invId + "," + victimChar + "," + sharedSerial + ",0,'Fuzz_Equip')");
      exec(
          db,
          "INSERT INTO character_item_enchants("
              + "character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,"
              + "stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
              + "VALUES(" + victimChar + "," + invId + ",0,'Enchant_Victim_" + round
              + "','Scroll','RARE','AttackPower','ADD',123.0,0.0,0,1700000100)");

      BankService.BankItem bankItem =
          new BankService.BankItem(
              sharedSerial, 0, round % 48, 1L, "Fuzz_Bank", 1, enhance, "RARE", durability, "");
      byte[] bankWire =
          L062_CrossCharEnchantIsolationGuard.encodeScopedBankItem(attackerChar, bankItem, db);
      Map<String, Object> bankDecoded = NativeItemCodec.decode(bankWire).values();
      check(
          ((List<?>) bankDecoded.get("Enchants")).isEmpty(),
          "Fuzz round " + round + " bank wire leaked victim enchant");
      check(
          Long.valueOf((long) enhance).equals(bankDecoded.get("EnhanceLevel")),
          "Fuzz round " + round + " bank EnhanceLevel mismatch");

      MailService.AttachmentItem mailAtt =
          new MailService.AttachmentItem(sharedSerial, "Fuzz_Mail", 1, "EPIC", enhance, 0, 0);
      byte[] mailWire =
          L062_CrossCharEnchantIsolationGuard.encodeScopedMailPreview(
              attackerChar, mailAtt, durability, 100.0f, "", List.of());
      Map<String, Object> mailDecoded = NativeItemCodec.decode(mailWire).values();
      check(
          ((List<?>) mailDecoded.get("Enchants")).isEmpty(),
          "Fuzz round " + round + " mail wire leaked victim enchant");
      check(
          Float.valueOf(durability).equals(mailDecoded.get("Durability")),
          "Fuzz round " + round + " mail Durability mismatch");
      check(
          Long.valueOf((long) enhance).equals(mailDecoded.get("EnhanceLevel")),
          "Fuzz round " + round + " mail EnhanceLevel mismatch");
    }
  }

  private static void assertCleanBankWire(byte[] wire, long expectedEnhance, float expectedDurability) {
    NativeWireCodec.Decoded decoded = NativeItemCodec.decode(wire);
    Map<String, Object> v = decoded.values();
    List<?> enchants = (List<?>) v.get("Enchants");
    check(enchants.isEmpty(), "Scoped bank item must not leak Char B enchant: " + enchants);
    check(Long.valueOf(COLLIDING_ID).equals(v.get("Serial")), "Bank Serial must match bank_item.id");
    check(Long.valueOf(expectedEnhance).equals(v.get("EnhanceLevel")), "Bank EnhanceLevel mismatch");
    check(Float.valueOf(expectedDurability).equals(v.get("Durability")), "Bank Durability mismatch");
  }

  private static void insertBankExtEnchant(Database db, long bankItemId, int rowSeq, String json)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p8_bank_item_ext_attr(bank_item_id,attr_table,row_seq,payload_json) "
                    + "VALUES(?,?,?,?)")) {
      ps.setLong(1, bankItemId);
      ps.setString(2, "character_item_enchants");
      ps.setInt(3, rowSeq);
      ps.setString(4, json);
      ps.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void expectIllegalArg(Runnable action, String label) {
    boolean thrown = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      thrown = true;
    }
    check(thrown, "Expected IllegalArgumentException for " + label);
  }

  private static void check(boolean ok, String msg) {
    assertions++;
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
