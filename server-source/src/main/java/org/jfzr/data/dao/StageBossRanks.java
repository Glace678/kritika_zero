/* 【模块职责】读取基础和可选具名 NPC 阶位，判断同房换相是否还有首领。
 * 【上游入口与下游输出】供 StageInfoDao 读取已导入的静态 NPC 与阶段链。
 * 【线程模型与不变量】每个 DAO 只发布一次成功的不可变快照，不缓存房间状态。
 * 【安全修改指南】保留 NamedNpc 可选；用 StageBossRanksRegression 对照两种库。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.data.Database;

final class StageBossRanks {
  private static final String BASIC_RANKS =
      "SELECT Id FROM Npc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL";
  private static final String NAMED_RANKS =
      " UNION ALL SELECT Id FROM NamedNpc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL";
  private static final String REPLACEMENT = """
      SELECT 1
        FROM AdditionalNpcPopInfo i
        JOIN AdditionalNpcPopInfosType t ON i._parent_table='AdditionalNpcPopInfosType'
                                        AND i._parent_row_id=CAST(t.row_id AS TEXT)
        JOIN Sector s ON t._parent_table='Sector' AND t._parent_row_id=CAST(s.row_id AS TEXT)
        JOIN StageInfo stage ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(stage.row_id AS TEXT)
        JOIN PopGroupInfo g ON g._parent_table='AdditionalNpcPopInfo' AND g._parent_row_id=CAST(i.row_id AS TEXT)
        JOIN PopInfo p ON p._parent_table='PopGroupInfo' AND p._parent_row_id=CAST(g.row_id AS TEXT)
        WHERE stage.Id=? AND s.Id=? AND i.Condition_DestroyedNpcId=?
          AND (EXISTS(SELECT 1 FROM Npc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS')
      """;
  private static final String NAMED_REPLACEMENT =
      " OR EXISTS(SELECT 1 FROM NamedNpc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS')";

  private final Database db;
  private volatile RankIndex ranks;

  StageBossRanks(Database db) {
    this.db = db;
  }

  boolean isBoss(String npcId) {
    return npcId != null && index().ids().contains(npcId);
  }

  boolean replacementExists(String stageId, String sectorId, String npcId) {
    String optionalNamed = index().includesNamed() ? NAMED_REPLACEMENT : "";
    String sql = REPLACEMENT + optionalNamed + ") LIMIT 1";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      query.setString(2, sectorId);
      query.setString(3, npcId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read boss phase graph failed for " + stageId + "/" + sectorId, failure);
    }
  }

  private RankIndex index() {
    RankIndex current = ranks;
    return current != null ? current : loadIfNeeded();
  }

  private synchronized RankIndex loadIfNeeded() {
    if (ranks == null) {
      ranks = load();
    }
    return ranks;
  }

  private RankIndex load() {
    try (var connection = db.open()) {
      boolean includesNamed = hasNamedNpcs(connection);
      String query = includesNamed ? BASIC_RANKS + NAMED_RANKS : BASIC_RANKS;
      return new RankIndex(loadIds(connection, query), includesNamed);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read NPC ranks failed", failure);
    }
  }

  private static Set<String> loadIds(Connection connection, String query) throws SQLException {
    var ids = new HashSet<String>();
    try (var statement = connection.prepareStatement(query); var rows = statement.executeQuery()) {
      while (rows.next()) {
        ids.add(rows.getString(1));
      }
    }
    return Set.copyOf(ids);
  }

  private static boolean hasNamedNpcs(Connection connection) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type IN ('table','view') AND name='NamedNpc' COLLATE NOCASE";
    try (var query = connection.prepareStatement(sql); var rows = query.executeQuery()) {
      return rows.next();
    }
  }

  private record RankIndex(Set<String> ids, boolean includesNamed) {}
}
