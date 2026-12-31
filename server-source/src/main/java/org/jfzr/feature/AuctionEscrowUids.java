// 恢复拍卖或邮件物品时分配不冲突的 UID，并同步同一事务里的托管元数据。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.exec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class AuctionEscrowUids {
  private AuctionEscrowUids() {}

  private static final Logger log = LoggerFactory.getLogger(AuctionEscrowUids.class);
  private static final String[] ESCROW_METADATA_SNAPSHOT_TABLES = {
    "economy_escrow_enchants",
    "economy_escrow_pity",
    "economy_escrow_dye",
    "economy_escrow_instance_status",
    "economy_escrow_jewel_sockets",
    "economy_escrow_star_engrave",
    "economy_escrow_star_engrave_pieces",
    "economy_escrow_base_status",
    "economy_escrow_dice_reforge"
  };

  static EscrowedItemSpec resolveAuctionUid(
      Connection conn, long listingId, EscrowedItemSpec spec) throws SQLException {
    EscrowedItemSpec resolved = TradeModels.reallocateUidIfColliding(conn, spec);
    if (resolved.itemUid() != spec.itemUid()) {
      int updated = exec(
          conn,
          "UPDATE auction_listings SET item_uid=? WHERE listing_id=?",
          resolved.itemUid(), listingId);
      if (updated != 1) {
        throw new IllegalStateException("Failed to reallocate colliding auction UID: " + listingId);
      }
      log.warn(
          "Reallocated colliding auction listing UID: listingId={} oldUid={} newUid={}",
          listingId, spec.itemUid(), resolved.itemUid());
    }
    return resolved;
  }

  static EscrowedItemSpec resolveAuctionUidForMail(
      Connection conn, long listingId, EscrowedItemSpec spec) throws SQLException {
    if (!TradeModels.mailHasHeldUid(conn, spec.itemUid())) {
      return spec;
    }
    long nextUid;
    do {
      nextUid = TradeModels.allocateSplitUid(conn);
    } while (isUidOccupiedForMail(conn, nextUid));
    rekeyEscrowMetadata(conn, spec.itemUid(), nextUid);
    int updated = exec(
        conn,
        "UPDATE auction_listings SET item_uid=? WHERE listing_id=?",
        nextUid, listingId);
    if (updated != 1) {
      throw new IllegalStateException("Failed to reallocate colliding auction mail UID: " + listingId);
    }
    log.warn(
        "Reallocated colliding auction mail UID: listingId={} oldUid={} newUid={}",
        listingId, spec.itemUid(), nextUid);
    return new EscrowedItemSpec(
        nextUid, spec.originUid(), spec.itemId(), spec.itemRowId(), spec.grade(),
        spec.durability(), spec.stackCount(), spec.enhanceLevel(), spec.optionChoice(),
        spec.tab(), spec.originSlot());
  }

  private static boolean isUidOccupiedForMail(Connection conn, long uid) throws SQLException {
    return TradeModels.inventoryHasUid(conn, uid)
        || TradeModels.mailHasHeldUid(conn, uid)
        || tableHasUid(conn, "trade_escrow_items",
            "SELECT 1 FROM trade_escrow_items WHERE item_uid=? AND state='HELD' LIMIT 1", uid)
        || tableHasUid(conn, "auction_listings",
            "SELECT 1 FROM auction_listings WHERE item_uid=? AND status='ACTIVE' LIMIT 1", uid)
        || hasEscrowMetadataSnapshot(conn, uid);
  }

  private static boolean hasEscrowMetadataSnapshot(Connection conn, long uid) throws SQLException {
    for (String table : ESCROW_METADATA_SNAPSHOT_TABLES) {
      if (tableHasUid(conn, table, "SELECT 1 FROM " + table + " WHERE item_uid=? LIMIT 1", uid)) {
        return true;
      }
    }
    return false;
  }

  private static void rekeyEscrowMetadata(Connection conn, long oldUid, long newUid)
      throws SQLException {
    for (String table : ESCROW_METADATA_SNAPSHOT_TABLES) {
      if (TradeModels.tableExists(conn, table)) {
        exec(conn, "UPDATE " + table + " SET item_uid=? WHERE item_uid=?", newUid, oldUid);
      }
    }
  }

  private static boolean tableHasUid(Connection conn, String table, String sql, long uid)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return false;
    }
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }
}
