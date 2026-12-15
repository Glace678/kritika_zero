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

  public static void main(String[] args) throws Exception {
    regression();
    System.out.println("PASS stale metadata, wrong slots, level, inherited template, duplicate and missing rows");
    if (args.length == 1) {
      checkStatic(args[0]);
    }
  }
}
