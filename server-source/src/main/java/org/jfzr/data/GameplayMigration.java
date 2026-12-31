/* 【模块职责】组织服务器游戏规则的阶段化启动迁移。
 * 【上游入口与下游输出】GameContext 调 apply，先执行 gameplay_defaults.sql 再调执照、任务和战斗等迁移。
 * 【线程模型与不变量】基础种子一事务，后续各迁移分别提交，不能将整轮视为原子。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库验证缺主种子、后续资源失败与已部分迁移场景。
 */

package org.jfzr.data;

import org.jfzr.data.dao.TransactionRollback;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.sdb.LocaleTextCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameplayMigration {
  private static final Logger log = LoggerFactory.getLogger(GameplayMigration.class);

  private GameplayMigration() {}

  public static void apply(Database database) {
    apply(database, ServerConfig.load().resourceRoot());
  }

  public static void apply(Database database, String resourceRoot) {
    LocaleTextCatalog.ensurePresent(database, resourceRoot);
    prepareGameplayDefaults(database);
    StageLicenseRulesImporter.apply(database, resourceRoot);
    ProgressionMigration.apply(database, resourceRoot);
    QuestRulesMigration.apply(database, resourceRoot);
    GuideQuestRulesMigration.apply(database, resourceRoot);
    QuestAuxiliaryMigration.apply(database, resourceRoot);
    PromotionMigration.apply(database, resourceRoot);
    SkillGrowthMigration.apply(database);
    DirectPurchaseMigration.apply(database);
    InventoryCapacityMigration.apply(database);
    PetInventoryMigration.apply(database);
    EquipmentActionMigration.apply(database);
    VipEffectsMigration.apply(database, resourceRoot);
    ConsumableMigration.apply(database, resourceRoot);
    StageCombatPowerMigration.apply(database, resourceRoot);
    StageSettlementMigration.apply(database, resourceRoot);
    NpcVitalMigration.apply(database, resourceRoot);
    MonsterLootMigration.apply(database, resourceRoot);
    MonsterLootCatalogMigration.apply(database, resourceRoot);
    LoginProtocolMigration.apply(database, resourceRoot);
    InputCommandMigration.apply(database, resourceRoot);
    SessionValuesMigration.apply(database, resourceRoot);
    DungeonReturnMigration.apply(database);
    LoginConfigurationMigration.apply(database, resourceRoot);
    RoleProtocolMigration.apply(database, resourceRoot);
    ClassActorStatusMigration.apply(database, resourceRoot);
    MonsterExperienceMigration.apply(database, resourceRoot);
    StageProgressMigration.apply(database, resourceRoot);
    SkillActionsMigration.apply(database);
    LoginLifecycleMigration.apply(database);
    GuildMigration.apply(database, resourceRoot);
    LauncherMigration.apply(database);
    ensureHotQueryIndexes(database);
  }

  private static void prepareGameplayDefaults(Database database) {
    try (InputStream input = GameplayMigration.class.getResourceAsStream("/gameplay_defaults.sql")) {
      if (input == null) {
        throw new IllegalStateException("Missing gameplay_defaults.sql");
      }
      commitGameplayDefaults(database, new String(input.readAllBytes(), StandardCharsets.UTF_8));
    } catch (Exception failure) {
      throw new IllegalStateException("Gameplay configuration migration failed", failure);
    }
  }

  private static void commitGameplayDefaults(Database database, String schemaSql) throws Exception {
    try (var connection = database.open(); var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        applyStarterRows(connection, statement, schemaSql);
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    }
  }

  private static void applyStarterRows(Connection connection, Statement statement, String schemaSql)
      throws Exception {
    for (String text : Database.splitStatements(schemaSql)) {
      statement.execute(text);
    }

    seedStageDifficulty(connection);

    ensureTextColumn(connection, "character_progress", "tutorial_end_at");
    ensureTextColumn(connection, "character_quest", "quest_type");
    ensureTextColumn(connection, "character_quest_history", "quest_type");

    reconcileQuestTypeLabels(connection);
    registerSector01ReturnSegments(connection);
  }

  // Best effort: a failure in one optional index must not skip independent tables.
  static void ensureHotQueryIndexes(Database db) {
    String[][] specs =
        new String[][] {
          {"class_skill", "idx_class_skill_code_src", "class_code,source,sort_idx"},
          {"Skill", "idx_skill_owner_class", "OwnerClassType"},
          {"StageInfo", "idx_stageinfo_type", "StageType"},
          {"StageInfo", "idx_p22_stageinfo_identity", "Id,row_id"},
          {"Npc", "idx_npc_rank", "Rank"}
        };
    try (Connection connection = db.open()) {
      for (String[] spec : specs) {
        ensureOptionalIndex(connection, spec);
      }
    } catch (SQLException problem) {
      log.warn("Optional indexes unavailable; SQLite code {}", problem.getErrorCode());
    }
  }

  private static void ensureOptionalIndex(Connection connection, String[] spec) {
    try (Statement statement = connection.createStatement()) {
      ensureIndex(statement, spec[0], spec[1], spec[2]);
    } catch (SQLException problem) {
      log.warn("Optional index {} not created; SQLite code {}", spec[1], problem.getErrorCode());
    }
  }

  private record HotIndex(boolean unique, boolean partial, java.util.List<String> columns) {}

  private static HotIndex namedIndex(Statement statement, String table, String index)
      throws SQLException {
    String sql = "SELECT listed.[unique],listed.partial,entry.name "
        + "FROM pragma_index_list('" + table + "') listed JOIN pragma_index_info(listed.name) entry "
        + "WHERE listed.name='" + index + "' COLLATE NOCASE ORDER BY entry.seqno";
    try (var rows = statement.executeQuery(sql)) {
      if (!rows.next()) {
        return null;
      }
      boolean unique = rows.getBoolean(1);
      boolean partial = rows.getBoolean(2);
      var columns = new java.util.ArrayList<String>();
      do {
        String name = rows.getString(3);
        columns.add(name == null ? null : name.toLowerCase(java.util.Locale.ROOT));
      } while (rows.next());
      return new HotIndex(unique, partial, columns);
    }
  }

  private static void ensureIndex(Statement statement, String table, String index, String columns)
      throws SQLException {
    // All names are internal. Correct warm indexes skip table and CREATE probes.
    var wanted = java.util.Arrays.stream(columns.split(","))
        .map(name -> name.toLowerCase(java.util.Locale.ROOT)).toList();
    HotIndex existing = namedIndex(statement, table, index);
    if (existing != null && !existing.partial() && existing.columns().equals(wanted)) {
      return;
    }
    if (!hasIndexColumns(statement, table, wanted)) {
      return;
    }
    String create = "CREATE INDEX " + index + " ON \"" + table + "\"(" + columns + ")";
    if (existing == null) {
      // A foreign table or index with this name must not be silently treated as a successful index.
      statement.execute(create);
      return;
    }
    if (existing.unique()) {
      throw new SQLException("Incompatible unique index " + index + " left unchanged");
    }
    replaceOwnedIndex(statement, index, create);
  }

  private static boolean hasIndexColumns(Statement statement, String table, java.util.List<String> wanted)
      throws SQLException {
    var actual = new java.util.HashSet<String>();
    try (var rows = statement.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
      while (rows.next()) {
        actual.add(rows.getString("name").toLowerCase(java.util.Locale.ROOT));
      }
    }
    return actual.containsAll(wanted);
  }

  private static void replaceOwnedIndex(Statement statement, String index, String create)
      throws SQLException {
    // Repair only the named nonunique index on its expected table; preserve the old index if DDL fails.
    statement.execute("SAVEPOINT hot_index_repair");
    try {
      statement.execute("DROP INDEX " + index);
      statement.execute(create);
      statement.execute("RELEASE hot_index_repair");
    } catch (SQLException failure) {
      rollbackIndexRepair(statement, failure);
      throw failure;
    }
  }

  private static void rollbackIndexRepair(Statement statement, SQLException failure) {
    try {
      statement.execute("ROLLBACK TO hot_index_repair");
      statement.execute("RELEASE hot_index_repair");
    } catch (SQLException rollback) {
      failure.addSuppressed(rollback);
    }
  }

  private static void registerSector01ReturnSegments(Connection connection) {
    Object[][] objectArray =
        new Object[][] {
          {"Ep01Stage01", "Sector01", "pre", 213, 216},
          {"Ep01Stage01", "Sector01", "change", 217, 217},
          {"Ep01Stage01", "Sector01", "clock", 218, 218},
          {"Ep01Stage01", "Sector01", "spawn", 178, 187},
          {"Ep01Stage01", "Sector01", "tail", 165, 167},
          {"Ep01Stage02", "Sector01", "pre", 448, 449},
          {"Ep01Stage02", "Sector01", "change", 450, 450},
          {"Ep01Stage02", "Sector01", "clock", 451, 451},
          {"Ep01Stage02", "Sector01", "spawn", 374, 384},
          {"Ep01Stage02", "Sector01", "tail", 346, 348}
        };
    int segmentCount = 0;

    for (Object[] arguments : objectArray) {
      try (PreparedStatement insertSectorFrameSegment =
          connection.prepareStatement(
              ("INSERT OR REPLACE INTO sector_frame_segment(stage_id,sector_id,kind,fra"
                  + "me_lo,frame_hi,source) VALUES(?,?,?,?,?,?)"))) {
        insertSectorFrameSegment.setString(1, (String) arguments[0]);
        insertSectorFrameSegment.setString(2, (String) arguments[1]);
        insertSectorFrameSegment.setString(3, (String) arguments[2]);
        insertSectorFrameSegment.setInt(4, (Integer) arguments[3]);
        insertSectorFrameSegment.setInt(5, (Integer) arguments[4]);
        insertSectorFrameSegment.setString(6, "derived-sector01-return");
        insertSectorFrameSegment.executeUpdate();
        segmentCount++;
      } catch (Exception failure) {
        log.warn(
            "[Migrate] \u767b\u8bb0 Sector01 \u6bb5\u5931\u8d25 {}/{}: {}",
            new Object[] {arguments[0], arguments[1], failure.toString()});
      }
    }

    log.info(
        ("[Migrate] \u5df2\u767b\u8bb0 Sector01\uff08\u8fd4\u56de\u8d77\u59cb"
            + "\u6247\u533a\uff09\u6bb5\u7ed1\u5b9a {} \u884c"),
        segmentCount);
  }

  // Both identifiers are internal literals, never configuration or network data.
  private static void ensureTextColumn(Connection connection, String table, String column)
      throws java.sql.SQLException {
    try (Statement statement = connection.createStatement();
        var columns = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (columns.next()) {
        if (column.equalsIgnoreCase(columns.getString("name"))) {
          return;
        }
      }
    }
    try (Statement alterTable = connection.createStatement()) {
      alterTable.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " TEXT");
    }
  }

  private static void seedStageDifficulty(Connection connection) throws Exception {
    try (InputStream difficultyTsv =
            GameplayMigration.class.getResourceAsStream("/stage_difficulty_enum.tsv");
        PreparedStatement insertStageDifficultyEnum =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO stage_difficulty_enum(name,wire_value,source) VALUES(?,?,?)"); ) {
      if (difficultyTsv == null) {
        throw new IllegalStateException("Missing native stage difficulty enum");
      }

      for (String enumRow :
          new String(difficultyTsv.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
        if (enumRow.isBlank() || enumRow.startsWith("#") || enumRow.startsWith("name\t")) {
          continue;
        }

        String[] columns = enumRow.split("\t", 3);
        if (columns.length != 3) {
          throw new IllegalArgumentException("Invalid difficulty enum resource row");
        }

        insertStageDifficultyEnum.setString(1, columns[0]);
        insertStageDifficultyEnum.setInt(2, Integer.parseInt(columns[1]));
        insertStageDifficultyEnum.setString(3, columns[2]);
        insertStageDifficultyEnum.executeUpdate();
      }
    }
  }

  private static void reconcileQuestTypeLabels(Connection connection) throws Exception {
    try (var ddl = connection.createStatement()) {
      ddl.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT NOT NULL)");
      ddl.execute("""
          CREATE INDEX IF NOT EXISTS idx_quest_category_labels ON Quest(Category)
          WHERE Category IS NOT NULL AND Category<>''
          """);
    }
    // Keep administrator translations. A partly populated catalogue is not a completed migration.
    String fillMissing = """
        WITH categories(Category) AS MATERIALIZED (
          SELECT DISTINCT Category FROM Quest WHERE Category IS NOT NULL AND Category<>''
        )
        INSERT OR IGNORE INTO quest_category_zh(category,zh)
        SELECT c.Category, COALESCE(
            (SELECT l.zh FROM locale_text l WHERE l.key=?1||c.Category LIMIT 1),
            (SELECT l.zh FROM locale_text l WHERE l.key LIKE ?2||SUBSTR(c.Category,1,6)||?3 LIMIT 1),
            c.Category)
          FROM categories c
         WHERE NOT EXISTS (SELECT 1 FROM quest_category_zh z WHERE z.category=c.Category)
        """;
    try (var insert = connection.prepareStatement(fillMissing)) {
      insert.setString(1, "UiAs.Enum.QuestCategory.QuestCategory.");
      insert.setString(2, "UiAs.Enum.QuestCategory.QuestCategory.");
      insert.setString(3, "%");
      insert.executeUpdate();
    }

    String localizedTitleSql =
        "(SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON z.category=d.Category WHERE d.Id=%s ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml' THEN 0 WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, d.row_id LIMIT 1)";

    try (Statement backfillLabels = connection.createStatement()) {
      backfillLabels.execute(
          "UPDATE character_quest SET quest_type = "
              + String.format(localizedTitleSql, "character_quest.quest_id")
              + " WHERE quest_type IS NULL");
      backfillLabels.execute(
          "UPDATE character_quest_history SET quest_type = "
              + String.format(localizedTitleSql, "character_quest_history.quest_id")
              + " WHERE quest_type IS NULL");
    }
  }
}
