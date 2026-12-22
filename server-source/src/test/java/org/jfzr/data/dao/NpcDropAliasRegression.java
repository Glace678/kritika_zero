// 【模块职责】验证掉落定义不因静态具名表可选而崩溃，不伪造缺失奖励或绕过继承。
// 【上游入口与下游输出】调用 GroundLootCatalog 的生产定义读取，逐项比对基础、继承和覆盖字段。
// 【线程模型与不变量】每次创建新 SQLite 文件，用虚构怪物，不加载玩家、背包或商店存档。
// 【安全修改指南】保留坏父指针的明确报错；缺别名或无定义时结果必须为空。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import org.jfzr.data.Database;

public final class NpcDropAliasRegression {
  public static void main(String[] args) throws Exception {
    String mode = args[0];
    Path work = Files.createDirectory(Path.of(args[1]));
    try (var db = new Database(work.resolve("loot.sqlite").toString()); var con = db.open()) {
      schema(con, mode);
      var base = GroundLootCatalog.npcDefinition(con, "Regular");
      require(base.value("Id").equals("Regular") && base.value("Rank").equals("NORMAL")
          && base.value("DropGroup").equals("FixtureOnly"), "base was replaced");
      require(GroundLootCatalog.npcDefinition(con, "Unknown").empty(), "unknown received a reward");
      var alias = GroundLootCatalog.npcDefinition(con, "Variant");
      if (mode.equals("absent")) {
        require(alias.empty(), "missing alias received a reward");
      } else {
        require(alias.value("Id").equals("Variant") && alias.value("Rank").equals("BOSS")
            && alias.value("Ignorable").equals("false") && alias.value("DropGroup").equals("FixtureOnly"),
            "alias inheritance mismatch");
        requireMissingBase(con);
      }
      System.out.println("NPC_DROP_ALIAS mode=" + mode + " ordinary=NORMAL alias="
          + (alias.empty() ? "unresolved" : alias.value("Rank")) + " unknown=no-definition");
    }
  }

  private static void requireMissingBase(Connection connection) throws Exception {
    try {
      GroundLootCatalog.npcDefinition(connection, "BadBase");
      throw new AssertionError("missing required base was silently fabricated");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("Missing named NPC base definition"), "wrong refusal");
    }
  }

  private static void schema(Connection connection, String mode) throws Exception {
    try (var st = connection.createStatement()) {
      st.execute("CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)");
      try (var insert = connection.prepareStatement("INSERT INTO monster_loot_npc_definition VALUES(?,?)")) {
        insert.setString(1, "Regular");
        insert.setString(2, "<item><Id value='Regular'/><Rank value='NORMAL'/>"
            + "<Ignorable value='true'/><DropGroup value='FixtureOnly'/></item>");
        insert.executeUpdate();
      }
      switch (mode) {
        case "absent" -> { return; }
        case "table", "view" -> {
          st.execute("CREATE TABLE aliases(row_id INTEGER PRIMARY KEY,Id TEXT,BaseNpcId TEXT,Rank TEXT,Ignorable TEXT)");
          st.execute("INSERT INTO aliases VALUES(1,'Regular','Regular','BOSS','false'),"
              + "(2,'Variant','Regular','BOSS','false'),(3,'BadBase','MissingBase','BOSS','false')");
          st.execute(mode.equals("table") ? "ALTER TABLE aliases RENAME TO NamedNpc"
              : "CREATE VIEW NamedNpc AS SELECT * FROM aliases");
        }
        default -> throw new IllegalArgumentException(mode);
      }
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
