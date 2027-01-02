// 【模块职责】验证自有公会目录真实 SQLite 事务的规则及等级阈值写入和重复暖加载。
// 【上下游】原只读静态目录提供规则，新建隔离测试库接收普通 configure 调用。
// 【不变量】错误写入不发布目录；正常重试一次；同值暖加载不触发重复写。
// 【修改指南】只构造私有规则表，绝不使用玩家记录或原始数据库。
package org.jfzr.feature;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Path;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;

public final class GuildCatalogCommitRegression {
  private GuildCatalogCommitRegression() {}

  public static void main(String[] args) throws Exception {
    Path folder = Files.createDirectory(Path.of(args[0]));
    Path resources = Path.of(args[1]);
    String mode = args[2];
    var rules = AppearanceCatalog.load(resources);
    try (var db = new Database(folder.resolve("owned-guild.db").toString())) {
      schema(db);
      if ("warm".equals(mode)) {
        warm(db, rules);
      } else {
        rejectedWrite(db, rules, resources, mode);
      }
    }
  }

  /** Use the normal daily fatigue debit and guild XP trigger; do not write character membership, guild XP or level. */
  public static void earnThirdSiegeLevel(Database db, long host, long guildId, Path source) throws Exception {
    org.jfzr.data.SessionValuesMigration.apply(db, source.toString());
    var rules = AppearanceCatalog.load(source);
    try (var connection = db.open()) {
      SoloGuildProgress.schema(connection);
    }
    SoloGuildProgress.configure(db, rules);
    var noVip = new org.jfzr.data.dao.VipEffectsDao.Active(0, "", false, java.util.Map.of());
    var service = new org.jfzr.data.dao.SessionValuesDao(db);
    var guilds = new org.jfzr.data.dao.GuildDao(db);
    var day = java.time.LocalDate.of(2017, 1, 1);
    int cap = service.fatigue(host, noVip, day).baseMax();
    int target = rules.thresholds.get(2);
    require(target == 76500 && rules.fatigueXp == 1 && cap == 70, "authored rank 3 and ordinary daily cap");
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      int remaining = target - 1;
      while (remaining > 0) {
        int cost = Math.min(cap, remaining);
        require(org.jfzr.data.dao.SessionValuesDao.consumeFatigue(connection, host, noVip, day, cost),
            "legal daily fatigue spend");
        remaining -= cost;
        day = day.plusDays(1);
      }
      connection.commit();
      require(guilds.current(host).oid() == guildId && guilds.current(host).level() == 2,
          "one XP below the original rank-3 boundary");
      require(org.jfzr.data.dao.SessionValuesDao.consumeFatigue(connection, host, noVip, day, 1),
          "final ordinary fatigue point");
      connection.commit();
    }
    require(guilds.current(host).level() == 3
        && org.jfzr.testing.SqliteFixture.longOrMinusOne(db, "SELECT xp FROM p3_guild_xp WHERE gid=?", guildId) == target,
        "normal XP trigger reached rank 3 without a grant");
  }

  private static void schema(Database db) throws SQLException {
    sql(db, "CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),"
         + "fatigue INTEGER NOT NULL,sp INTEGER NOT NULL,skill TEXT NOT NULL)",
        "CREATE TABLE p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER NOT NULL UNIQUE)",
        "CREATE TABLE owned_write_count(value INTEGER NOT NULL)");
  }

  private static void warm(Database db, AppearanceCatalog rules) throws Exception {
    SoloGuildProgress.configure(db, rules);
    var before = snapshot(db);
    sql(db, "CREATE TRIGGER count_rule AFTER UPDATE ON p3_guild_rule BEGIN "
            + "INSERT INTO owned_write_count VALUES(1); END",
        "CREATE TRIGGER count_level AFTER UPDATE ON p3_guild_level BEGIN "
            + "INSERT INTO owned_write_count VALUES(1); END");
    SoloGuildProgress.configure(db, rules);
    int writes;
    try (var connection = db.open();
        var query = connection.createStatement();
        var rows = query.executeQuery("SELECT count(*) FROM owned_write_count")) {
      rows.next();
      writes = rows.getInt(1);
    }
    require(before.equals(snapshot(db)), "same source changed the persisted guild values");
    System.out.println("GUILD_WARM actual repeated UPDATE rows=" + writes);
    require(writes == 0, "warm guild catalog repeated unchanged writes");
    verifyRules(db, rules);
  }

  private static void rejectedWrite(Database db, AppearanceCatalog rules, Path resources,
      String mode) throws Exception {
    if (mode.endsWith("update")) {
      SoloGuildProgress.configure(db, AppearanceCatalog.load(resources));
      if (mode.startsWith("rule")) {
        sql(db, "UPDATE p3_guild_rule SET fatigue=fatigue+10");
      } else {
        sql(db, "UPDATE p3_guild_level SET threshold=threshold+1 WHERE level=2");
      }
    }
    var oldCatalog = SoloGuildProgress.catalog(db);
    var before = snapshot(db);
    installFault(db, mode, rules.thresholds.size());
    boolean rejected = false;
    try {
      SoloGuildProgress.configure(db, rules);
    } catch (SQLException failure) {
      require("Guild catalog readback differs".equals(failure.getMessage()),
          "unexpected actual SQL failure " + failure);
      rejected = true;
    }
    require(rejected && before.equals(snapshot(db)) && SoloGuildProgress.catalog(db) == oldCatalog,
        "guild catalog reported incomplete readback as success");
    sql(db, "DROP TRIGGER rewrite_guild");
    SoloGuildProgress.configure(db, rules);
    verifyRules(db, rules);
    require(SoloGuildProgress.catalog(db) == rules, "ordinary retry did not publish matching source");
    System.out.println("GUILD_READBACK " + mode + " rollback and normal retry");
  }

  private static void installFault(Database db, String mode, int lastLevel) throws SQLException {
    String action = switch (mode) {
      case "rule-insert", "rule-update" ->
          (mode.endsWith("insert") ? "INSERT" : "UPDATE") + " ON p3_guild_rule BEGIN "
              + "UPDATE p3_guild_rule SET fatigue=fatigue+1 WHERE id=NEW.id;";
      case "level-insert", "level-update" ->
          (mode.endsWith("insert") ? "INSERT" : "UPDATE") + " ON p3_guild_level WHEN NEW.level=2 BEGIN "
              + "UPDATE p3_guild_level SET threshold=threshold+1 WHERE level=NEW.level;";
      case "cross-insert" -> "INSERT ON p3_guild_level WHEN NEW.level=" + lastLevel
          + " BEGIN UPDATE p3_guild_rule SET skill='Changed' WHERE id=1;";
      default -> throw new IllegalArgumentException(mode);
    };
    sql(db, "CREATE TRIGGER rewrite_guild AFTER " + action + " END");
  }

  private static List<String> snapshot(Database db) throws SQLException {
    var values = new ArrayList<String>();
    try (var connection = db.open(); var query = connection.createStatement()) {
      try (var rows = query.executeQuery("SELECT fatigue,sp,skill FROM p3_guild_rule ORDER BY id")) {
        while (rows.next()) {
          values.add(rows.getLong(1) + ":" + rows.getLong(2) + ":" + rows.getString(3));
        }
      }
      try (var rows = query.executeQuery("SELECT level,threshold FROM p3_guild_level ORDER BY level")) {
        while (rows.next()) {
          values.add(rows.getInt(1) + ":" + rows.getLong(2));
        }
      }
    }
    return values;
  }

  private static void verifyRules(Database db, AppearanceCatalog rules) throws SQLException {
    var values = new ArrayList<String>();
    values.add(rules.fatigueXp + ":" + rules.spPerLevel + ":" + rules.soloPassive);
    for (int i = 0; i < rules.thresholds.size(); i++) {
      values.add((i + 1) + ":" + rules.thresholds.get(i));
    }
    require(values.equals(snapshot(db)), "persisted rules disagree with independently loaded XML");
  }

  private static void sql(Database db, String... statements) throws SQLException {
    try (var connection = db.open(); var query = connection.createStatement()) {
      for (String statement : statements) {
        query.execute(statement);
      }
    }
  }

}
