package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.jfzr.config.ServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameplayMigration {
  private static final Logger log = LoggerFactory.getLogger(GameplayMigration.class);

  private GameplayMigration() {
  }

  public static void apply(Database var0) {
    apply(var0, ServerConfig.load().resourceRoot());
  }

  public static void apply(Database var0, String var1) {
    try (InputStream var2 = GameplayMigration.class.getResourceAsStream("/gameplay_defaults.sql")) {
      if (var2 == null) {
        throw new IllegalStateException("Missing gameplay_defaults.sql");
      }

      String var3 = new String(var2.readAllBytes(), StandardCharsets.UTF_8);

      try (
        Connection var4 = var0.open();
        Statement var5 = var4.createStatement();
      ) {
        var4.setAutoCommit(false);

        try {
          for (String var7 : Database.splitStatements(var3)) {
            var5.execute(var7);
          }

          try (
            InputStream var31 = GameplayMigration.class.getResourceAsStream("/stage_difficulty_enum.tsv");
            PreparedStatement var35 = var4.prepareStatement("INSERT OR IGNORE INTO stage_difficulty_enum(name,wire_value,source) VALUES(?,?,?)");
          ) {
            if (var31 == null) {
              throw new IllegalStateException("Missing native stage difficulty enum");
            }

            for (String var11 : new String(var31.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
              if (!var11.isBlank() && !var11.startsWith("#") && !var11.startsWith("name\t")) {
                String[] var12 = var11.split("\t", 3);
                if (var12.length != 3) {
                  throw new IllegalArgumentException("Invalid difficulty enum resource row");
                }

                var35.setString(1, var12[0]);
                var35.setInt(2, Integer.parseInt(var12[1]));
                var35.setString(3, var12[2]);
                var35.executeUpdate();
              }
            }
          }

          ensureTextColumn(var4, "character_progress", "tutorial_end_at");
          ensureTextColumn(var4, "character_quest", "quest_type");
          ensureTextColumn(var4, "character_quest_history", "quest_type");

          boolean needQuestCat = true;
          try (Statement var32 = var4.createStatement()) {
            var32.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT NOT NULL)");
            try (var rs = var32.executeQuery("SELECT COUNT(*) FROM quest_category_zh")) {
              if (rs.next() && rs.getLong(1) > 0) needQuestCat = false;
            }
          }

          if (needQuestCat) {
            // Resolve the locale fallback once per distinct category, not once per quest row.
            try (PreparedStatement var33 = var4.prepareStatement(
                "WITH categories(Category) AS MATERIALIZED (SELECT DISTINCT Category FROM Quest WHERE Category IS NOT NULL AND Category<>?4) INSERT OR REPLACE INTO quest_category_zh(category, zh) SELECT d.Category, COALESCE((SELECT l.zh FROM locale_text l WHERE l.key=?1||d.Category LIMIT 1),(SELECT l.zh FROM locale_text l WHERE l.key LIKE ?2||SUBSTR(d.Category,1,6)||?3 LIMIT 1),d.Category) FROM categories d"
              )) {
              var33.setString(1, "UiAs.Enum.QuestCategory.QuestCategory.");
              var33.setString(2, "UiAs.Enum.QuestCategory.QuestCategory.");
              var33.setString(3, "%");
              var33.setString(4, "");
              var33.executeUpdate();
            }
          }

          String var34 = "(SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON z.category=d.Category WHERE d.Id=%s ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml' THEN 0 WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, d.row_id LIMIT 1)";

          try (Statement var36 = var4.createStatement()) {
            var36.execute("UPDATE character_quest SET quest_type = " + String.format(var34, "character_quest.quest_id") + " WHERE quest_type IS NULL");
            var36.execute("UPDATE character_quest_history SET quest_type = " + String.format(var34, "character_quest_history.quest_id") + " WHERE quest_type IS NULL");
          }

          registerSector01ReturnSegments(var4);
          var4.commit();
        } catch (Exception var26) {
          var4.rollback();
          throw var26;
        }
      }
    } catch (Exception var30) {
      throw new IllegalStateException("Gameplay configuration migration failed", var30);
    }

    StageLicenseRulesImporter.apply(var0, var1);
    ProgressionMigration.apply(var0, var1);
    QuestRulesMigration.apply(var0, var1);
    GuideQuestRulesMigration.apply(var0, var1);
    QuestAuxiliaryMigration.apply(var0, var1);
    PromotionMigration.apply(var0, var1);
    SkillGrowthMigration.apply(var0);
    DirectPurchaseMigration.apply(var0);
    InventoryCapacityMigration.apply(var0);
    PetInventoryMigration.apply(var0);
    EquipmentActionMigration.apply(var0);
    VipEffectsMigration.apply(var0, var1);
    ConsumableMigration.apply(var0, var1);
    StageCombatPowerMigration.apply(var0, var1);
    StageSettlementMigration.apply(var0, var1);
    NpcVitalMigration.apply(var0, var1);
    MonsterLootMigration.apply(var0, var1);
    MonsterLootCatalogMigration.apply(var0, var1);
    LoginProtocolMigration.apply(var0, var1);
    InputCommandMigration.apply(var0, var1);
    SessionValuesMigration.apply(var0, var1);
    DungeonReturnMigration.apply(var0);
    LoginConfigurationMigration.apply(var0, var1);
    RoleProtocolMigration.apply(var0, var1);
    ClassActorStatusMigration.apply(var0, var1);
    MonsterExperienceMigration.apply(var0, var1);
    StageProgressMigration.apply(var0, var1);
    SkillActionsMigration.apply(var0);
    LoginLifecycleMigration.apply(var0);
    GuildMigration.apply(var0, var1);
    LauncherMigration.apply(var0);
    ensureHotQueryIndexes(var0);
  }

  private static void ensureHotQueryIndexes(Database db) {
    String[][] specs = new String[][]{
      {"class_skill", "idx_class_skill_code_src", "class_code,source,sort_idx"},
      {"Skill", "idx_skill_owner_class", "OwnerClassType"},
      {"StageInfo", "idx_stageinfo_type", "StageType"},
      {"Npc", "idx_npc_rank", "Rank"}
    };
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      for (String[] sp : specs) {
        try (var trs = st.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='" + sp[0] + "'")) {
          if (!trs.next()) continue;
        }
        var cols = new java.util.HashSet<String>();
        try (var prs = st.executeQuery("PRAGMA table_info(\"" + sp[0] + "\")")) {
          while (prs.next()) cols.add(prs.getString("name"));
        }
        boolean ok = true;
        for (String col : sp[2].split(",")) {
          if (!cols.contains(col)) { ok = false; break; }
        }
        if (ok) {
          st.execute("CREATE INDEX IF NOT EXISTS " + sp[1] + " ON \"" + sp[0] + "\"(" + sp[2] + ")");
        }
      }
    } catch (Exception ignored) {
      // Optional performance indexes; never block startup on stripped test schemas.
    }
  }

  private static void registerSector01ReturnSegments(Connection var0) {
    Object[][] var1 = new Object[][]{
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
    int var2 = 0;

    for (Object[] var6 : var1) {
      try (PreparedStatement var7 = var0.prepareStatement(
          "INSERT OR REPLACE INTO sector_frame_segment(stage_id,sector_id,kind,frame_lo,frame_hi,source) VALUES(?,?,?,?,?,?)"
        )) {
        var7.setString(1, (String)var6[0]);
        var7.setString(2, (String)var6[1]);
        var7.setString(3, (String)var6[2]);
        var7.setInt(4, (Integer)var6[3]);
        var7.setInt(5, (Integer)var6[4]);
        var7.setString(6, "derived-sector01-return");
        var7.executeUpdate();
        var2++;
      } catch (Exception var12) {
        log.warn("[Migrate] \u767b\u8bb0 Sector01 \u6bb5\u5931\u8d25 {}/{}: {}", new Object[]{var6[0], var6[1], var12.toString()});
      }
    }

    log.info("[Migrate] \u5df2\u767b\u8bb0 Sector01\uff08\u8fd4\u56de\u8d77\u59cb\u6247\u533a\uff09\u6bb5\u7ed1\u5b9a {} \u884c", var2);
  }

  // Both identifiers are internal literals, never configuration or network data.
  private static void ensureTextColumn(Connection c, String table, String column) throws java.sql.SQLException {
    try (Statement s = c.createStatement(); var columns = s.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (columns.next()) if (column.equalsIgnoreCase(columns.getString("name"))) return;
    }
    try (Statement s = c.createStatement()) { s.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " TEXT"); }
  }
}
