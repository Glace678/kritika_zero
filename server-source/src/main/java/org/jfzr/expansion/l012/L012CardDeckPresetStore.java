// 【模块职责】封装 L012 多预设卡组表结构、槽位读写、悬空槽位过滤与 p9_card_deck_summary 镜像持久化 SQL。
// 【上下游】仅供同包 L012CardDeckPresetService 调用；复用调用方事务连接，不自行开启事务。
// 【线程模型与不变量】所有查询/写入在调用方连接上执行；只读查询严禁建表或写库。
// 【修改后的验证入口】运行 python3 server-source/build.py 与 org.jfzr.expansion.L012DeckPresetAndSynergyTest。
package org.jfzr.expansion.l012;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l012.L012CardDeckPresetService.PresetSlot;

/** SQL persistence helpers for {@link L012CardDeckPresetService}. */
final class L012CardDeckPresetStore {
  private static final String SUMMARY_REV_TRIGGER_INSERT = "p9_rev_card_deck_summary_INSERT";

  private L012CardDeckPresetStore() {}

  static void ensureSchema(Connection connection, int maxPresets, int maxDeckSlots)
      throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS l012_card_deck_preset_slot("
            + "account_id INTEGER NOT NULL,"
            + "preset_index INTEGER NOT NULL CHECK(preset_index>=0 AND preset_index<"
            + maxPresets
            + "),"
            + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
            + maxDeckSlots
            + "),"
            + "card_id TEXT NOT NULL,updated_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(account_id,preset_index,slot_index),"
            + "UNIQUE(account_id,preset_index,card_id))");
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS l012_card_deck_active_preset("
            + "account_id INTEGER PRIMARY KEY,"
            + "active_preset INTEGER NOT NULL DEFAULT 0 CHECK(active_preset>=0 AND active_preset<"
            + maxPresets
            + "),"
            + "updated_at INTEGER NOT NULL DEFAULT 0)");
    ensureLegacyMirrorTables(connection, maxDeckSlots);
  }

  private static void ensureLegacyMirrorTables(Connection connection, int maxDeckSlots)
      throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_card_deck_slot("
            + "account_id INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
            + maxDeckSlots
            + "),"
            + "card_id TEXT NOT NULL,updated_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(account_id,slot_index),UNIQUE(account_id,card_id))");
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_card_deck_summary("
            + "account_id INTEGER NOT NULL,stat_key TEXT NOT NULL,stat_value REAL NOT NULL,"
            + "is_static_stat INTEGER NOT NULL DEFAULT 0 CHECK(is_static_stat IN (0,1)),"
            + "PRIMARY KEY(account_id,stat_key))");
  }

  static void persistMirrorSummary(
      Connection connection,
      long accountId,
      List<PresetSlot> slots,
      L012CardSynergyCalculator.SynergyResult synergy)
      throws SQLException {
    int totalLevel = 0;
    int totalWins = 0;
    int totalDraws = 0;
    int totalLosses = 0;
    for (PresetSlot slot : slots) {
      totalLevel = Math.addExact(totalLevel, slot.level());
      totalWins = Math.addExact(totalWins, slot.wins());
      totalDraws = Math.addExact(totalDraws, slot.draws());
      totalLosses = Math.addExact(totalLosses, slot.losses());
    }
    exec(connection, "DELETE FROM p9_card_deck_summary WHERE account_id=?", accountId);
    writeMetric(connection, accountId, "equipped_count", slots.size(), 0);
    writeMetric(connection, accountId, "total_star_level", totalLevel, 0);
    writeMetric(connection, accountId, "total_wins", totalWins, 0);
    writeMetric(connection, accountId, "total_draws", totalDraws, 0);
    writeMetric(connection, accountId, "total_losses", totalLosses, 0);
    for (var entry : synergy.totalStats().entrySet()) {
      writeMetric(connection, accountId, entry.getKey(), entry.getValue(), 1);
    }
    if (tableExists(connection, "p3_status_revision")
        && tableExists(connection, "game_character")
        && !triggerExists(connection, SUMMARY_REV_TRIGGER_INSERT)) {
      exec(
          connection,
          "INSERT INTO p3_status_revision(character_id,revision)"
              + " SELECT ch.id,1 FROM game_character ch WHERE ch.account_id=?"
              + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1",
          accountId);
    }
  }

  static int ensureActivePresetRow(Connection connection, long accountId, long nowSec)
      throws SQLException {
    exec(
        connection,
        "INSERT OR IGNORE INTO l012_card_deck_active_preset(account_id,active_preset,updated_at)"
            + " VALUES(?,0,?)",
        accountId,
        nowSec);
    return readActivePresetOrDefault(connection, accountId);
  }

  static int readActivePresetOrDefault(Connection connection, long accountId) throws SQLException {
    String sql = "SELECT active_preset FROM l012_card_deck_active_preset WHERE account_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static List<PresetSlot> readPresetSlots(Connection connection, long accountId, int presetIndex)
      throws SQLException {
    if (!tableExists(connection, "RandomCardInfo")) {
      return List.of();
    }
    List<PresetSlot> out = new ArrayList<>();
    String sql =
        "SELECT s.preset_index, s.slot_index, s.card_id, c.count, c.level,"
            + " c.win_count, c.draw_count, c.lose_count"
            + " FROM l012_card_deck_preset_slot s JOIN account_login_card c"
            + " ON c.account_id=s.account_id AND c.card_id=s.card_id"
            + " WHERE s.account_id=? AND s.preset_index=? AND c.count>0"
            + " AND EXISTS (SELECT 1 FROM RandomCardInfo r WHERE r.Id=s.card_id)"
            + " ORDER BY s.slot_index";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, presetIndex);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new PresetSlot(
                  rs.getInt(1),
                  rs.getInt(2),
                  rs.getString(3),
                  rs.getInt(4),
                  rs.getInt(5),
                  rs.getInt(6),
                  rs.getInt(7),
                  rs.getInt(8)));
        }
      }
    }
    return List.copyOf(out);
  }

  static List<PresetSlot> readLegacyDeckSlots(Connection connection, long accountId)
      throws SQLException {
    List<PresetSlot> out = new ArrayList<>();
    String sql =
        "SELECT s.slot_index, s.card_id, c.count, c.level, c.win_count, c.draw_count, c.lose_count"
            + " FROM p9_card_deck_slot s JOIN account_login_card c"
            + " ON c.account_id=s.account_id AND c.card_id=s.card_id"
            + " WHERE s.account_id=? AND c.count>0 ORDER BY s.slot_index";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new PresetSlot(
                  0,
                  rs.getInt(1),
                  rs.getString(2),
                  rs.getInt(3),
                  rs.getInt(4),
                  rs.getInt(5),
                  rs.getInt(6),
                  rs.getInt(7)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static void writeMetric(
      Connection connection, long accountId, String key, double value, int isStaticStat)
      throws SQLException {
    exec(
        connection,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES(?,?,?,?)",
        accountId,
        key,
        value,
        isStaticStat);
  }

  static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  static long scalarLong(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean triggerExists(Connection connection, String triggerName)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=? LIMIT 1")) {
      ps.setString(1, triggerName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
