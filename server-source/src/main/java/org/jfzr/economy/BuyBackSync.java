package org.jfzr.economy;

import java.sql.SQLException;
import java.util.List;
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
    int owner = EconomySession.owner(ctx, clientSession, true);
    var receipt =
        new BuyBackService(ctx.database())
            .restore(
                owner,
                vendor(clientSession, npcSerial),
                ticket,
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
