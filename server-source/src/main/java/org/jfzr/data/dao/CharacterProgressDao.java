package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CharacterProgressDao {
  private static final Logger log = LoggerFactory.getLogger(CharacterProgressDao.class);
  private final Database db;

  public CharacterProgressDao(Database var1) {
    this.db = var1;
  }

  public CharacterProgressDao.Progress find(long var1) {
    try {
      CharacterProgressDao.Progress var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT character_id, enter_count, first_enter_at, tutorial_done, tutorial_stage, current_village, pending_guides, last_enter_at, tutorial_end_at FROM character_progress WHERE character_id = ?"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return null;
          }

          var6 = new CharacterProgressDao.Progress(
            var5.getLong(1),
            var5.getInt(2),
            var5.getString(3),
            var5.getInt(4) != 0,
            var5.getString(5),
            var5.getString(6),
            var5.getString(7),
            var5.getString(8),
            var5.getString(9)
          );
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb\u8fdb\u5ea6\u5931\u8d25: " + var1, var14);
    }
  }

  public void touchVillageOnLogin(long var1) {
    try (
      Connection var3 = this.db.open();
      PreparedStatement var4 = var3.prepareStatement("UPDATE character_progress SET last_enter_at=datetime('now') WHERE character_id=?");
    ) {
      var4.setLong(1, var1);
      var4.executeUpdate();
    } catch (Exception var11) {
      log.warn("[progress] \u767b\u5f55\u5237\u65b0\u57ce\u9547\u65f6\u95f4\u5931\u8d25: {}", var11.getMessage());
    }
  }

  public void touchVillageOnExit(long var1, String var3, boolean var4) {
    if (var1 > 0L) {
      try (Connection var5 = this.db.open()) {
        if (var4 && var3 != null && !var3.isBlank()) {
          try (PreparedStatement var6 = var5.prepareStatement("UPDATE character_progress SET current_village=? WHERE character_id=?")) {
            var6.setString(1, var3);
            var6.setLong(2, var1);
            var6.executeUpdate();
          }
        }
      } catch (Exception var13) {
        log.warn("[progress] \u9000\u51fa\u5199\u57ce\u9547\u5931\u8d25: {}", var13.getMessage());
      }
    }
  }

  public void recordVillageEnter(long var1, String var3) {
    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "INSERT INTO character_progress(character_id, enter_count, current_village, last_enter_at) VALUES(?, 1, ?, datetime('now')) ON CONFLICT(character_id) DO UPDATE SET enter_count = character_progress.enter_count + 1, current_village = excluded.current_village, last_enter_at = excluded.last_enter_at"
        );
      ) {
        var5.setLong(1, var1);
        var5.setString(2, var3 != null && !var3.isBlank() ? var3 : "Ep01Village01");
        var5.executeUpdate();

        try (PreparedStatement var6 = var4.prepareStatement(
            "UPDATE character_progress SET tutorial_done=1, tutorial_end_at=datetime('now') WHERE character_id=? AND tutorial_done=0 AND tutorial_end_at IS NULL"
          )) {
          var6.setLong(1, var1);
          if (var6.executeUpdate() > 0) {
            log.info(
              "[progress] \u2605\u7b2c\u4e00\u6b21\u8fdb\u5165\u6751\u5e84 \u21d2 \u6559\u7a0b\u5173\u7ed3\u675f\uff08character={} village={}\uff09",
              var1,
              var3
            );
          }
        }
      }
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bb0\u5f55\u8fdb\u6751\u5931\u8d25: " + var1, var15);
    }
  }

  public void upsert(long var1, String var3, String var4, boolean var5) {
    try {
      try (
        Connection var6 = this.db.open();
        PreparedStatement var7 = var6.prepareStatement(
          "INSERT INTO character_progress(character_id, current_village, tutorial_stage, tutorial_done) VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET current_village=excluded.current_village, tutorial_stage=excluded.tutorial_stage, tutorial_end_at = CASE WHEN excluded.tutorial_done=1 THEN COALESCE(character_progress.tutorial_end_at, datetime('now')) ELSE character_progress.tutorial_end_at END, tutorial_done=excluded.tutorial_done"
        );
      ) {
        var7.setLong(1, var1);
        var7.setString(2, var3);
        var7.setString(3, var4);
        var7.setInt(4, var5 ? 1 : 0);
        var7.executeUpdate();
      }
    } catch (Exception var14) {
      throw new IllegalStateException("\u5199\u8fdb\u5ea6\u5931\u8d25: " + var1, var14);
    }
  }

  public static record Progress(
    long characterId,
    int enterCount,
    String firstEnterAt,
    boolean tutorialDone,
    String tutorialStage,
    String currentVillage,
    String pendingGuides,
    String lastEnterAt,
    String tutorialEndAt
  ) {
  }
}
