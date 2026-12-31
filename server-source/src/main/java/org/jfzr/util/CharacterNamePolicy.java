// 【模块职责】提供角色名敏感词过滤与 FixedNpcInfo NPC 重名（忽略大小写）校验的单一事实源策略。
// 【上游入口与下游输出】供 CharacterLifecycle（创角）与 P12TownRenameGivenNameService（改名/刻名）复用，只读查询 FixedNpcInfo。
// 【线程模型与不变量】无状态静态工具类，线程安全；静态表或列缺失时安全返回 false，不写入数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更词表或查询后运行 TownRenameAndEquipGivenNameRegression 与 CharacterNamePolicyAndCaseUniquenessRegression。
package org.jfzr.util;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Set;
import org.jfzr.economy.TradeModels;

public final class CharacterNamePolicy {
  private static final Set<String> BAD_WORDS =
      Set.of("gm", "admin", "administrator", "system", "官方", "客服", "管理员", "系统");

  private static final String NPC_TABLE = "FixedNpcInfo";
  private static final String NPC_NAME_COLUMN = "Name_cn";
  private static final String NPC_MATCH_SQL =
      "SELECT 1 FROM FixedNpcInfo WHERE LOWER(Name_cn) = LOWER(?) LIMIT 1";

  private CharacterNamePolicy() {}

  public static boolean containsBadWord(String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    String lower = name.toLowerCase(Locale.ROOT);
    for (String bad : BAD_WORDS) {
      if (lower.contains(bad)) {
        return true;
      }
    }
    return false;
  }

  public static boolean matchesNpcName(Connection connection, String candidate)
      throws SQLException {
    if (connection == null || candidate == null || candidate.isEmpty()) {
      return false;
    }
    if (!TradeModels.tableExists(connection, NPC_TABLE)
        || !TradeModels.columnExists(connection, NPC_TABLE, NPC_NAME_COLUMN)) {
      return false;
    }
    try (PreparedStatement ps = connection.prepareStatement(NPC_MATCH_SQL)) {
      ps.setString(1, candidate);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }
}
