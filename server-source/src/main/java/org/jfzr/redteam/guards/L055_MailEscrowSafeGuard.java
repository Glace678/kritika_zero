// 【模块职责】零冲突安全聚合角色非邮件托管与 track2_mail 未领资产邮件，规避 EscrowGuard 不可变列表 add 崩溃。
// 【上游入口与下游输出】供 CharacterDao 删角校验、L055 回归测试及次日停锁窗口接线复用；传入现有事务连接，返回不可变托管来源列表。
// 【线程模型与不变量】严格只读、不自开事务、不吞 SQLException；保持与 EscrowGuard 一致的空连接与 characterId<=0 校验契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】同步新增邮件资产子表后，须复跑 build.py 与 L055_EscrowMailCrashFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict safe escrow aggregation capsule (L055).
 *
 * <p>Avoids {@link UnsupportedOperationException} in {@link EscrowGuard#listActiveEscrowSources}
 * caused by mutating the immutable list returned by {@code collectActiveNonMailEscrowSources}.
 */
public final class L055_MailEscrowSafeGuard {
  public static final String MAIL_ESCROW_SOURCE = "track2_mail";

  private static final String SQL_MAIL_GOLD_OR_QTY =
      "SELECT 1 FROM track2_mail WHERE owner=? AND claimed=0 AND deleted=0 "
          + "AND (gold>0 OR quantity>0) LIMIT 1";
  private static final String SQL_MAIL_CURRENCY_META =
      "SELECT 1 FROM track2_mail t JOIN mail_currency_meta m ON m.mail_id=t.id "
          + "WHERE t.owner=? AND t.claimed=0 AND t.deleted=0 "
          + "AND (m.dia>0 OR m.quartz>0) LIMIT 1";
  private static final String SQL_MAIL_ATTACHMENTS =
      "SELECT 1 FROM track2_mail t JOIN mail_attachments a ON a.mail_id=t.id "
          + "WHERE t.owner=? AND t.claimed=0 AND t.deleted=0 AND a.state='HELD' LIMIT 1";

  private L055_MailEscrowSafeGuard() {}

  public static boolean hasActiveEscrowSafe(Connection conn, long characterId)
      throws SQLException {
    return !listActiveEscrowSourcesSafe(conn, characterId).isEmpty();
  }

  public static List<String> listActiveEscrowSourcesSafe(Connection conn, long characterId)
      throws SQLException {
    validateArgs(conn, characterId);
    List<String> result = new ArrayList<>(EscrowGuard.listActiveNonMailEscrowSources(conn, characterId));
    if (hasUnclaimedAssetMail(conn, characterId)) {
      result.add(MAIL_ESCROW_SOURCE);
    }
    return List.copyOf(result);
  }

  public static boolean hasUnclaimedAssetMail(Connection conn, long characterId)
      throws SQLException {
    validateArgs(conn, characterId);
    if (!TradeModels.tableExists(conn, MAIL_ESCROW_SOURCE)) {
      return false;
    }
    if (exists(conn, SQL_MAIL_GOLD_OR_QTY, characterId)) {
      return true;
    }
    if (TradeModels.tableExists(conn, "mail_currency_meta")
        && exists(conn, SQL_MAIL_CURRENCY_META, characterId)) {
      return true;
    }
    return TradeModels.tableExists(conn, "mail_attachments")
        && exists(conn, SQL_MAIL_ATTACHMENTS, characterId);
  }

  private static void validateArgs(Connection conn, long characterId) {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + characterId);
    }
  }

  private static boolean exists(Connection conn, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }
}
