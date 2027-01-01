// 【模块职责】强制执行战令付费权益的当前赛季前缀绑定与非零未过期时间校验，阻断 R4 回退引入的 expires_at=0 及旧键跨赛季复用漏洞。
// 【上游入口与下游输出】供 BattlePassRewardService.hasActivePaidEntitlement 1 行替换接入，覆盖 0xF250、0x9ECF 与 0xF95E 同步链路；只读 p12_cashshop_entitlement。
// 【线程模型与不变量】无状态纯静态守卫胶囊，复用调用方 SQLite 连接；严格要求 product_key LIKE 'battle_pass:<season>:%' ESCAPE '\' 且 quantity > 0 且 expires_at > max(0, nowMillis)，非法入参或缺失表一律 fail-closed 返回 false。
// 【安全修改指南】修改后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L069_BattlePassZeroExpiryGuardTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;

/**
 * Red-team strict guard capsule for L069 battle-pass paid entitlement verification.
 *
 * <p>Restores the strict season-scoped, non-zero-expiry contract introduced in {@code 2513aa27e},
 * rejecting legacy unscoped keys ({@code battle_pass:<oid>}), bare season keys ({@code
 * battle_pass:<season>}), zero-expiry rows ({@code expires_at = 0}), expired rows, depleted rows,
 * and cross-season keys.
 */
public final class L069_BattlePassEntitlementStrictGuard {
  private static final String TABLE_ENTITLEMENT = "p12_cashshop_entitlement";
  private static final String KEY_PREFIX = "battle_pass:";

  private L069_BattlePassEntitlementStrictGuard() {}

  /**
   * Checks whether the character holds an active, strictly season-scoped, non-zero and unexpired
   * paid battle-pass entitlement in {@code p12_cashshop_entitlement}.
   *
   * @param conn active SQLite connection
   * @param characterId target character ID (must be positive)
   * @param seasonId active season ID (must be non-blank and free of ':')
   * @param nowMillis current epoch time in milliseconds
   * @return {@code true} only when a matching {@code battle_pass:<seasonId>:%} row has {@code
   *     quantity > 0} and {@code expires_at > Math.max(0L, nowMillis)}
   * @throws SQLException if querying SQLite fails
   */
  public static boolean hasActiveSeasonPaidEntitlement(
      Connection conn, long characterId, String seasonId, long nowMillis) throws SQLException {
    if (conn == null
        || characterId <= 0L
        || seasonId == null
        || seasonId.isBlank()
        || !TradeModels.tableExists(conn, TABLE_ENTITLEMENT)) {
      return false;
    }
    String cleanSeason = seasonId.trim();
    if (cleanSeason.indexOf(':') >= 0) {
      return false;
    }
    String escapedSeason = escapeLikeLiteral(cleanSeason);
    long minExpiresAt = Math.max(0L, nowMillis);
    String sql =
        "SELECT 1 FROM "
            + TABLE_ENTITLEMENT
            + " WHERE character_id = ? "
            + "AND product_key LIKE ? ESCAPE '\\' "
            + "AND quantity > 0 AND expires_at > ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, KEY_PREFIX + escapedSeason + ":%");
      ps.setLong(3, minExpiresAt);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static String escapeLikeLiteral(String raw) {
    return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }
}
