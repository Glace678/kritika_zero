/*
 * 【模块职责】按推荐等级筛选可进入的关卡候选。
 * 【上游入口与下游输出】GameContext 提供访问；selectableStages 读 StageInfo 的 STAGE 和 RecommandLevel。
 * 【线程模型与不变量】一次查询使用独立连接，按源 row_id 取候选；空或无法解析的等级定义仍放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测非 STAGE、无效区间和超出有效区间；候选不构成传送权限。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;

public final class PopStageDao {
  private final Database db;

  public PopStageDao(Database inputDb) {
    this.db = inputDb;
  }

  public List<String> selectableStages(int selectableStagesIndex) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement(
                  "SELECT DISTINCT Id, IFNULL(RecommandLevel,'') FROM StageInfo WHERE IFNULL(StageType,'')='STAGE' ORDER BY row_id");
          ResultSet rows = findStageInfo.executeQuery(); ) {
        while (rows.next()) {
          String text = rows.getString(1);
          if (text != null
              && !text.isBlank()
              && levelInRange(rows.getString(2), selectableStagesIndex)) {
            entries.add(text);
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5\u53ef\u8fdb\u5165\u5173\u5361\u5931\u8d25: level=" + selectableStagesIndex,
          failure);
    }
  }

  private static boolean levelInRange(String levelInRangeKey, int levelInRangeIndex) {
    if (!(levelInRangeKey != null && !levelInRangeKey.isBlank())) {
      return true;
    }

    int indexOf = levelInRangeKey.indexOf(40);
    int lastIndexOf = levelInRangeKey.lastIndexOf(41);
    if (indexOf >= 0 && lastIndexOf > indexOf) {
      String[] split = levelInRangeKey.substring(indexOf + 1, lastIndexOf).split(",");
      if (split.length < 2) {
        return true;
      } else {
        try {
          int number = Integer.parseInt(split[0].trim());
          int currentNumber = Integer.parseInt(split[1].trim());
          return levelInRangeIndex >= number && levelInRangeIndex <= currentNumber;
        } catch (NumberFormatException numberFormatException) {
          return true;
        }
      }
    } else {
      return true;
    }
  }
}
