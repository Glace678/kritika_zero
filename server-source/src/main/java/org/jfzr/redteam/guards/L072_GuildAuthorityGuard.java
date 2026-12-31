// 【模块职责】提供公会招募权限掩码判定、申请人查看权限判定与权限更新白名单校验的无状态防御胶囊。
// 【上游入口与下游输出】供次日热路径接入 GuildInvitations、GuildApplications 与 GuildExpeditionService；只读查询 guild_management_authority 表。
// 【线程模型与不变量】无共享可变状态，沿用调用方 SQLite 连接；MASTER 恒放行，无表或无行沿用默认副会长放行语义，非法 keyId 或越界 mask 恒拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更掩码位或白名单键后需同步核对 GuildGovernance 与 GuildExpeditionService，并运行 GuildWarBankFuzzTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public final class L072_GuildAuthorityGuard {
  public static final int AUTH_MASK_MASTER = 1;
  public static final int AUTH_MASK_MANAGER = 2;
  public static final int AUTH_MASK_NORMAL = 4;
  public static final int VALID_AUTH_MASK =
      AUTH_MASK_MASTER | AUTH_MASK_MANAGER | AUTH_MASK_NORMAL;

  public static final int AUTH_KEY_KICK = 1;
  public static final int AUTH_KEY_NOTICE = 2;
  public static final int AUTH_KEY_PROMOTION = 3;
  public static final int AUTH_KEY_RECRUIT = 4;
  public static final int AUTH_KEY_SIEGE = 5;
  public static final int AUTH_KEY_DISTRIBUTE_DIA = 6;
  public static final int AUTH_KEY_MEMO = 7;

  private static final String AUTHORITY_TABLE = "guild_management_authority";
  private static final String AUTHORITY_KEY_RECRUIT = "RECRUIT";
  private static final String SQL_HAS_TABLE =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name='" + AUTHORITY_TABLE + "'";
  private static final String SQL_SELECT_MASK =
      "SELECT granted_mask FROM "
          + AUTHORITY_TABLE
          + " WHERE guild_id=? AND authority_key=?";

  private L072_GuildAuthorityGuard() {}

  /**
   * 判定指定职级在目标公会中是否具备招募权限（与 GuildGovernance.hasAuthority(..., "RECRUIT", true) 语义一致）。
   */
  public static boolean canRecruit(Connection connection, long guildId, String grade)
      throws SQLException {
    if (grade == null || grade.isEmpty()) {
      return false;
    }
    if ("MASTER".equals(grade)) {
      return true;
    }
    if (connection == null || guildId <= 0L) {
      return false;
    }
    if (!hasAuthorityTable(connection)) {
      return "MANAGER".equals(grade);
    }
    Integer mask = readAuthorityMask(connection, guildId, AUTHORITY_KEY_RECRUIT);
    if (mask == null) {
      return "MANAGER".equals(grade);
    }
    int bit = gradeBit(grade);
    return bit != 0 && (mask & bit) != 0;
  }

  /**
   * 判定指定职级在目标公会中是否具备查看及接收待审申请人列表的权限，与招募权限共享同一 RECRUIT 契约。
   */
  public static boolean canViewApplicants(Connection connection, long guildId, String grade)
      throws SQLException {
    return canRecruit(connection, guildId, grade);
  }

  /**
   * 校验 OP_GUILD_UPDATE_AUTH 单条权限更新入参是否合法：
   * 1. keyId 仅允许白名单 1..7（KICK..MEMO）；
   * 2. mask 仅允许非负且只含已定义低三位（MASTER=1, MANAGER=2, NORMAL=4）；
   * 3. 下游硬编码拒绝 NORMAL 的 SIEGE(5) 与 DISTRIBUTE_DIA(6) 禁止写入 NORMAL 位（4）。
   */
  public static boolean validateAuthorityEntry(int keyId, int mask) {
    if (keyId < AUTH_KEY_KICK || keyId > AUTH_KEY_MEMO) {
      return false;
    }
    if (mask < 0 || (mask & ~VALID_AUTH_MASK) != 0) {
      return false;
    }
    if (isNormalRestrictedKey(keyId) && (mask & AUTH_MASK_NORMAL) != 0) {
      return false;
    }
    return true;
  }

  private static boolean isNormalRestrictedKey(int keyId) {
    return keyId == AUTH_KEY_SIEGE || keyId == AUTH_KEY_DISTRIBUTE_DIA;
  }

  private static boolean hasAuthorityTable(Connection connection) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(SQL_HAS_TABLE);
        ResultSet rows = query.executeQuery()) {
      return rows.next();
    }
  }

  private static Integer readAuthorityMask(
      Connection connection, long guildId, String authorityKey) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(SQL_SELECT_MASK)) {
      query.setLong(1, guildId);
      query.setString(2, authorityKey);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return rows.getInt(1);
      }
    }
  }

  private static int gradeBit(String grade) {
    if ("MANAGER".equals(grade)) {
      return AUTH_MASK_MANAGER;
    }
    if ("NORMAL".equals(grade)) {
      return AUTH_MASK_NORMAL;
    }
    return 0;
  }
}
