package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class GuildMigration {
  private GuildMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource")).toAbsolutePath().normalize();

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
      ) {
        var3.setAutoCommit(false);

        try {
          var4.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
          var4.execute(
            "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)"
          );
          var4.execute("CREATE INDEX IF NOT EXISTS idx_guild_member_guild ON guild_member(guild_id)");
          var4.execute(
            "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,inviter_id INTEGER NOT NULL,created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state TEXT NOT NULL CHECK(state IN ('JOINED','LEAVED')),updated_at INTEGER NOT NULL)"
          );
          NodeList var5 = QuestRulesDao.document(var2.resolve("Common/Database/GuildInfo.xml")).getElementsByTagName("GuildInfo");
          if (var5.getLength() != 1) {
            throw new IllegalStateException("Missing native GuildInfo configuration");
          }

          QuestRulesDao.Value var6 = QuestRulesDao.read((Element)var5.item(0));

          for (String var10 : new String[]{
            "DefaultMaxGuildMember",
            "CostToCreateGuild",
            "GuildCreatableLevel",
            "MaxGuildIdLength",
            "MaxPromotion",
            "MaxApplicantCount",
            "MaxNoticeTitle",
            "MaxNoticeContent"
          }) {
            seed(var3, var10, var6.value(var10), "GuildInfo.xml");
          }

          QuestRulesDao.Value var19 = var6.child("NoviceGuild");
          seed(var3, "novice_id", var19.value("GuildId"), "GuildInfo.xml/NoviceGuild");
          seed(var3, "novice_capacity", var19.value("MaxGuildMember"), "GuildInfo.xml/NoviceGuild");
          seed(var3, "novice_level", var19.value("DefaultLevel"), "GuildInfo.xml/NoviceGuild");
          seed(var3, "novice_name", locale(var3, var19.value("GuildName")), "GuildInfo.xml/NoviceGuild+locale_text");
          seed(var3, "novice_master", locale(var3, var19.value("GuildMasterName")), "GuildInfo.xml/NoviceGuild+locale_text");
          seed(var3, "novice_notice_title", locale(var3, var19.value("NoticeTitle")), "GuildInfo.xml/NoviceGuild+locale_text");
          seed(var3, "novice_notice_content", locale(var3, var19.value("NoticeDesc")), "GuildInfo.xml/NoviceGuild+locale_text");
          seed(var3, "novice_join_level", "1", "user/T10 (overrides client minimum 3)");
          seed(var3, "novice_leave_level", "50", "user/T10");

          try (PreparedStatement var20 = var3.prepareStatement(
              "INSERT OR IGNORE INTO game_guild(guild_id,level,capacity,novice,hidden,notice_title,notice_content,notice_writer) SELECT (SELECT value FROM guild_rule WHERE key='novice_id'),(SELECT value FROM guild_rule WHERE key='novice_level'),(SELECT value FROM guild_rule WHERE key='novice_capacity'),1,1,(SELECT value FROM guild_rule WHERE key='novice_notice_title'),(SELECT value FROM guild_rule WHERE key='novice_notice_content'),(SELECT value FROM guild_rule WHERE key='novice_master')"
            )) {
            var20.executeUpdate();
          }

          var4.execute("DELETE FROM guild_application WHERE guild_id IN (SELECT id FROM game_guild WHERE novice=1)");
          var4.execute("DELETE FROM guild_invitation WHERE guild_id IN (SELECT id FROM game_guild WHERE novice=1)");
          var4.execute(
            "INSERT OR IGNORE INTO character_novice_guild(character_id,state,updated_at) SELECT id,'LEAVED',strftime('%s','now') FROM game_character WHERE level>=CAST((SELECT value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER)"
          );
          var4.execute(
            "DELETE FROM guild_member WHERE guild_id IN (SELECT id FROM game_guild WHERE novice=1) AND character_id IN (SELECT id FROM game_character WHERE level>=CAST((SELECT value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER))"
          );
          var4.execute(
            "INSERT OR IGNORE INTO guild_member(character_id,guild_id,grade,joined_at) SELECT ch.id,g.id,'NORMAL',strftime('%s','now') FROM game_character ch JOIN game_guild g ON g.novice=1 WHERE ch.level>=CAST((SELECT value FROM guild_rule WHERE key='novice_join_level') AS INTEGER) AND ch.level<CAST((SELECT value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER) AND NOT EXISTS(SELECT 1 FROM character_novice_guild n WHERE n.character_id=ch.id AND n.state='LEAVED')"
          );
          var4.execute(
            "INSERT OR IGNORE INTO character_novice_guild(character_id,state,updated_at) SELECT m.character_id,'JOINED',strftime('%s','now') FROM guild_member m JOIN game_guild g ON g.id=m.guild_id AND g.novice=1"
          );
          var3.commit();
        } catch (Exception var15) {
          var3.rollback();
          throw var15;
        }
      }
    } catch (Exception var18) {
      throw new IllegalStateException("Guild migration failed", var18);
    }
  }

  private static void seed(Connection var0, String var1, String var2, String var3) throws Exception {
    if (var2 != null && !var2.isBlank()) {
      try (PreparedStatement var4 = var0.prepareStatement("INSERT OR IGNORE INTO guild_rule VALUES(?,?,?)")) {
        var4.setString(1, var1);
        var4.setString(2, var2);
        var4.setString(3, var3);
        var4.executeUpdate();
      }
    } else {
      throw new IllegalStateException("Missing guild rule " + var1);
    }
  }

  private static String locale(Connection var0, String var1) throws Exception {
    try (PreparedStatement var2 = var0.prepareStatement("SELECT zh FROM locale_text WHERE key=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (var3.next()) {
          return var3.getString(1);
        }
      }
    }

    throw new IllegalStateException("Missing guild locale " + var1);
  }
}
