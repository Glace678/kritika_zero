/* 【模块职责】初始化自动技能成长规则，并同步数据库中已存在角色的派生等级。
 * 【上游入口与下游输出】GameplayMigration 应用 skill_growth_defaults.sql，再对角色 ID 调 SkillGrowthDao.synchronize。
 * 【线程模型与不变量】建表、遍历和同步共用一个连接事务；任何角色同步异常会回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只在合成库测试已有角色与迁移失败；安装规则与客户端看到成长提示要分开验证。
 */

package org.jfzr.data;

import java.sql.Connection;
import java.util.ArrayList;
import org.jfzr.data.dao.SkillGrowthDao;

public final class SkillGrowthMigration {
  private SkillGrowthMigration() {}

  public static void apply(Database database) {
    InventoryStartupStep.SKILLS.apply(database);
  }

  static void populate(Connection connection) throws Exception {
    try (var statement = connection.createStatement()) {
      InventoryStartupStep.executeResource(
          statement, "/skill_growth_defaults.sql", "Missing automatic skill growth schema");
      var identifiers = new ArrayList<Long>();
      try (var rows = statement.executeQuery("SELECT id FROM game_character")) {
        while (rows.next()) {
          identifiers.add(rows.getLong(1));
        }
      }
      for (long identifier : identifiers) {
        SkillGrowthDao.synchronize(connection, identifier);
      }
    }
  }
}
