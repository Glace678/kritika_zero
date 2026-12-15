/*
 * 【模块职责】初始化自动技能成长规则，并同步数据库中已存在角色的派生等级。
 * 【上游入口与下游输出】GameplayMigration 应用 skill_growth_defaults.sql，再对角色 ID 调 SkillGrowthDao.synchronize。
 * 【线程模型与不变量】建表、遍历和同步共用一个连接事务；任何角色同步异常会回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只在合成库测试已有角色与迁移失败；安装规则与客户端看到成长提示要分开验证。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import org.jfzr.data.dao.SkillGrowthDao;

public final class SkillGrowthMigration {
  private SkillGrowthMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        InputStream input =
            SkillGrowthMigration.class.getResourceAsStream("/skill_growth_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing automatic skill growth schema");
      }

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

        ArrayList entries = new ArrayList();

        try (ResultSet rows = statement.executeQuery("SELECT id FROM game_character")) {
          while (rows.next()) {
            entries.add(rows.getLong(1));
          }
        }

        for (long identifier : (java.lang.Iterable<Long>) (java.lang.Iterable<?>) (entries)) {
          SkillGrowthDao.synchronize(connection, identifier);
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate automatic skill growth failed", currentFailure);
    }
  }
}
