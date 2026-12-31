// 【模块职责】验证职业显式武器、晋升继承和历史冲突数据隔离。
// 【上游入口与下游输出】读取可选的脱敏静态目录，并在独立内存库模拟旧模板错配。
// 【线程模型与不变量】外部 SQLite 必须只读，所有负例和破坏性更改只作用于内存。
// 【安全修改指南（供人类与轻量 AI 阅读）】先查两条独立权威来源再更新脚本；不能只凭装备强弱改初始物品。
package org.jfzr.data.dao;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

public final class ZenithStarterWeaponRegression {
  private ZenithStarterWeaponRegression() {}

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void seed(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE ClassInfo(Id,ClassType,ActionListId,"
          + "DefaultEquipment_key,DefaultEquipment_value_key)");
      statement.execute("CREATE TABLE class_template(class_type,class_code,main_weapon,promotions)");
      statement.execute("CREATE TABLE class_default_equipment(class_type,class_code,slot,item_id)");
      statement.execute("CREATE TABLE ItemInfo(row_id,Id,EquipInfo_EquipPart,EquipInfo_LimitLevel)");
      statement.execute("INSERT INTO ClassInfo VALUES ('THIEF','2','THIEF','MAIN_WEAPON','knife'),"
          + "('RIPPER','5','THIEF',NULL,NULL),('OTHER','6','THIEF',NULL,NULL)");
      statement.execute("INSERT INTO class_template VALUES (2,'THIEF','knife','RIPPER')");
      statement.execute("INSERT INTO class_default_equipment VALUES (2,'THIEF','MAIN_WEAPON','endgame'),"
          + "(5,'THIEF','MAIN_WEAPON','knife')");
      statement.execute("INSERT INTO ItemInfo VALUES (1,'endgame','MAIN_WEAPON','(75, 150)'),"
          + "(2,'knife','MAIN_WEAPON','(1, 150)'),(3,'hat','HEAD','(1, 150)')");
    }
  }

  private static void checkBadDefinitions(Connection connection) throws SQLException {
    String update = "UPDATE ClassInfo SET DefaultEquipment_key=?,DefaultEquipment_value_key=? WHERE Id='THIEF'";
    String[] slots = {"MAIN_WEAPON", "MAIN_WEAPON", "MAIN_WEAPON", "MAIN_WEAPON|MAIN_WEAPON", "HEAD"};
    String[] ids = {"endgame", "hat", "absent", "knife|knife", "knife"};
    try (var statement = connection.prepareStatement(update)) {
      for (int i = 0; i < slots.length; i++) {
        statement.setString(1, slots[i]);
        statement.setString(2, ids[i]);
        statement.executeUpdate();
        require(StarterWeapon.byType(connection, 2) == null, "unsafe definition " + i);
        require(StarterWeapon.byCode(connection, "RIPPER") == null, "unsafe inheritance " + i);
      }
    }
  }

  private static void regression() throws SQLException {
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      seed(connection);
      StarterWeapon expected = new StarterWeapon(2, "knife");
      require(expected.equals(StarterWeapon.byType(connection, 2)), "stale numeric metadata");
      require(expected.equals(StarterWeapon.byCode(connection, "THIEF")), "wrong preview");
      require(expected.equals(StarterWeapon.byType(connection, 5)), "explicit promotion");
      require(StarterWeapon.byType(connection, 6) == null, "family name alone is not proof");
      try (var statement = connection.createStatement()) {
        statement.execute("INSERT INTO ItemInfo VALUES(4,'knife','MAIN_WEAPON','(1, 150)')");
        require(StarterWeapon.byCode(connection, "THIEF") == null, "ambiguous duplicate item");
        statement.execute("DELETE FROM ItemInfo WHERE row_id=4");
      }
      checkBadDefinitions(connection);
    }
  }

  private static void checkStatic(String catalog) throws Exception {
    String url = "jdbc:sqlite:" + Path.of(catalog).toRealPath().toUri() + "?mode=ro&immutable=1";
    String sql = "SELECT c.Id,c.ClassType,t.main_weapon FROM ClassInfo c JOIN class_template t"
        + " ON c.ActionListId=t.class_code ORDER BY CAST(c.ClassType AS INT)";
    int classes = 0;
    try (var connection = DriverManager.getConnection(url);
        var statement = connection.prepareStatement(sql);
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        StarterWeapon byType = StarterWeapon.byType(connection, rows.getInt(2));
        StarterWeapon byCode = StarterWeapon.byCode(connection, rows.getString(1));
        require(byType != null && byType.equals(byCode), "stage and preview differ: " + rows.getString(1));
        require(byType.itemId().equals(rows.getString(3)), "different base: " + rows.getString(1));
        classes++;
      }
    }
    require(classes == 32, "incomplete class coverage");
    System.out.println("PASS catalog and preview: " + classes);
  }

  private static void verifyMappings(Path file) throws Exception {
    require(!java.nio.file.Files.exists(file), "fresh mapping fixture only");
    try (var db = new org.jfzr.data.Database(file.toString());
        var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE weapon_uid_map(item_id INTEGER PRIMARY KEY,uid_lo,uid_mid,uid_hi,"
          + "class_code,attack_power)");
      sql.execute("CREATE TABLE weapon_attr_map(item_id,attr_key,attr_value)");
      sql.execute("INSERT INTO weapon_uid_map VALUES(20,1,2,3,'A',NULL),(10,4,5,6,'B',0),"
          + "(30,7,8,9,'C',3.25)");
      sql.execute("INSERT INTO weapon_attr_map VALUES(20,'b',NULL),(20,'a',3.5),(10,'foreign',9)");
      var weapon = new WeaponUidDao(db);
      var ordered = weapon.all();
      require(new java.util.ArrayList<>(ordered.keySet()).equals(java.util.List.of(10L, 20L, 30L)), "map order");
      require(weapon.findByItemId(10).hasAttackPower(), "explicit zero differs from absent");
      require(!weapon.findByItemId(20).hasAttackPower(), "missing attack power fabricated");
      require(weapon.findWeaponFromEquipIds(" , bad, 99, 30, 10").equals(ordered.get(30L)), "first valid mapping");
      require(weapon.findWeaponFromEquipIds(null) == null && weapon.findByItemId(99) == null, "absent mappings");
      require(weapon.attrsOf(20).equals(java.util.List.of(new WeaponUidDao.Attr("a", 3.5),
          new WeaponUidDao.Attr("b", 0.0))), "ordered owner-only attrs and explicit null default");
      var frame = new FrameUidDao(db);
      frame.ensureSchema();
      frame.put("ownedA", 99, "retained");
      frame.ensureDefaultsFromResource("/phase22-frame-uid-owned.tsv");
      require(frame.frameUidOf("ownedA") == 99 && frame.frameUidOf("ownedB") == 222
          && frame.frameUidOf("ownedC") == 333, "default seed overwrote retained frame");
      require(frame.frameUidOf(null) == 0 && frame.frameUidOf("unmapped") == 0, "absent frame");
      try (var rows = sql.executeQuery("SELECT class_code,frame_uid,source,note FROM class_frame_uid ORDER BY class_code")) {
        while (rows.next()) {
          System.out.printf("FRAME:%s:%d:%s:%s%n", rows.getString(1), rows.getInt(2),
              rows.getString(3), rows.getString(4));
        }
      }
      System.out.println("MAPPINGS " + ordered + " " + weapon.attrsOf(20));
    }
  }

  private static void loadoutSchema(org.jfzr.data.Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      seed(connection);
      sql.execute("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability TEXT");
      sql.execute("UPDATE ItemInfo SET EquipInfo_MaxDurability='100'");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)");
      sql.execute("CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
          + "instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))");
      sql.execute("CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,grade TEXT)");
      sql.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
          + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER)");
      sql.execute("INSERT INTO game_character VALUES(41,2,1)");
      sql.execute("INSERT INTO item_detail VALUES(2,'knife','LOW'),(3,'hat','LOW')");
      sql.execute("INSERT INTO character_equipment VALUES(41,'HEAD',3,NULL,'owned')");
      sql.execute("INSERT INTO character_inventory VALUES(1,41,0,-1,1001,0,'stale',4,'LOW',100,1,1),"
          + "(2,41,0,-1,0,0,'hat',3,'LOW',100,1,0)");
    }
  }

  private static long count(org.jfzr.data.Database db, String query) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      require(rows.next(), "expected a count");
      return rows.getLong(1);
    }
  }

  private static void loadoutSql(org.jfzr.data.Database db, String text) throws SQLException {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute(text);
    }
  }

  private static void verifyPreparedLoadout(org.jfzr.data.Database db, EquipmentDao equipment)
      throws SQLException {
    equipment.ensureDefaults(41, 2);
    require(count(db, "SELECT count(*) FROM character_equipment e JOIN character_inventory i"
        + " ON i.id=e.instance_id AND i.character_id=e.character_id WHERE e.character_id=41"
        + " AND i.equipped=1 AND i.item_serial=i.id AND i.item_serial_hi=1246124626"
        + " AND i.item_row_id=e.equip_id AND i.durability=100 AND i.stack_count=1") == 2,
        "ordinary repaired and newly granted slots must have complete instances");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=41") == 3,
        "normal two instances plus stale unequipped item");
    require(count(db, "SELECT equipped FROM character_inventory WHERE id=1") == 0,
        "clear old equipped flag");
    long serialState = count(db, "SELECT sum(item_serial) FROM character_inventory WHERE character_id=41");
    equipment.ensureDefaults(41, 2);
    require(count(db, "SELECT count(*) FROM character_inventory WHERE character_id=41") == 3
        && count(db, "SELECT sum(item_serial) FROM character_inventory WHERE character_id=41") == serialState,
        "normal retry does not duplicate instances or serials");
  }

  private static void verifyLoadoutFault(org.jfzr.data.Database db, String trigger) throws SQLException {
    loadoutSchema(db);
    var equipment = new EquipmentDao(db);
    if (!trigger.isEmpty()) {
      loadoutSql(db, "CREATE TRIGGER unavailable_write " + trigger);
      boolean rejected = false;
      try {
        equipment.ensureDefaults(41, 2);
      } catch (IllegalStateException failure) {
        rejected = failure.getCause() instanceof SQLException;
      } finally {
        loadoutSql(db, "DROP TRIGGER unavailable_write");
      }
      require(rejected, "ordinary incomplete equipment write must be reported");
      require(count(db, "SELECT count(*) FROM character_equipment WHERE character_id=41") == 1
          && count(db, "SELECT count(*) FROM character_equipment WHERE instance_id IS NOT NULL") == 0
          && count(db, "SELECT count(*) FROM character_inventory WHERE character_id=41") == 2
          && count(db, "SELECT equipped FROM character_inventory WHERE id=1") == 1
          && count(db, "SELECT equipped+item_serial+item_serial_hi FROM character_inventory WHERE id=2") == 0,
          "ordinary failed preparation rolls back every change");
    }
    verifyPreparedLoadout(db, equipment);
  }

  private static void verifyOrdinaryLoadout(Path directory, boolean faults) throws Exception {
    java.nio.file.Files.createDirectory(directory);
    String[] cases = faults ? new String[] {"insert-ignore", "serial-ignore", "attach-ignore",
        "equip-ignore", "clear-ignore"} : new String[] {"normal"};
    for (int ordinal = 0; ordinal < cases.length; ordinal++) {
      verifySingleLoadoutFault(directory.resolve("case-" + ordinal + ".sqlite"), cases[ordinal]);
    }
    System.out.println("ORDINARY_LOADOUT_RECEIPTS cases=" + cases.length + " faults=" + faults);
  }

  private static void verifySingleLoadoutFault(Path file, String mode) throws Exception {
    String trigger = switch (mode) {
      case "normal" -> "";
      case "insert-ignore" -> "BEFORE INSERT ON character_inventory BEGIN SELECT RAISE(IGNORE); END";
      case "serial-ignore" -> "BEFORE UPDATE OF item_serial ON character_inventory BEGIN SELECT RAISE(IGNORE); END";
      case "attach-ignore" -> "BEFORE UPDATE OF instance_id ON character_equipment BEGIN SELECT RAISE(IGNORE); END";
      case "equip-ignore" -> "BEFORE UPDATE OF equipped ON character_inventory WHEN NEW.id<>1 AND NEW.equipped=1 BEGIN SELECT RAISE(IGNORE); END";
      case "clear-ignore" -> "BEFORE UPDATE OF equipped ON character_inventory WHEN NEW.id=1 AND NEW.equipped=0 BEGIN SELECT RAISE(IGNORE); END";
      case "insert-rewrite" -> "AFTER INSERT ON character_inventory BEGIN UPDATE character_inventory SET equipped=0 WHERE id=NEW.id; END";
      case "serial-rewrite" -> "AFTER UPDATE OF item_serial ON character_inventory BEGIN UPDATE character_inventory SET item_serial=1 WHERE id=NEW.id; END";
      case "attach-rewrite" -> "AFTER UPDATE OF instance_id ON character_equipment BEGIN UPDATE character_equipment SET instance_id=NULL WHERE character_id=NEW.character_id AND slot=NEW.slot; END";
      case "equip-rewrite" -> "AFTER UPDATE OF equipped ON character_inventory WHEN NEW.id<>1 AND NEW.equipped=1 BEGIN UPDATE character_inventory SET equipped=0 WHERE id=NEW.id; END";
      case "clear-rewrite" -> "AFTER UPDATE OF equipped ON character_inventory WHEN NEW.id=1 AND NEW.equipped=0 BEGIN UPDATE character_inventory SET equipped=1 WHERE id=NEW.id; END";
      default -> throw new IllegalArgumentException(mode);
    };
    try (var db = new org.jfzr.data.Database(file.toString())) {
      verifyLoadoutFault(db, trigger);
    }
    System.out.println("PASS ordinary loadout " + mode);
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--loadout-case".equals(args[0])) {
      verifySingleLoadoutFault(Path.of(args[1]), args[2]);
      return;
    }
    if (args.length == 2 && java.util.List.of("--loadout", "--loadout-fault").contains(args[0])) {
      verifyOrdinaryLoadout(Path.of(args[1]), args[0].equals("--loadout-fault"));
      return;
    }
    if (args.length == 2 && args[0].equals("--mapping")) {
      verifyMappings(Path.of(args[1]));
      return;
    }
    regression();
    System.out.println("PASS stale metadata, wrong slots, level, inherited template, duplicate and missing rows");
    if (args.length == 1) {
      checkStatic(args[0]);
    }
  }
}
