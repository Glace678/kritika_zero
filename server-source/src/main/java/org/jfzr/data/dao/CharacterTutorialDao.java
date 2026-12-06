package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Set;
import org.jfzr.data.Database;

public final class CharacterTutorialDao {
  private final Database database;

  public CharacterTutorialDao(Database var1) {
    this.database = var1;
  }

  public CharacterTutorialDao.State state(long var1) {
    try {
      CharacterTutorialDao.State var30;
      try (Connection var3 = this.database.open()) {
        var3.setAutoCommit(false);

        try {
          boolean var4 = false;

          try (PreparedStatement var5 = var3.prepareStatement("SELECT tutorial_done FROM character_progress WHERE character_id=?")) {
            var5.setLong(1, var1);

            try (ResultSet var6 = var5.executeQuery()) {
              if (var6.next()) {
                var4 = var6.getInt(1) != 0;
              }
            }
          }

          LinkedHashSet var27 = new LinkedHashSet();
          LinkedHashSet var28 = new LinkedHashSet();

          try (
            Statement var7 = var3.createStatement();
            ResultSet var8 = var7.executeQuery("SELECT tutorial_id,enabled FROM tutorial_progress_marker ORDER BY tutorial_id");
          ) {
            while (var8.next()) {
              var27.add(var8.getString(1));
              if (var4 && var8.getInt(2) != 0) {
                var28.add(var8.getString(1));
              }
            }
          }

          try (PreparedStatement var29 = var3.prepareStatement("SELECT tutorial_id FROM character_tutorial_state WHERE character_id=? ORDER BY tutorial_id")) {
            var29.setLong(1, var1);

            try (ResultSet var31 = var29.executeQuery()) {
              while (var31.next()) {
                var28.add(var31.getString(1));
              }
            }
          }

          var3.commit();
          var30 = new CharacterTutorialDao.State(var4, Set.copyOf(var27), Set.copyOf(var28));
        } catch (Exception var24) {
          var3.rollback();
          throw var24;
        }
      }

      return var30;
    } catch (Exception var26) {
      throw new IllegalStateException("Read character tutorial state failed", var26);
    }
  }

  public void report(long var1, String var3) {
    if (var1 > 0L && var3 != null && !var3.isBlank() && var3.length() <= 1023 && var3.indexOf(0) < 0) {
      try {
        try (
          Connection var4 = this.database.open();
          PreparedStatement var5 = var4.prepareStatement("INSERT OR IGNORE INTO character_tutorial_state(character_id,tutorial_id) VALUES(?,?)");
        ) {
          var5.setLong(1, var1);
          var5.setString(2, var3);
          var5.executeUpdate();
        }
      } catch (SQLException var12) {
        throw new IllegalStateException("Save character tutorial report failed", var12);
      }
    } else {
      throw new IllegalArgumentException("Invalid character tutorial report");
    }
  }

  public Set<String> derivedMarkers(long var1) {
    CharacterTutorialDao.State var3 = this.state(var1);
    LinkedHashSet var4 = new LinkedHashSet<>(var3.markers());
    var4.retainAll(var3.managed());
    return Set.copyOf(var4);
  }

  public static record State(boolean tutorialDone, Set<String> managed, Set<String> markers) {
  }
}
