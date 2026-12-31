// 【模块职责】为本地经济功能核验活跃会话的角色归属并发布库存变化。
// 【上游入口与下游输出】经济路由调用 owner；角色 DAO 通过登录与角色名复核，grants 发送库存定义。
// 【线程模型与不变量】账号与角色必须对应，要求城镇的入口还验证当前城镇及生命状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增调用应传正确城镇条件，测试换号后旧回执不串发。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.game.GameContext;
import org.jfzr.feature.*;
import org.jfzr.protocol.Packet;
import org.jfzr.session.*;

/**
 * Uses the authenticated game-channel login; the gateway's numeric account ID is not always copied.
 */
final class EconomySession {
  static int owner(GameContext ctx, Session session, boolean town) {
    return owner(ctx, session, town, true);
  }

  static int owner(GameContext ctx, Session session, boolean town, boolean requireSolo) {
    if ((requireSolo && !ctx.database().solo().enabled())
        || session == null
        || session.stage() != Stage.GAME
        || session.channel() == null
        || !session.channel().isActive()
        || session.characterId() <= 0
        || session.account() == null
        || session.account().isBlank()
        || (town && (!session.villageEntry() || session.combatPlayerHp() <= 0))) {
      throw new IllegalArgumentException(
          requireSolo
              ? "An authenticated local character is required"
              : "An authenticated character is required");
    }

    var selected = ctx.characters().findById(session.characterId());
    var owner =
        selected == null
            ? null
            : ctx.characters().findByLoginAndName(session.account(), selected.name());
    if (owner == null || owner.id() != session.characterId()
        || !isActiveCharacter(ctx, session.characterId())) {
      throw new IllegalArgumentException("No selected character");
    }

    return session.characterId();
  }

  private static boolean isActiveCharacter(GameContext ctx, int characterId) {
    try (Connection conn = ctx.database().open()) {
      String sql =
          "SELECT 1 FROM game_character WHERE id=?"
              + EconomyTransaction.activeCharacterClause(conn, "");
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setLong(1, characterId);
        try (ResultSet rows = stmt.executeQuery()) {
          return rows.next();
        }
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to verify active character: " + characterId, ex);
    }
  }

  static boolean same(Session session, int owner) {
    return session.channel().isActive() && session.characterId() == owner;
  }

  static void grants(
      GameContext ctx, Session clientSession, List<FeatureDb.InventoryChange> grants) {
    for (var change : grants) {
      ctx.sendPacket(clientSession, new Packet(60812, BackpackSender.buildAcquired(change)));
    }
  }

  private EconomySession() {}
}
