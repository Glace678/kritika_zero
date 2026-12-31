// 【模块职责】普通公会邀请/拒绝的真实 SQLite 落盘、回滚和重试。
// 【上游入口】现有 Phase18GuildEquipmentParity 与独立临时库；不接触玩家数据及网络。
// 【不变量】正常邀请或拒绝只影响选中的合成角色，失败原行保留，已有成员规则不变。
// 【复核指南】所有失败由测试夹具写入触发器产生，不修改业务权限或原版数值。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;

public final class GuildInvitationStorageRegression {
  private GuildInvitationStorageRegression() {}

  public static void main(String[] args) throws Exception {
    runCase(Path.of(args[0]), args[1]);
  }

  static void run(Path root) throws Exception {
    Files.createDirectory(root);
    for (String mode : List.of("ordinary", "insert-ignore", "insert-rewrite", "update-ignore",
        "decline-ignore", "decline-recreate")) {
      runCase(root.resolve(mode + ".db"), mode);
    }
  }

  private static void runCase(Path file, String mode) throws Exception {
    try (var db = new Database(file.toString())) {
      seed(db);
      var guild = new GuildDao(db);
      checkLabels(guild);
      if (mode.startsWith("decline") || mode.startsWith("update")) {
        checkInvite(guild);
      }
      if (!mode.equals("ordinary")) {
        failWrite(db, guild, mode);
      }
      checkInvite(guild);
      var decline = answer(guild, false);
      check(decline.changed() && decline.result() == 8 && invitation(db) == 0, "normal decline");
      checkInvite(guild);
      var accepted = answer(guild, true);
      check(accepted.changed() && accepted.result() == 0 && guild.current(21).oid() == 1,
          "normal acceptance");
      check(invitation(db) == 0 && !answer(guild, true).changed(), "repeat must not change membership");
      check(scalar(db, "SELECT count(*) FROM guild_invitation WHERE guild_id=2 AND character_id=22") == 1,
          "other invitation changed");
      System.out.println("OWNED_GUILD_INVITATION " + mode + " normal retry and other guild intact");
    }
  }

  private static void checkLabels(GuildDao guild) {
    List<GuildDao.FloatingLabel> expected = List.of(
        new GuildDao.FloatingLabel("Guest", "", ""),
        new GuildDao.FloatingLabel("Owner", "Practice", "Leader"),
        new GuildDao.FloatingLabel("Novice", "Novice Hall", "Welcome"),
        new GuildDao.FloatingLabel("Other", "Other", "Other title"),
        new GuildDao.FloatingLabel("Novice", "Novice Hall", "Welcome"));
    check(guild.floatingLabels(List.of("Guest", "Owner", "Novice", "Missing", "Other", "Novice"))
        .equals(expected), "ordinary labels, missing name and novice override order");
  }

  private static void checkInvite(GuildDao guild) {
    var result = guild.invite(10, "Practice", "Owner", "Guest");
    check(result.changed() && result.result() == 0 && result.target() == 21, "normal invitation");
  }

  private static GuildDao.Change answer(GuildDao guild, boolean accepted) {
    return guild.acceptInvite(21, "Practice", 1, "Owner", 10, "Guest", accepted);
  }

  private static void failWrite(Database db, GuildDao guild, String mode) throws Exception {
    String trigger = switch (mode) {
      case "insert-ignore" -> "BEFORE INSERT ON guild_invitation WHEN new.character_id=21 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "insert-rewrite" -> "AFTER INSERT ON guild_invitation WHEN new.character_id=21 "
          + "BEGIN UPDATE guild_invitation SET created_at=-1 WHERE character_id=21; END";
      case "update-ignore" -> "BEFORE UPDATE ON guild_invitation WHEN old.character_id=21 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "decline-ignore" -> "BEFORE DELETE ON guild_invitation WHEN old.character_id=21 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "decline-recreate" -> "AFTER DELETE ON guild_invitation WHEN old.character_id=21 "
          + "BEGIN INSERT INTO guild_invitation VALUES(old.guild_id,old.character_id,old.inviter_id,old.created_at); END";
      default -> throw new IllegalArgumentException(mode);
    };
    String before = snapshot(db);
    sql(db, "CREATE TRIGGER unavailable_invitation " + trigger);
    boolean rejected = false;
    try {
      if (mode.startsWith("decline")) {
        answer(guild, false);
      } else {
        checkInvite(guild);
      }
    } catch (IllegalStateException failure) {
      rejected = failure.getCause() instanceof SQLException
          && failure.getCause().getMessage().startsWith("Guild invitation was not");
    }
    String after = snapshot(db);
    System.out.printf("OWNED_GUILD_INVITATION_FAULT %s rejected=%s same=%s%n",
        mode, rejected, before.equals(after));
    check(rejected && before.equals(after), "ordinary invitation wrote partial state or false success");
    sql(db, "DROP TRIGGER unavailable_invitation");
  }

  private static String snapshot(Database db) throws Exception {
    var result = new java.util.ArrayList<String>();
    try (var connection = db.open();
        var query = connection.createStatement();
        var rows = query.executeQuery("SELECT * FROM guild_invitation ORDER BY guild_id,character_id")) {
      while (rows.next()) {
        result.add("%d/%d/%d/%d".formatted(rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getLong(4)));
      }
    }
    return String.join(";", result);
  }

  private static long invitation(Database db) throws Exception {
    return scalar(db, "SELECT count(*) FROM guild_invitation WHERE guild_id=1 AND character_id=21");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var query = connection.createStatement();
        var rows = query.executeQuery(sql)) {
      check(rows.next(), "expected a fixture count");
      return rows.getLong(1);
    }
  }

  private static void seed(Database db) throws Exception {
    sql(db, "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,master_character_id,"
            + "level,capacity,novice,hidden,notice_title,notice_content,notice_writer,notice_time)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade,joined_at,title DEFAULT '')",
        "CREATE TABLE guild_application(guild_id INTEGER,character_id INTEGER)",
        "CREATE TABLE guild_invitation(guild_id INTEGER,character_id INTEGER,inviter_id INTEGER,created_at INTEGER,"
            + "PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name)",
        "CREATE TABLE guild_rule(key,value)",
        "INSERT INTO guild_rule VALUES('novice_name','Novice Hall')",
        "INSERT INTO game_guild VALUES(1,'Practice','',10,1,8,0,0,'','','',0),"
            + "(2,'Other','',20,1,8,0,0,'','','',0),(3,'HiddenNovice','',30,1,8,1,0,'','','',0)",
        "INSERT INTO game_character VALUES(10,'Owner'),(20,'Other'),(21,'Guest'),(22,'OtherGuest'),(30,'Novice')",
        "INSERT INTO guild_member VALUES(10,1,'MASTER',0,'Leader'),(20,2,'MASTER',0,'Other title'),"
            + "(30,3,'NORMAL',0,'Welcome')",
        "INSERT INTO guild_invitation VALUES(2,22,20,1)");
  }

  private static void sql(Database db, String... commands) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement()) {
      for (String command : commands) {
        query.execute(command);
      }
    }
  }

  private static void check(boolean okay, String message) {
    if (!okay) {
      throw new AssertionError(message);
    }
  }
}
