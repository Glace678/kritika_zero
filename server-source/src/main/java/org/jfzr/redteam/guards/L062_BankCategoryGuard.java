/* 【模块职责】严格收敛仓库分类仅允许个人仓（0）与账号共享仓（1），并提供历史影子仓只读巡检助手。
 * 【上游入口与下游输出】供 BankLedgerRows.ownerKey 单行接线并覆盖 BankSync 全部 10 条 C2S 协议；只读巡检读取 p8_bank_account 与 p8_bank_item。
 * 【线程模型与不变量】无状态纯函数与单连接只读查询；category < 0 || category > 1 一律抛出 IllegalArgumentException("Invalid BankCategory: " + category)，绝不写入或另开连接。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 及 L062_BankCategoryFuzzTest、InventorySlotOverflowFuzzTest 回归。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * L062 fail-closed guard capsule for native BankCategory validation and shadow-bank auditing.
 *
 * <p>Native Kritika only implements two bank categories: personal character bank ({@code 0}) and
 * shared account bank ({@code 1}). Rejecting {@code category < 0 || category > 1} prevents clients
 * from lazily instantiating shadow shared-bank accounts ({@code 2, 3, 4}) via {@code
 * BankLedgerRows.ownerKey} / {@code loadOrInit}.
 */
public final class L062_BankCategoryGuard {
  public static final int PERSONAL_CATEGORY = 0;
  public static final int SHARED_CATEGORY = 1;
  public static final int MIN_SUPPORTED_CATEGORY = PERSONAL_CATEGORY;
  public static final int MAX_SUPPORTED_CATEGORY = SHARED_CATEGORY;

  private static final String TABLE_EXISTS_SQL =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
  private static final String SHADOW_ACCOUNT_AUDIT_SQL =
      "SELECT COUNT(*), COALESCE(SUM(gold), 0) FROM p8_bank_account WHERE category NOT IN (0, 1)";
  private static final String SHADOW_ITEM_COUNT_SQL =
      "SELECT COUNT(*) FROM p8_bank_item WHERE category NOT IN (0, 1)";

  /** Read-only audit summary of legacy shadow bank rows outside supported categories {@code 0..1}. */
  public record ShadowBankAudit(long shadowAccountRows, long shadowItemRows, long shadowGoldTotal) {
    public boolean hasShadowData() {
      return shadowAccountRows > 0L || shadowItemRows > 0L || shadowGoldTotal > 0L;
    }
  }

  private L062_BankCategoryGuard() {}

  /**
   * Returns {@code true} iff {@code category} is {@link #PERSONAL_CATEGORY} (0) or {@link
   * #SHARED_CATEGORY} (1).
   */
  public static boolean isSupportedCategory(int category) {
    return category >= MIN_SUPPORTED_CATEGORY && category <= MAX_SUPPORTED_CATEGORY;
  }

  /**
   * Single-line entry point for {@code BankLedgerRows.ownerKey} to enforce supported bank
   * categories.
   *
   * @return validated {@code category} ({@code 0} or {@code 1})
   * @throws IllegalArgumentException if {@code category < 0 || category > 1}
   */
  public static int requireSupportedCategory(int category) {
    if (!isSupportedCategory(category)) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }
    return category;
  }

  /**
   * Resolves the canonical owner-scope bank category ({@code 0} for personal character bank, {@code
   * 1} for shared account bank), rejecting all unsupported categories fail-closed.
   *
   * @return canonical category ({@code 0} or {@code 1})
   * @throws IllegalArgumentException if {@code category < 0 || category > 1}
   */
  public static int resolveOwnerCategory(int category) {
    return requireSupportedCategory(category);
  }

  /**
   * Read-only pre-deployment inspection helper that counts historical shadow rows ({@code category
   * NOT IN (0, 1)}) across {@code p8_bank_account} and {@code p8_bank_item}.
   */
  public static ShadowBankAudit countShadowBankAccounts(Connection connection) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    long accountRows = 0L;
    long goldTotal = 0L;
    if (tableExists(connection, "p8_bank_account")) {
      try (PreparedStatement query = connection.prepareStatement(SHADOW_ACCOUNT_AUDIT_SQL);
          ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          accountRows = rows.getLong(1);
          goldTotal = rows.getLong(2);
        }
      }
    }
    long itemRows = 0L;
    if (tableExists(connection, "p8_bank_item")) {
      try (PreparedStatement query = connection.prepareStatement(SHADOW_ITEM_COUNT_SQL);
          ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          itemRows = rows.getLong(1);
        }
      }
    }
    return new ShadowBankAudit(accountRows, itemRows, goldTotal);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(TABLE_EXISTS_SQL)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
