// 【模块职责】连接商人回购服务与背包、钱包显示。
// 【上游入口与下游输出】读取 BuyBackService 提供的报价和恢复回执，再从 character_inventory 回读物品。
// 【线程模型与不变量】按当前角色使用票据；无已恢复物品时不发布伪造定义。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查恢复后的格位、数量、装备选项和余额，不根据前端报价复算。

package org.jfzr.economy;

import java.sql.SQLException;
import java.util.List;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard.VerifiedEnvelope;
import org.jfzr.feature.*;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** Resolve the merchant from the current scene and publish only committed server inventory. */
public final class BuyBackSync {
  private static String vendor(Session clientSession, int npcSerial) {
    String name = clientSession.visibleNpc(npcSerial);
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("Merchant is not in this scene");
    }

    return name;
  }

  public static List<BuyBackService.Offer> list(
      GameContext ctx, Session clientSession, int npcSerial) throws SQLException {
    int owner = EconomySession.owner(ctx, clientSession, true);
    return new BuyBackService(ctx.database()).list(owner, vendor(clientSession, npcSerial));
  }

  public static BuyBackService.Restored restore(
      GameContext ctx, Session clientSession, int npcSerial, long ticket) throws Exception {
    return restore(ctx, clientSession, npcSerial, ticket, null);
  }

  static BuyBackService.Restored restore(
      GameContext ctx,
      Session clientSession,
      int npcSerial,
      long ticket,
      VerifiedEnvelope envelope)
      throws Exception {
    int owner = EconomySession.owner(ctx, clientSession, true);
    var receipt =
        new BuyBackService(ctx.database())
            .restore(
                owner,
                vendor(clientSession, npcSerial),
                ticket,
                envelope,
                (connection, item) -> {
                  try (var findCharacterInventory =
                      connection.prepareStatement(
                          "SELECT item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE character_id=? AND id=?")) {
                    findCharacterInventory.setLong(1, owner);
                    findCharacterInventory.setLong(2, item.instance());
                    try (var row = findCharacterInventory.executeQuery()) {
                      if (!row.next()) {
                        throw new SQLException("Restored instance absent in its transaction");
                      }

                      var data =
                          new FeatureDb.InvRow(
                              item.instance(),
                              item.slot(),
                              item.tab(),
                              row.getLong(1),
                              row.getString(2),
                              row.getInt(3),
                              false,
                              row.getString(4));
                      return new Receipt(
                          item, BackpackSender.buildCommittedDefinition(connection, data));
                    }
                  }
                });
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(clientSession, new Packet(60812, receipt.definition()));
      GoldSender.send(ctx, clientSession, receipt.item().wallet());
    }
    return receipt.item();
  }

  private record Receipt(BuyBackService.Restored item, byte[] definition) {}

  private BuyBackSync() {}
}
