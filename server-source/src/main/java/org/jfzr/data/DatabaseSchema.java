// 【模块职责】在一次 SQLite 写事务内安装服务表和经列结构验证的静态索引。
// 【上游入口与下游输出】Database.applySchema 调用；DDL、历史兼容迁移与索引全部提交后才返回。
// 【线程模型与不变量】仅修改传入数据库；安装索引只在迁移时执行；调用方显式查询已命名的实体表；可选静态表或视图不强建索引。
// 【安全修改指南】复测旧角色表、按大小写冲突的合成名字、缺失或为视图的静态目录，以及失败回滚。
package org.jfzr.data;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DatabaseSchema {
  private static final Logger log = LoggerFactory.getLogger(Database.class);

  private DatabaseSchema() {}

  /** SQLite changes this cookie for ordinary committed DDL. It identifies a schema, not row data. */
  public static long version(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("PRAGMA main.schema_version")) {
      if (!result.next()) {
        throw new SQLException("SQLite did not return its schema version");
      }
      return result.getLong(1);
    }
  }

  /** Look up a main-catalog table by its exact stored name; views and indexes do not count. */
  public static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static void install(Database database) {
    String text;
    try (var schema = Database.class.getResourceAsStream("/schema.sql")) {
      if (schema == null) {
        throw new IllegalStateException("classpath 上找不到 schema.sql");
      }
      text = new String(schema.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("读取 schema.sql 失败", failure);
    }
    applySql(database, text);
    log.info("schema 已应用");
  }

  static void applySql(Database database, String text) {
    try (Connection connection = database.open(); var txn = new WriteTxn(connection)) {
      installSchema(connection, text);
      txn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("应用 schema 失败", failure);
    }
  }

  private static void installSchema(Connection connection, String text) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      Database.executeStatements(statement, text);

      org.jfzr.data.dao.CharacterDao.installSlotEntitlements(statement);

      // Fresh/minimal probe databases may not have imported SDB tables yet.
      var characterColumns = catalogColumns(connection, "game_character");
      if (!characterColumns.isEmpty() && !characterColumns.contains("delete_at")) {
        statement.execute("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
        characterColumns.add("delete_at");
      }
      if (characterColumns.containsAll(java.util.Set.of("name", "delete_at"))) {
        statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_character_active_name"
            + " ON game_character(name) WHERE delete_at IS NULL");
        ensureCaseInsensitiveActiveCharacterNameIndex(connection);
      }
      org.jfzr.data.sdb.SdbParentTables.repair(connection);
      installCatalogIndexes(connection, statement);
    }
  }

  private static void installCatalogIndexes(Connection connection, Statement statement)
      throws SQLException {
    // Fresh/minimal probe databases may not have imported SDB tables yet.
    ensureCatalogIndex(connection, "Npc",
        java.util.Set.of("id", "_parent_type", "row_id"),
        "CREATE INDEX IF NOT EXISTS idx_p22_npc_vital_identity ON Npc"
            + "(Id,CASE WHEN COALESCE(_parent_type,'')='' THEN 0 ELSE 1 END,row_id)");
    ensureCatalogIndex(
        connection,
        "ClassInfo",
        java.util.Set.of("classtype"),
        "CREATE INDEX IF NOT EXISTS idx_track4_class_type_numeric ON ClassInfo(CAST(ClassType AS"
            + " INTEGER))");
    ensureCatalogIndex(
        connection,
        "Sector",
        java.util.Set.of("_parent_table", "_parent_row_id", "id"),
        "CREATE INDEX IF NOT EXISTS idx_track4_sector_parent_id ON"
            + " Sector(_parent_table,_parent_row_id,Id)");
    ensureCatalogIndex(
        connection,
        "Projectile",
        java.util.Set.of("skillids", "id", "attackpowerrate"),
        "CREATE INDEX IF NOT EXISTS idx_p22_projectile_skill_rate ON"
            + " Projectile(SkillIds,Id,AttackPowerRate)"
            + " WHERE SkillIds IS NOT NULL AND AttackPowerRate IS NOT NULL");
    ensureCatalogIndex(
        connection,
        "Skill",
        java.util.Set.of("actionlistinfo_startactionid", "skilltype"),
        "CREATE INDEX IF NOT EXISTS idx_p22_skill_active_start ON"
            + " Skill(ActionListInfo_StartActionId) WHERE SkillType='ACTIVE'");
    ensureCatalogIndex(connection, "FixedNpc",
        java.util.Set.of("_parent_table", "_parent_row_id", "_ordinal", "row_id"),
        "CREATE INDEX IF NOT EXISTS idx_p22_fixednpc_numeric_parent ON FixedNpc"
            + "(_parent_table,CAST(_parent_row_id AS INTEGER),CAST(_ordinal AS INTEGER),row_id)");
    ensureCatalogIndex(connection, "FixedNpcByQuest",
        java.util.Set.of("_parent_table", "_parent_row_id", "_ordinal", "row_id"),
        "CREATE INDEX IF NOT EXISTS idx_p22_fixedquest_numeric_parent ON FixedNpcByQuest"
            + "(_parent_table,CAST(_parent_row_id AS INTEGER),CAST(_ordinal AS INTEGER),row_id)");
    // Both indexes are derived solely from immutable authored fields; no role data is read.
    var questColumns = catalogColumns(connection, "Quest");
    if (questColumns.contains("id")) {
      ensureQuestMembershipIndex(statement, questColumns, "StageIds", "idx_quest_stage_members");
      ensureQuestMembershipIndex(statement, questColumns,
          "AcceptCondition_PrecedingQuests", "idx_quest_prerequisite_members");
    }
  }

  private static void ensureCaseInsensitiveActiveCharacterNameIndex(Connection connection)
      throws SQLException {
    String conflictSql = "SELECT COUNT(*) FROM game_character WHERE delete_at IS NULL "
        + "GROUP BY LOWER(name) HAVING COUNT(*) > 1 LIMIT 1";
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(conflictSql)) {
      if (rows.next()) {
        // Report only the group size: player names do not belong in a startup log.
        log.warn("跳过 idx_character_active_name_nocase：一组 {} 个活跃角色大小写重名", rows.getInt(1));
        return;
      }
      statement.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS idx_character_active_name_nocase"
              + " ON game_character(LOWER(name)) WHERE delete_at IS NULL");
    }
  }

  private static void ensureCatalogIndex(
      Connection inputConnection, String fixedTable, java.util.Set<String> needed, String sql)
      throws SQLException {
    if (catalogColumns(inputConnection, fixedTable).containsAll(needed)) {
      try (Statement localStatement = inputConnection.createStatement()) {
        localStatement.execute(sql);
      }
    }
  }

  private static java.util.Set<String> catalogColumns(Connection inputConnection, String fixedTable)
      throws SQLException {
    var found = new java.util.HashSet<String>();
    // A partial test catalog may be a read-only view. Only real tables can be indexed.
    String sql = "SELECT lower(name) FROM pragma_table_info(?) WHERE EXISTS"
        + "(SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? COLLATE NOCASE)";
    try (var query = inputConnection.prepareStatement(sql)) {
      query.setString(1, fixedTable);
      query.setString(2, fixedTable);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          found.add(rows.getString(1));
        }
      }
    }
    return found;
  }

  private static void ensureQuestMembershipIndex(
      Statement statement, java.util.Set<String> columns, String field, String name) throws SQLException {
    if (columns.contains(field.toLowerCase(java.util.Locale.ROOT))) {
      statement.execute("CREATE INDEX IF NOT EXISTS " + name + " ON Quest(instr(" + field
          + ",'|')," + field + " COLLATE NOCASE,Id)");
    }
  }

}
