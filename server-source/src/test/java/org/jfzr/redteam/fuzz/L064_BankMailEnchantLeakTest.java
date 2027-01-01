/* 【模块职责】复现 [Probe 2] 跨角色序列号碰撞附魔泄露，并回归验证 L064_BankMailEnchantLeakGuard 胶囊隔离与属性保留。
 * 【上游入口与下游输出】独立运行于临时 SQLite 数据库，覆盖 NativeItemCodec 9 参数对照组及 L064_BankMailEnchantLeakGuard 仓库/邮件编码入口。
 * 【线程模型与不变量】单次运行使用独立临时库并在 finally 中复位 EnchantService 默认库与清理临时目录；断言无跨角色泄露、仓库属性完整及邮件字段对齐。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L064 封装胶囊或附魔线协议后独立编译并运行本回归测试。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.redteam.guards.L064_BankMailEnchantLeakGuard;

public final class L064_BankMailEnchantLeakTest {
  private static final long CHAR_ATTACKER = 1L;
  private static final long CHAR_VICTIM = 2L;
  private static final long COLLIDING_SERIAL = 10L;
  private static final String VICTIM_ENCHANT_ID = "Enc_Victim_Secret";
  private static final String OWN_BANK_ENCHANT_ID = "Enc_Char1_Bank_Own";
  private static final long NO_LOCK =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long NEVER =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(9999, 12, 31, 0, 0));
  private static int assertions;

  private L064_BankMailEnchantLeakTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l064-bank-mail-enchant-leak-");
    Path dbPath = tempDir.resolve("l064_probe2.db");
    try (Database db = new Database(dbPath.toString())) {
      seedProbe2Database(db);
      EnchantService.installDefaultDatabase(db);
      try {
        testBaseline9ArgLeaksVictimEnchant();
        testScopedBankItemBlocksLeakAndPreservesPreview(db);
        testScopedBankItemRestoresOwnBankExtEnchant(db);
        testScopedMailPreviewBlocksLeakAndAlignsFields();
        testInvalidOwnerCharacterIdFailsClosed(db);
      } finally {
        EnchantService.clearDefaultDatabase();
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("L064_BANK_MAIL_ENCHANT_LEAK_PASS assertions=" + assertions);
  }

  private static void seedProbe2Database(Database db) throws Exception {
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

    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,item_serial,item_serial_hi,item_id) "
            + "VALUES(2001," + CHAR_VICTIM + "," + COLLIDING_SERIAL + ",0,'Weapon_Victim_Main')");
    exec(
        db,
        "INSERT INTO character_item_enchants("
            + "character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,"
            + "stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
            + "VALUES(" + CHAR_VICTIM + ",2001,0,'" + VICTIM_ENCHANT_ID + "','Scroll_Victim',"
            + "'LEGEND','AttackPower','PLUS',999.0,0.0,0,1700000000)");
  }

  private static void testBaseline9ArgLeaksVictimEnchant() {
    Map<String, Object> leakedBankMap =
        NativeItemCodec.basic(
            ItemHash.of("Sword_Char1_Bank"),
            COLLIDING_SERIAL,
            1,
            "EPIC",
            88.0f,
            88.0f,
            Map.of(),
            NO_LOCK,
            NEVER);
    Map<String, Object> decoded =
        NativeItemCodec.decode(NativeItemCodec.encode(leakedBankMap)).values();
    List<?> enchants = (List<?>) decoded.get("Enchants");
    check(enchants.size() == 1, "对照组 9 参数 NativeItemCodec.basic 必须复现角色 2 附魔泄露");
    check(
        VICTIM_ENCHANT_ID.equals(extractEnchantId(enchants.get(0))),
        "对照组泄露的附魔 ID 必须为 " + VICTIM_ENCHANT_ID);
  }

  private static void testScopedBankItemBlocksLeakAndPreservesPreview(Database db) {
    BankService.BankItem bankItem =
        new BankService.BankItem(
            COLLIDING_SERIAL, 0, 3, 100L, "Sword_Char1_Bank", 1, 14, "EPIC", 92.5, "");
    Map<String, Float> status = new LinkedHashMap<>();
    status.put("AttackPower", 1250.5f);
    status.put("CriticalRate", 18.25f);
    Map<String, Float> enhanceFactors = new LinkedHashMap<>();
    enhanceFactors.put("ZetaFactor", 2.5f);
    enhanceFactors.put("AlphaFactor", 1.25f);

    byte[] wireWithDb =
        L064_BankMailEnchantLeakGuard.encodeScopedBankItem(
            CHAR_ATTACKER, bankItem, status, enhanceFactors, db);
    assertCleanBankWireWithPreview(wireWithDb, 14L, 92.5f);

    byte[] wireNoDb =
        L064_BankMailEnchantLeakGuard.encodeScopedBankItem(
            CHAR_ATTACKER, bankItem, status, enhanceFactors);
    assertCleanBankWireWithPreview(wireNoDb, 14L, 92.5f);

    byte[] emptyWire =
        L064_BankMailEnchantLeakGuard.encodeScopedBankItem(
            CHAR_ATTACKER, null, status, enhanceFactors, db);
    Map<String, Object> emptyDecoded = NativeItemCodec.decode(emptyWire).values();
    check(Long.valueOf(0L).equals(emptyDecoded.get("ItemHash")), "空仓库槽位必须编码 ItemHash=0");
  }

  private static void testScopedBankItemRestoresOwnBankExtEnchant(Database db) throws Exception {
    insertBankExtEnchant(
        db,
        COLLIDING_SERIAL,
        0,
        "[0,\"" + OWN_BANK_ENCHANT_ID
            + "\",\"Scroll_Own\",\"EPIC\",\"CriticalDamage\",\"PLUS\",55.0,0.0,0,1700000005]");
    try {
      BankService.BankItem bankItem =
          new BankService.BankItem(
              COLLIDING_SERIAL, 0, 3, 100L, "Sword_Char1_Bank", 1, 14, "EPIC", 92.5, "");
      Map<String, Float> status = Map.of("AttackPower", 1250.5f);
      Map<String, Float> enhanceFactors = Map.of("AlphaFactor", 1.25f);

      byte[] wire =
          L064_BankMailEnchantLeakGuard.encodeScopedBankItem(
              CHAR_ATTACKER, bankItem, status, enhanceFactors, db);
      Map<String, Object> v = NativeItemCodec.decode(wire).values();
      List<?> enchants = (List<?>) v.get("Enchants");
      check(enchants.size() == 1, "存在本仓库行扩展附魔时应仅还原 1 条自有附魔");
      String enchantId = extractEnchantId(enchants.get(0));
      check(OWN_BANK_ENCHANT_ID.equals(enchantId), "仓库行应还原自身附魔: " + enchantId);
      check(!VICTIM_ENCHANT_ID.equals(enchantId), "不得混入角色 2 附魔: " + enchantId);
      check(Long.valueOf(14L).equals(v.get("EnhanceLevel")), "仓库行 EnhanceLevel 必须保留为 14");
    } finally {
      exec(db, "DELETE FROM p8_bank_item_ext_attr WHERE bank_item_id=" + COLLIDING_SERIAL);
    }
  }

  private static void testScopedMailPreviewBlocksLeakAndAlignsFields() {
    MailService.AttachmentItem att =
        new MailService.AttachmentItem(COLLIDING_SERIAL, "Sword_Mail_Escrow", 2, "LEGEND", 12, 0, 1);

    byte[] bopWire =
        L064_BankMailEnchantLeakGuard.encodeScopedMailPreview(CHAR_ATTACKER, att, "BIND_ON_PICKUP");
    Map<String, Object> bop = NativeItemCodec.decode(bopWire).values();
    List<?> bopEnchants = (List<?>) bop.get("Enchants");
    check(bopEnchants.isEmpty(), "角色 1 邮件预览不得泄露角色 2 附魔: " + bopEnchants);
    check(Float.valueOf(0.0f).equals(bop.get("Durability")), "邮件预览 Durability 必须为 0.0f");
    check(Float.valueOf(0.0f).equals(bop.get("MaxDurability")), "邮件预览 MaxDurability 必须为 0.0f");
    check(Long.valueOf(12L).equals(bop.get("EnhanceLevel")), "邮件预览 EnhanceLevel 必须为 12L");
    check("BIND_ON_PICKUP".equals(bop.get("BindType")), "邮件预览必须保留 BindType=BIND_ON_PICKUP");
    check(Long.valueOf(0L).equals(bop.get("IsTradable")), "BIND_ON_PICKUP 必须写入 IsTradable=0L");

    byte[] tradableWire =
        L064_BankMailEnchantLeakGuard.encodeScopedMailPreview(CHAR_ATTACKER, att, "NONE");
    Map<String, Object> tradable = NativeItemCodec.decode(tradableWire).values();
    check(((List<?>) tradable.get("Enchants")).isEmpty(), "非绑定邮件预览不得泄露角色 2 附魔");
    check(Float.valueOf(0.0f).equals(tradable.get("Durability")), "非绑定邮件 Durability 必须为 0.0f");
    check(Long.valueOf(12L).equals(tradable.get("EnhanceLevel")), "非绑定邮件 EnhanceLevel 必须为 12L");
    check(Long.valueOf(1L).equals(tradable.get("IsTradable")), "非 BOP 邮件必须保持 IsTradable=1L");
  }

  private static void testInvalidOwnerCharacterIdFailsClosed(Database db) {
    BankService.BankItem bankItem =
        new BankService.BankItem(
            COLLIDING_SERIAL, 0, 0, 1L, "Sword_Char1_Bank", 1, 5, "RARE", 50.0, "");
    MailService.AttachmentItem att =
        new MailService.AttachmentItem(COLLIDING_SERIAL, "Sword_Mail_Escrow", 1, "RARE", 12, 0, 1);

    expectIllegalArg(
        () -> L064_BankMailEnchantLeakGuard.encodeScopedBankItem(0L, bankItem, Map.of(), Map.of()),
        "bank no-db owner=0");
    expectIllegalArg(
        () ->
            L064_BankMailEnchantLeakGuard.encodeScopedBankItem(
                -1L, bankItem, Map.of(), Map.of(), db),
        "bank with-db owner=-1");
    expectIllegalArg(
        () -> L064_BankMailEnchantLeakGuard.encodeScopedMailPreview(0L, att, "BIND_ON_PICKUP"),
        "mail owner=0");
    expectIllegalArg(
        () -> L064_BankMailEnchantLeakGuard.encodeScopedMailPreview(-9L, att, "NONE"),
        "mail owner=-9");
  }

  private static void assertCleanBankWireWithPreview(
      byte[] wire, long expectedEnhance, float expectedDurability) {
    Map<String, Object> v = NativeItemCodec.decode(wire).values();
    List<?> enchants = (List<?>) v.get("Enchants");
    check(enchants.isEmpty(), "无扩展附魔时仓库编码必须输出空 Enchants，禁止泄露角色 2 附魔");
    check(Long.valueOf(COLLIDING_SERIAL).equals(v.get("Serial")), "仓库 Serial 必须等于 bank_item.id");
    check(Long.valueOf(expectedEnhance).equals(v.get("EnhanceLevel")), "仓库 EnhanceLevel 必须保留");
    check(Float.valueOf(expectedDurability).equals(v.get("Durability")), "仓库 Durability 必须保留");

    Map<String, Float> decodedStatus = toFloatMap((List<?>) v.get("Status"));
    check(Float.valueOf(1250.5f).equals(decodedStatus.get("AttackPower")), "仓库 Status.AttackPower 缺失");
    check(Float.valueOf(18.25f).equals(decodedStatus.get("CriticalRate")), "仓库 Status.CriticalRate 缺失");

    List<?> rawFactors = (List<?>) v.get("EnhanceFactors");
    check(rawFactors.size() == 2, "仓库 EnhanceFactors 数量必须为 2");
    check("AlphaFactor".equals(entryKey(rawFactors.get(0))), "EnhanceFactors 必须按 TreeMap 升序输出");
    check("ZetaFactor".equals(entryKey(rawFactors.get(1))), "EnhanceFactors 第二项应为 ZetaFactor");
    Map<String, Float> decodedFactors = toFloatMap(rawFactors);
    check(Float.valueOf(1.25f).equals(decodedFactors.get("AlphaFactor")), "AlphaFactor 数值不匹配");
    check(Float.valueOf(2.5f).equals(decodedFactors.get("ZetaFactor")), "ZetaFactor 数值不匹配");
  }

  @SuppressWarnings("unchecked")
  private static String extractEnchantId(Object rawEntry) {
    Map<String, Object> entry = (Map<String, Object>) rawEntry;
    Map<String, Object> value = (Map<String, Object>) entry.get("Value");
    return (String) value.get("Id");
  }

  @SuppressWarnings("unchecked")
  private static String entryKey(Object rawEntry) {
    return (String) ((Map<String, Object>) rawEntry).get("Key");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Float> toFloatMap(List<?> entries) {
    Map<String, Float> out = new LinkedHashMap<>();
    for (Object raw : entries) {
      Map<String, Object> entry = (Map<String, Object>) raw;
      out.put((String) entry.get("Key"), (Float) entry.get("Value"));
    }
    return out;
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
    check(thrown, "期望抛出 IllegalArgumentException: " + label);
  }

  private static void check(boolean ok, String msg) {
    assertions++;
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
