// 【模块职责】在自造配置与独立 SQLite 中核对普通公会初建、重建和补列事务。
// 【上游入口与下游输出】既有公会回归编译此辅助类；单项启动输出旧红新绿。
// 【线程模型与不变量】数据库、XML、故障和记录全部在新的自有测试目录。
// 【安全修改指南】不启动游戏，不接触实际玩家存档或改写原始静态配置。
package org.jfzr.data.dao;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.DungeonReturnMigration;
import org.jfzr.data.GuildMigration;

public final class GuildMigrationStorageCases {
  private static final List<String> CASES =
      List.of("rule-ignore", "rule-change", "rule-remove", "novice-ignore", "novice-change");

  private static void sql(Database db, String... statements) throws Exception {
    try (var connection = db.open();
        var stmt = connection.createStatement()) {
      for (String text : statements) {
        stmt.execute(text);
      }
    }
  }

  private static int count(Database db, String query) throws Exception {
    try (var connection = db.open();
        var stmt = connection.createStatement();
        var rows = stmt.executeQuery(query)) {
      require(rows.next(), "fixture count");
      return rows.getInt(1);
    }
  }

  private static Path resources(Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve("owned-static/Common/Database"));
    Files.writeString(dir.resolve("GuildInfo.xml"), """
        <allm><GuildInfo>
          <DefaultMaxGuildMember value="9"/><CostToCreateGuild value="17"/>
          <GuildCreatableLevel value="7"/><MaxGuildIdLength value="12"/>
          <MaxPromotion value="23"/><MaxApplicantCount value="3"/>
          <MaxNoticeTitle value="14"/><MaxNoticeContent value="61"/>
          <MaxLevel value="3"/><XpTable><item value="0"/><item value="22500"/><item value="76500"/></XpTable>
          <ConnectionGainGuildXp value="10"/><SpentFatigueGainGuildXp value="1"/><SpGainPerLevelUp value="2"/>
          <Skills><item><Id value="owned-guild-skill"/></item></Skills>
          <NoviceGuild>
            <GuildId value="owned_training_guild"/><MaxGuildMember value="11"/>
            <DefaultLevel value="2"/><GuildName value="fixture-name"/>
            <GuildMasterName value="fixture-master"/><NoticeTitle value="fixture-title"/>
            <NoticeDesc value="fixture-notice"/>
          </NoviceGuild>
        </GuildInfo></allm>
        """);
    return root.resolve("owned-static");
  }

  private static void seed(Database db) throws Exception {
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER NOT NULL)",
        "INSERT INTO game_character VALUES(10,5),(20,70)");
    seedOwnedLocale(db);
  }

  private static void seedOwnedLocale(Database db) throws Exception {
    sql(db, "CREATE TABLE IF NOT EXISTS locale_text(key TEXT PRIMARY KEY,zh TEXT NOT NULL)",
        "INSERT INTO locale_text(key,zh) VALUES('fixture-name','name'),('fixture-master','master'),"
            + "('fixture-title','title'),('fixture-notice','notice')");
  }

  /** The ordinary guild service uses these authored prices/levels; this fixture grants no guild membership. */
  public static Path installOwnedGuildRules(Database db, Path root) throws Exception {
    seedOwnedLocale(db);
    Path resources = resources(root);
    GuildMigration.apply(db, resources.toString());
    Path directory = resources.resolve("Common/Database");
    Files.writeString(directory.resolve("GeneralInfo_CN.xml"), "<GeneralInfo><MaxFatigue value='70'/></GeneralInfo>");
    Files.writeString(directory.resolve("VipInfo.xml"), "<VipInfo><VipInfos/></VipInfo>");
    Files.writeString(directory.resolve("DirectPurchaseProductInfo.xml"), "<Shop><AvatarDyeInfos/></Shop>");
    Path dye = Files.createDirectory(directory.resolve("Item")).resolve("AvatarDyeColorInfo.xml");
    Files.writeString(dye, "<Root><AvatarDyeColorInfo><ColorInfoList><item><key value='0'/>"
        + "<value value='(1,1,1,1)'/></item></ColorInfoList></AvatarDyeColorInfo></Root>");
    return resources;
  }

  private static void setupFault(Database db, String mode) throws Exception {
    sql(db, "UPDATE guild_rule SET value='121' WHERE key='MaxApplicantCount'",
        "DELETE FROM guild_rule WHERE key='MaxNoticeTitle'");
    if (mode.startsWith("rule-")) {
      sql(db, "DELETE FROM guild_rule WHERE key='MaxPromotion'");
      String operation = switch (mode) {
        case "rule-ignore" -> "BEFORE INSERT ON guild_rule WHEN NEW.key='MaxPromotion'"
            + " BEGIN SELECT RAISE(IGNORE); END";
        case "rule-change" -> "AFTER INSERT ON guild_rule WHEN NEW.key='MaxPromotion'"
            + " BEGIN UPDATE guild_rule SET value='99' WHERE key=NEW.key; END";
        case "rule-remove" -> "AFTER INSERT ON guild_rule WHEN NEW.key='MaxPromotion'"
            + " BEGIN DELETE FROM guild_rule WHERE key=NEW.key; END";
        default -> throw new IllegalArgumentException(mode);
      };
      sql(db, "CREATE TRIGGER fixture_storage_fault " + operation);
      return;
    }
    sql(db, "DELETE FROM guild_member WHERE character_id=10",
        "DELETE FROM game_guild WHERE novice=1");
    String operation = switch (mode) {
      case "novice-ignore" -> "BEFORE INSERT ON game_guild WHEN NEW.novice=1"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "novice-change" -> "AFTER INSERT ON game_guild WHEN NEW.novice=1"
          + " BEGIN UPDATE game_guild SET guild_id='fixture-wrong' WHERE id=NEW.id; END";
      default -> throw new IllegalArgumentException(mode);
    };
    sql(db, "CREATE TRIGGER fixture_storage_fault " + operation);
  }

  private static List<Integer> state(Database db) throws Exception {
    return List.of(count(db, "SELECT count(*) FROM guild_rule"),
        count(db, "SELECT count(*) FROM game_guild"),
        count(db, "SELECT count(*) FROM guild_member"),
        count(db, "SELECT count(*) FROM character_novice_guild"),
        count(db, "SELECT seq FROM sqlite_sequence WHERE name='game_guild'"));
  }

  private static void normal(Database db) throws Exception {
    require(count(db, "SELECT count(*) FROM guild_rule WHERE key='MaxPromotion' AND value='23'") == 1,
        "authored ordinary promotion rule absent");
    require(count(db, "SELECT count(*) FROM guild_rule WHERE key='MaxNoticeTitle' AND value='14'") == 1,
        "authored ordinary title rule absent");
    require(count(db, "SELECT count(*) FROM guild_rule WHERE key='MaxApplicantCount' AND value='121'") == 1,
        "existing normal custom setting overwritten");
    require(count(db, "SELECT count(*) FROM game_guild WHERE guild_id='owned_training_guild' AND novice=1") == 1,
        "ordinary configured novice guild");
    require(count(db, "SELECT count(*) FROM guild_member WHERE character_id=10") == 1,
        "ordinary roster");
    require(count(db, "SELECT count(*) FROM character_novice_guild WHERE character_id=20 AND state='LEAVED'") == 1,
        "ordinary past novice state");
  }

  private static void fault(Path path, Path config, String mode) throws Exception {
    try (var db = new Database(path.toString())) {
      seed(db);
      GuildMigration.apply(db, config.toString());
      setupFault(db, mode);
      var before = state(db);
      boolean rejected = false;
      try {
        GuildMigration.apply(db, config.toString());
      } catch (IllegalStateException failure) {
        rejected = failure.getCause() instanceof SQLException;
      }
      require(rejected, "ordinary incomplete migration reported success: " + mode);
      require(state(db).equals(before), "ordinary partial repair not rolled back " + mode);
      require(count(db, "SELECT count(*) FROM guild_rule WHERE key='MaxNoticeTitle'") == 0,
          "untargeted repair must also roll back");
      sql(db, "DROP TRIGGER fixture_storage_fault");
      GuildMigration.apply(db, config.toString());
      normal(db);
      var repaired = state(db);
      GuildMigration.apply(db, config.toString());
      require(state(db).equals(repaired), "normal restart not idempotent");
      System.out.println("GUILD_BOOT_STORAGE " + mode + " rollback/retry/idempotency PASS");
    }
  }

  private static final List<String> RECONCILE_CASES = List.of("reconcile-graduate",
      "reconcile-application-ignore", "reconcile-invitation-ignore", "reconcile-graduate-ignore",
      "reconcile-member-delete", "reconcile-member-ignore", "reconcile-member-rewrite",
      "reconcile-joined-ignore", "reconcile-configured");

  private static void prepareReconciliation(Database db, boolean configuredOnly) throws Exception {
    sql(db, "INSERT INTO game_character VALUES(30,5),(40,5)",
        "INSERT INTO game_guild(guild_id,capacity) VALUES('ordinary_fixture',10)",
        "INSERT INTO guild_member(character_id,guild_id,grade,joined_at)"
            + " SELECT 40,id,'NORMAL',1 FROM game_guild WHERE guild_id='ordinary_fixture'",
        "INSERT INTO guild_application(guild_id,character_id,memo,created_at)"
            + " SELECT id,90,'ordinary',1 FROM game_guild",
        "INSERT INTO guild_invitation(guild_id,character_id,inviter_id,created_at)"
            + " SELECT id,90,40,1 FROM game_guild");
    if (!configuredOnly) {
      sql(db, "UPDATE game_character SET level=70 WHERE id=10");
    } else {
      sql(db, "INSERT INTO game_guild(id,guild_id,capacity,novice,hidden)"
          + " VALUES(0,'other_training_fixture',10,1,1)");
    }
  }

  private static String reconciliationFault(String mode) {
    return switch (mode) {
      case "reconcile-application-ignore" -> "BEFORE DELETE ON guild_application "
          + "WHEN OLD.guild_id=(SELECT id FROM game_guild WHERE novice=1) BEGIN SELECT RAISE(IGNORE); END";
      case "reconcile-invitation-ignore" -> "BEFORE DELETE ON guild_invitation "
          + "WHEN OLD.guild_id=(SELECT id FROM game_guild WHERE novice=1) BEGIN SELECT RAISE(IGNORE); END";
      case "reconcile-graduate-ignore" -> "BEFORE UPDATE ON character_novice_guild "
          + "WHEN NEW.character_id=10 AND NEW.state='LEAVED' BEGIN SELECT RAISE(IGNORE); END";
      case "reconcile-member-delete" -> "BEFORE DELETE ON guild_member WHEN OLD.character_id=10 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "reconcile-member-ignore" -> "BEFORE INSERT ON guild_member WHEN NEW.character_id=30 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "reconcile-member-rewrite" -> "AFTER INSERT ON guild_member WHEN NEW.character_id=30 "
          + "BEGIN UPDATE guild_member SET grade='BAD' WHERE character_id=30; END";
      case "reconcile-joined-ignore" -> "BEFORE INSERT ON character_novice_guild WHEN NEW.character_id=30 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static List<Integer> reconciliationSnapshot(Database db) throws Exception {
    return List.of(count(db, "SELECT count(*) FROM guild_application"),
        count(db, "SELECT count(*) FROM guild_invitation"),
        count(db, "SELECT count(*) FROM guild_member"),
        count(db, "SELECT count(*) FROM character_novice_guild"),
        count(db, "SELECT count(*) FROM character_novice_guild WHERE character_id=10 AND state='JOINED'"),
        count(db, "SELECT count(*) FROM guild_member WHERE character_id=10"),
        count(db, "SELECT count(*) FROM guild_member WHERE character_id=30"));
  }

  private static void expectReconciliationRollback(Database db, Path config, String mode) throws Exception {
    sql(db, "CREATE TRIGGER fixture_reconcile_fault " + reconciliationFault(mode));
    var before = reconciliationSnapshot(db);
    boolean rejected = false;
    try {
      GuildMigration.apply(db, config.toString());
    } catch (IllegalStateException failure) {
      rejected = failure.getCause() instanceof SQLException;
    }
    require(rejected, "ordinary novice reconciliation reported success: " + mode);
    require(reconciliationSnapshot(db).equals(before), "partial novice reconciliation escaped rollback");
    sql(db, "DROP TRIGGER fixture_reconcile_fault");
  }

  private static void verifyReconciliation(Database db, boolean configuredOnly) throws Exception {
    if (!configuredOnly) {
      require(count(db, "SELECT count(*) FROM character_novice_guild "
          + "WHERE character_id=10 AND state='LEAVED'") == 1,
          "graduated novice state not LEAVED");
      require(count(db, "SELECT count(*) FROM guild_member WHERE character_id=10") == 0,
          "graduated novice still a member");
    }
    require(count(db, "SELECT count(*) FROM guild_member m JOIN game_guild g ON g.id=m.guild_id"
        + " WHERE m.character_id=30 AND m.grade='NORMAL' AND g.guild_id='owned_training_guild'") == 1,
        "new novice did not join configured guild");
    require(count(db, "SELECT count(*) FROM character_novice_guild WHERE character_id=30 AND state='JOINED'") == 1,
        "new novice missing joined state");
    require(count(db, "SELECT count(*) FROM guild_member m JOIN game_guild g ON g.id=m.guild_id"
        + " WHERE m.character_id=40 AND g.guild_id='ordinary_fixture'") == 1,
        "ordinary member changed");
    require(count(db, "SELECT count(*) FROM guild_application") == 1
        && count(db, "SELECT count(*) FROM guild_invitation") == 1, "wrong pending-request cleanup");
  }

  private static void reconciliation(Path path, Path config, String mode) throws Exception {
    try (var db = new Database(path.toString())) {
      seed(db);
      GuildMigration.apply(db, config.toString());
      boolean configuredOnly = mode.equals("reconcile-configured");
      prepareReconciliation(db, configuredOnly);
      if (!mode.equals("reconcile-graduate") && !configuredOnly) {
        expectReconciliationRollback(db, config, mode);
      }
      GuildMigration.apply(db, config.toString());
      verifyReconciliation(db, configuredOnly);
      var after = reconciliationSnapshot(db);
      GuildMigration.apply(db, config.toString());
      verifyReconciliation(db, configuredOnly);
      require(reconciliationSnapshot(db).equals(after), "repeated novice reconciliation changed state");
      System.out.println("GUILD_BOOT_NOVICE " + mode + " durable transition/retry PASS");
    }
  }

  public static void dungeon(Path path) throws Exception {
    try (var db = new Database(path.toString())) {
      boolean missing = false;
      try {
        DungeonReturnMigration.apply(db);
      } catch (IllegalStateException failure) {
        missing = failure.getCause() instanceof IllegalStateException;
      }
      require(missing, "missing ordinary table was not refused");
      sql(db, "CREATE TABLE character_dungeon_entry(id INTEGER PRIMARY KEY, origin_x REAL)",
          "INSERT INTO character_dungeon_entry VALUES(9,12.25)");
      for (int attempt = 0; attempt < 3; attempt++) {
        DungeonReturnMigration.apply(db);
      }
      require(count(db, "SELECT count(*) FROM pragma_table_info('character_dungeon_entry')"
          + " WHERE name IN ('origin_sector','origin_x','origin_y','origin_z')") == 4,
          "partial ordinary schema not completed");
      require(count(db, "SELECT count(*) FROM character_dungeon_entry WHERE id=9 AND origin_x=12.25"
          + " AND origin_sector IS NULL AND origin_y IS NULL AND origin_z IS NULL") == 1,
          "existing authored position changed");
      System.out.println("DUNGEON_RETURN_SCHEMA ordinary partial and repeat PASS");
    }
  }

  private static void sourceLocale(Path path, Path config) throws Exception {
    Path dictionary = config.resolve("Common/Database/FontConfig_zh-Hans.txt");
    Files.writeString(dictionary, """
        tr "fixture-name" = "from-source-name"
        tr "fixture-master" = "from-source-master"
        tr "fixture-title" = "from-source-title"
        tr "fixture-notice" = "from-source-notice"
        """);
    try (var db = new Database(path.toString())) {
      seed(db);
      sql(db, "UPDATE locale_text SET zh='admin-name' WHERE key='fixture-name'",
          "DELETE FROM locale_text WHERE key<>'fixture-name'",
          "CREATE TRIGGER guild_locale_bad AFTER INSERT ON locale_text WHEN NEW.key='fixture-notice'"
              + " BEGIN UPDATE locale_text SET zh='wrong' WHERE key=NEW.key; END");
      try {
        GuildMigration.apply(db, config.toString());
        throw new AssertionError("rewritten required guild translation accepted");
      } catch (IllegalStateException failure) {
        require(failure.getCause() instanceof SQLException, "required translation write not diagnosed");
      }
      require(count(db, "SELECT count(*) FROM locale_text") == 1, "partial locale repair not rolled back");
      sql(db, "DROP TRIGGER guild_locale_bad");
      GuildMigration.apply(db, config.toString());
      GuildMigration.apply(db, config.toString());
      require(count(db, "SELECT count(*) FROM locale_text WHERE key='fixture-name' AND zh='admin-name'") == 1,
          "administrator translation changed");
      require(count(db, "SELECT count(*) FROM locale_text WHERE zh IN"
          + " ('from-source-master','from-source-title','from-source-notice')") == 3,
          "required original translations absent");
      require(count(db, "SELECT count(*) FROM guild_rule WHERE value IN"
          + " ('admin-name','from-source-master','from-source-title','from-source-notice')") == 4,
          "guild rules do not match stored original and administrator translations");
    }
    System.out.println("GUILD_BOOT_SOURCE_LOCALE missing original keys, rollback, retry, repeat PASS");
  }

  public static void run(Path root) throws Exception {
    Files.createDirectory(root);
    Path config = resources(root);
    for (String mode : CASES) {
      fault(root.resolve(mode + ".sqlite"), config, mode);
    }
    for (String mode : RECONCILE_CASES) {
      reconciliation(root.resolve(mode + ".sqlite"), config, mode);
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectory(Path.of(args[0]));
    if (args[1].equals("source-locale")) {
      sourceLocale(root.resolve("owned.sqlite"), resources(root));
      return;
    }
    if (args[1].equals("dungeon")) {
      dungeon(root.resolve("owned.sqlite"));
      return;
    }
    if (RECONCILE_CASES.contains(args[1])) {
      reconciliation(root.resolve("owned.sqlite"), resources(root), args[1]);
      return;
    }
    fault(root.resolve("owned.sqlite"), resources(root), args[1]);
  }
}
