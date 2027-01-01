// 【模块职责】验证 TradeEscrowBook.computeSnapshotHash 对扩展元数据 3 表、附魔全列与 source 缺列兼容的完整覆盖。
// 【上游入口与下游输出】直接调用同包 TradeEscrowBook.computeSnapshotHash，使用独立临时 SQLite 库，无外部副作用。
// 【线程模型与不变量】单线程隔离临时库运行；任何扩展属性篡改均改变 64 位 SHA-256 摘要，缺表/缺列不抛异常且空表与缺表哈希一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 TradeEscrowBook 快照哈希查询后运行本测试与 server-source/build.py。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.P12SocialService.TradeEscrowState;

public final class TradeEscrowSnapshotHashCoverageTest {
  private static int checks = 0;

  public static void main(String[] args) throws Exception {
    testExtendedMetadataTamperChangesSnapshotHash();
    testMissingInstanceStatusSourceColumnCompatibility();
    testMinimalEnchantTableAndAbsentVsEmptyTableStability();
    testEnhancePityByItemUidAndWithoutItemUidColumn();
    System.out.println("PASS TradeEscrowSnapshotHashCoverageTest checks=" + checks);
  }

  private static void testExtendedMetadataTamperChangesSnapshotHash() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-snapshot-ext-");
    try (Database db = new Database(dir.resolve("ext.db").toString(), SoloBalance.VANILLA)) {
      initCoreTables(db);
      exec(db, "CREATE TABLE character_item_enchants ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
          + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
          + "increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, "
          + "relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, "
          + "applied_at INTEGER NOT NULL)");
      exec(db, "CREATE TABLE equipment_instance_status ("
          + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
          + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      exec(db, "CREATE TABLE p3_dye ("
          + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
          + "PRIMARY KEY(instance, channel))");
      exec(db, "CREATE TABLE p12_equipment_given_name ("
          + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id, item_serial))");
      exec(db, "CREATE TABLE economy_enhance_pity ("
          + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL UNIQUE, "
          + "level INTEGER NOT NULL, misses INTEGER NOT NULL)");

      long canonicalUid = (2L << 32) | 1001L;
      exec(db, "INSERT INTO game_character(id,name,gold,dia) VALUES (1,'Alice',10000,1000),(2,'Bob',10000,1000)");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,stack_count,equipped) VALUES (1,1,1,0,1001,2,'Equip_Blade_01',1,0)");
      exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
          + "enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,"
          + "market_product_id,applied_at) VALUES "
          + "(1,1,0,'ENCH_ATK_1','SCROLL_1','LEGEND','ATK','PLUS',120.5,0.08,500,1000)");
      exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
          + "VALUES (1,'STATUS','ATK',55.0,'DROP')");
      exec(db, "INSERT INTO p3_dye(instance,channel,color) VALUES (1,0,16711680),(1,1,65280)");
      exec(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
          + "VALUES (1," + canonicalUid + ",'Excalibur',1000)");
      exec(db, "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) "
          + "VALUES (1," + canonicalUid + ",7,4)");

      TradeEscrowState state = new TradeEscrowState(
          "tr-ext-tamper", 1, 2, "Bob", 500L, 0L, 0L, 0L, Set.of(canonicalUid), Set.of(), "LOCKED");
      Map<Long, Integer> qty = Map.of(canonicalUid, 1);

      String baseline = hash(db, state, qty);
      check(isValidSha256Hex(baseline) && baseline.equals(hash(db, state, qty)),
          "扩展元数据快照哈希应为确定性 64 位 SHA-256 十六进制字符串");

      String[][] mutations = {
          {"p3_dye.color", "UPDATE p3_dye SET color=255 WHERE instance=1 AND channel=0"},
          {"p3_dye.insert", "INSERT INTO p3_dye(instance,channel,color) VALUES (1,2,123456)"},
          {"p12_equipment_given_name.given_name",
              "UPDATE p12_equipment_given_name SET given_name='FakeSword' WHERE character_id=1 AND item_serial=" + canonicalUid},
          {"economy_enhance_pity.misses",
              "UPDATE economy_enhance_pity SET misses=5 WHERE instance_id=1"},
          {"economy_enhance_pity.level",
              "UPDATE economy_enhance_pity SET level=8 WHERE instance_id=1"},
          {"character_item_enchants.stat_value",
              "UPDATE character_item_enchants SET stat_value=121.0 WHERE inventory_id=1"},
          {"character_item_enchants.grade",
              "UPDATE character_item_enchants SET grade='MYTHIC' WHERE inventory_id=1"},
          {"character_item_enchants.stat_key",
              "UPDATE character_item_enchants SET stat_key='CRIT' WHERE inventory_id=1"},
          {"character_item_enchants.increase_type",
              "UPDATE character_item_enchants SET increase_type='RATE' WHERE inventory_id=1"},
          {"character_item_enchants.relative_rate",
              "UPDATE character_item_enchants SET relative_rate=0.09 WHERE inventory_id=1"},
          {"character_item_enchants.market_product_id",
              "UPDATE character_item_enchants SET market_product_id=501 WHERE inventory_id=1"},
          {"equipment_instance_status.source",
              "UPDATE equipment_instance_status SET source='CRAFT' WHERE instance_id=1"}
      };
      String prev = baseline;
      for (String[] mut : mutations) {
        exec(db, mut[1]);
        String next = hash(db, state, qty);
        check(isValidSha256Hex(next) && !prev.equals(next),
            "篡改 " + mut[0] + " 后 computeSnapshotHash 必须严格不相等");
        prev = next;
      }
    }
  }

  private static void testMissingInstanceStatusSourceColumnCompatibility() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-snapshot-nosource-");
    try (Database db = new Database(dir.resolve("nosource.db").toString(), SoloBalance.VANILLA)) {
      initCoreTables(db);
      exec(db, "CREATE TABLE equipment_instance_status ("
          + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
          + "value REAL NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      exec(db, "INSERT INTO game_character(id,name,gold,dia) VALUES (1,'Alice',1000,100),(2,'Bob',1000,100)");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,stack_count,equipped) VALUES (1,1,1,0,5001,0,'Basic_Sword',1,0)");
      exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value) "
          + "VALUES (1,'STATUS','ATK',42.5)");

      TradeEscrowState state = new TradeEscrowState(
          "tr-no-source", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(5001L), Set.of(), "LOCKED");
      Map<Long, Integer> qty = Map.of(5001L, 1);

      String before = hash(db, state, qty);
      check(isValidSha256Hex(before),
          "缺少 equipment_instance_status.source 列时返回非空 64 位 SHA-256 十六进制字符串");

      exec(db, "UPDATE equipment_instance_status SET value=99.5 WHERE instance_id=1");
      String after = hash(db, state, qty);
      check(isValidSha256Hex(after) && !before.equals(after),
          "无 source 列时篡改 value 仍能触发哈希变化");
    }
  }

  private static void testMinimalEnchantTableAndAbsentVsEmptyTableStability() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-snapshot-compat-");
    try (Database db = new Database(dir.resolve("compat.db").toString(), SoloBalance.VANILLA)) {
      initCoreTables(db);
      exec(db, "CREATE TABLE character_item_enchants ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, applied_at INTEGER NOT NULL)");
      exec(db, "INSERT INTO game_character(id,name,gold,dia) VALUES (1,'Alice',1000,100),(2,'Bob',1000,100)");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,stack_count,equipped) VALUES (1,1,1,0,7001,0,'Basic_Sword',1,0)");
      exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
          + "enchant_id,scroll_item_id,applied_at) VALUES (1,1,0,'ENCH_1','SCROLL_1',1000)");

      TradeEscrowState state = new TradeEscrowState(
          "tr-minimal", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(7001L), Set.of(), "LOCKED");
      Map<Long, Integer> qty = Map.of(7001L, 1);

      String beforeCreateEmpty = hash(db, state, qty);
      check(isValidSha256Hex(beforeCreateEmpty),
          "精简附魔表且缺失扩展表时正常返回 64 位 SHA-256");

      exec(db, "CREATE TABLE p3_dye (instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL)");
      exec(db, "CREATE TABLE p12_equipment_given_name (character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, given_name TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      exec(db, "CREATE TABLE economy_enhance_pity (instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL UNIQUE, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      String afterCreateEmpty = hash(db, state, qty);
      check(beforeCreateEmpty.equals(afterCreateEmpty),
          "空扩展表与缺表应产生完全一致的快照哈希");
    }
  }

  private static void testEnhancePityByItemUidAndWithoutItemUidColumn() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-snapshot-pity-");
    try (Database db = new Database(dir.resolve("pity.db").toString(), SoloBalance.VANILLA)) {
      initCoreTables(db);
      exec(db, "CREATE TABLE economy_enhance_pity ("
          + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL UNIQUE, "
          + "level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      exec(db, "INSERT INTO game_character(id,name,gold,dia) VALUES (1,'Alice',1000,100),(2,'Bob',1000,100)");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,stack_count,equipped) VALUES (1,1,1,0,8001,0,'Basic_Sword',1,0)");

      TradeEscrowState state = new TradeEscrowState(
          "tr-pity", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(8001L), Set.of(), "LOCKED");
      Map<Long, Integer> qty = Map.of(8001L, 1);

      String emptyHash = hash(db, state, qty);
      exec(db, "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES (999,8001,9,2)");
      String uidMatchedHash = hash(db, state, qty);
      check(!emptyHash.equals(uidMatchedHash),
          "economy_enhance_pity 仅按 item_uid 命中时也应纳入快照哈希");

      exec(db, "DROP TABLE economy_enhance_pity");
      exec(db, "CREATE TABLE economy_enhance_pity (instance_id INTEGER PRIMARY KEY, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      exec(db, "INSERT INTO economy_enhance_pity(instance_id,level,misses) VALUES (1,9,2)");
      String noUidColBefore = hash(db, state, qty);
      exec(db, "UPDATE economy_enhance_pity SET misses=3 WHERE instance_id=1");
      String noUidColAfter = hash(db, state, qty);
      check(isValidSha256Hex(noUidColBefore) && isValidSha256Hex(noUidColAfter)
          && !noUidColBefore.equals(noUidColAfter),
          "缺少 item_uid 列的精简保底表按 instance_id 查询正常且检测篡改");
    }
  }

  private static void initCoreTables(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, updated_at TEXT)");
    exec(db, "CREATE TABLE character_inventory ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
        + "item_id TEXT NOT NULL, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0)");
  }

  private static String hash(
      Database db, TradeEscrowState state, Map<Long, Integer> quantities) throws Exception {
    try (Connection conn = db.open()) {
      return TradeEscrowBook.computeSnapshotHash(conn, state, quantities);
    }
  }

  private static boolean isValidSha256Hex(String value) {
    return value != null && value.matches("[0-9a-f]{64}");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
