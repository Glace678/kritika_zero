// 【模块职责】按关卡阶段约束击杀及结算经验，并追踪任务经验解锁游标。
// 【上游入口与下游输出】MonsterExperienceDao 和 StageSettlementDao 调用，读取 gameplay_setting 与角色经验事件，更新 solo_quest_cursor。
// 【线程模型与不变量】使用调用方连接；游标推进须与相关经验操作一起提交，启用起点由 solo_track3_epoch 限制。
// 【安全修改指南（供人类与轻量 AI 阅读）】改经验条件同时覆盖重复触发、旧事件和等级上限，不补发未证经验。

package org.jfzr.balance;

import java.sql.*;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.launcher.ExperiencePolicy;

/** Local XP read model. Never write to imported XP/quest/reward tables. */
public final class SoloProgressionPolicy {
  private SoloProgressionPolicy() {}

  public static int maxLevel(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var currentRows =
            statement.executeQuery(
                "SELECT value FROM gameplay_setting WHERE key='progression.max_level'")) {
      if (!currentRows.next()) {
        throw new SQLException("Missing level cap");
      }
      String raw = currentRows.getString(1);
      if (raw == null || raw.isBlank()) {
        throw new SQLException("Invalid level cap: " + raw);
      }
      int cap;
      try {
        cap = Integer.parseInt(raw.trim());
      } catch (NumberFormatException ex) {
        throw new SQLException("Invalid level cap: " + raw, ex);
      }
      if (cap < 1) {
        throw new SQLException("Invalid level cap: " + raw);
      }
      return cap;
    }
  }

  /**
   * Inputs/results before the server's existing launch multiplier. Preserve the tutorial and
   * meaningful native rewards; limit one roll to 12.5% of a level. A stage more than four levels
   * behind never gains the catch-up subsidy.
   */
  public static long kill(
      long nativeBase,
      long needed,
      int level,
      int stage,
      int cap,
      int global,
      WorldTuning worldTuning) {
    if (global <= 0) {
      throw new IllegalArgumentException("Global XP multiplier must be positive");
    }
    if (worldTuning == null) {
      throw new IllegalArgumentException("World tuning must not be null");
    }
    if (needed <= 0) {
      throw new IllegalArgumentException("Required XP must be positive");
    }
    if (nativeBase <= 0 || level < 4 || level >= cap || stage < level - 4) {
      return nativeBase;
    }

    int killsPerLevel = worldTuning.kills(level);
    if (killsPerLevel <= 0) {
      throw new IllegalArgumentException("Kills per level must be positive");
    }
    long normal = Math.max(1, needed / (long) global / killsPerLevel);
    double gap = Math.clamp((stage - level + 5) / 5.0, 0.2, 1.25);
    long floor = Math.max(1, Math.round(normal * gap));
    long ceiling = Math.max(1, needed / (long) global / 8);
    return Math.max(1, Math.min(ceiling, Math.max(nativeBase, floor)));
  }

  /**
   * Scope boundary: QuestRuntimeDao owns submission. Settle its recorded completions on the next
   * eligible kill, inside the monster transaction. Never double-pay or alter its original award.
   */
  public static long dueOnKill(
      Connection connection, long role, int level, int stage, long base, WorldTuning tuning)
      throws Exception {
    if (base <= 0) {
      return base;
    }

    long needed = CharacterProgressionDao.required(connection, level);
    int cap = maxLevel(connection), launch = ExperiencePolicy.get(connection);
    if (launch <= 0) {
      throw new IllegalArgumentException("Global XP multiplier must be positive");
    }
    long result = kill(base, needed, level, stage, cap, launch, tuning);
    if (level >= cap) {
      return result;
    }

    // Journal positions delimit mode switches. A vanilla-era completion never earns this bonus.
    long floor = epochFloor(connection);
    long last = Math.max(floor, questCursor(connection, role, floor));
    QuestCompletion next = nextCompletion(connection, role, last);
    if (next == null) {
      return result;
    }
    int percent = questPercent(next.category(), tuning);
    if (percent > 0 && next.level() > 0) {
      long ref = CharacterProgressionDao.required(connection, Math.min(level, next.level()));
      long numerator = Math.multiplyExact(Math.min(needed, ref), (long) percent);
      long denominator = Math.multiplyExact(100L, (long) launch);
      result = Math.addExact(result, numerator / denominator);
    }
    advanceQuestCursor(connection, role, next.event());
    return result;
  }

  private static long epochFloor(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT floor_event FROM solo_track3_epoch WHERE id=1")) {
      if (!rows.next()) {
        throw new SQLException("Missing solo XP epoch");
      }
      return rows.getLong(1);
    }
  }

  private static long questCursor(Connection connection, long role, long absent) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT last_event FROM solo_quest_cursor WHERE character_id=?")) {
      query.setLong(1, role);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : absent;
      }
    }
  }

  private record QuestCompletion(long event, String category, int level) {}

  private static QuestCompletion nextCompletion(Connection connection, long role, long last)
      throws SQLException {
    String sql = """
        SELECT e.rowid,q.category,q.level FROM character_exp_event e LEFT JOIN quest_rule_definition q
        ON q.quest_id=substr(e.event_key,7,instr(substr(e.event_key,7),':')-1)
        WHERE e.character_id=? AND e.source='quest' AND e.rowid>? ORDER BY e.rowid LIMIT 1
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, role);
      query.setLong(2, last);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new QuestCompletion(rows.getLong(1), rows.getString(2), rows.getInt(3)) : null;
      }
    }
  }

  private static int questPercent(String category, WorldTuning tuning) {
    if ("MAIN".equals(category)) {
      return tuning.mainPercent();
    }
    if ("SIDE".equals(category) || "SUB".equals(category)) {
      return tuning.sidePercent();
    }
    return 0;
  }

  private static void advanceQuestCursor(Connection connection, long role, long event)
      throws SQLException {
    String sql = """
        INSERT INTO solo_quest_cursor(character_id,last_event) VALUES(?,?)
        ON CONFLICT(character_id) DO UPDATE SET last_event=excluded.last_event
        """;
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, role);
      insert.setLong(2, event);
      if (insert.executeUpdate() != 1 || questCursor(connection, role, Long.MIN_VALUE) != event) {
        throw new SQLException("Solo quest XP cursor was not persisted");
      }
    }
  }

  /**
   * A stage-band bridge is earned only through a normal, claimable clear. At most one level per
   * claim, and never beyond the actual recommended upper gate. Obsolete stages cannot be farmed.
   */
  public static void clear(
      Connection connection, long role, String run, String stage, int stageLevel) throws Exception {
    if (stageLevel < 4) {
      return;
    }
    // preserve the original tutorial/first unlock sequence
    var before = CharacterProgressionDao.state(connection, role);
    int level = before.level(), cap = maxLevel(connection);
    if (level >= cap || level < stageLevel - 1) {
      return;
    }

    int upper;
    try (var findStageInfo =
        connection.prepareStatement(
            "SELECT RecommandLevel FROM StageInfo WHERE Id=? AND StageType='STAGE' ORDER BY row_id LIMIT 1")) {
      findStageInfo.setString(1, stage);
      try (var rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        String band = rows.getString(1);
        if (band == null) {
          return;
        }

        var matcher = GATE.matcher(band);
        if (!matcher.matches()) {
          return;
        }

        int lower = Integer.parseInt(matcher.group(1));
        upper = Math.min(cap, Math.min(Integer.parseInt(matcher.group(2)), lower + 2));
        if (level < lower - 1 || level >= upper) {
          return;
        }
      }
    }
    boolean first;
    try (var findSoloClearIncome =
        connection.prepareStatement(
            "SELECT 1 FROM solo_clear_income WHERE character_id=? AND stage_id=? LIMIT 1")) {
      findSoloClearIncome.setLong(1, role);
      findSoloClearIncome.setString(2, stage);
      try (var rows = findSoloClearIncome.executeQuery()) {
        first = !rows.next();
      }
    }
    int launch = ExperiencePolicy.get(connection);
    if (launch <= 0) {
      throw new IllegalArgumentException("Global XP multiplier must be positive");
    }
    long remaining = CharacterProgressionDao.required(connection, level) - before.exp();
    if (remaining <= 0) {
      return;
    }

    // First run can bridge half the remaining bar; repeated on-level clears can finish just one
    // bar.
    long credit = first ? Math.addExact(remaining, 1L) / 2L : remaining;
    long base = Math.addExact(credit, (long) launch - 1L) / (long) launch;
    if (base > 0) {
      CharacterProgressionDao.grant(
          connection, role, "solo:clear:" + run, base, "SOLO_STAGE_BRIDGE");
    }
  }

  private static final java.util.regex.Pattern GATE =
      java.util.regex.Pattern.compile("\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*");

  public static void init(Connection connection, boolean enabled) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS solo_track3_epoch(id INTEGER PRIMARY KEY CHECK(id=1),enabled INTEGER NOT NULL,floor_event INTEGER NOT NULL)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS solo_quest_cursor(character_id INTEGER PRIMARY KEY,last_event INTEGER NOT NULL)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS solo_loot_pity(character_id INTEGER PRIMARY KEY,misses INTEGER NOT NULL CHECK(misses>=0))");
      boolean hasEvents;
      try (var currentRows =
          statement.executeQuery(
              "SELECT 1 FROM sqlite_master WHERE type='table' AND name='character_exp_event'")) {
        hasEvents = currentRows.next();
      }
      String max = hasEvents ? "(SELECT COALESCE(MAX(rowid),0) FROM character_exp_event)" : "0";
      statement.executeUpdate(
          "INSERT INTO solo_track3_epoch VALUES(1,"
              + (enabled ? 1 : 0)
              + ","
              + max
              + ") ON CONFLICT(id) DO UPDATE SET floor_event=CASE WHEN enabled!=excluded.enabled THEN excluded.floor_event ELSE floor_event END,enabled=excluded.enabled");
    }
  }
}
