// 【模块职责】在角色登录或城镇刷新时拉取未投递工单回执、事务内标记已投递并构建纯文本系统通知帧。
// 【上游入口与下游输出】供登录或城镇刷新回调调用；读写 l014_petition_receipt 并输出 S2C 系统公告帧，不触碰邮件系统。
// 【线程模型与不变量】无待投递回执时零写锁；投递前在 WriteTxn.withFiveSecondWait 内原子标记 delivered_at，保证绝不重发。
// 【修改后的验证入口】运行 org.jfzr.expansion.L014GmPetitionWorkbenchTest 验证回执投递、不重发与并发去重。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

/** Delivers pending GM petition receipts as plain-text S2C system notice frames without touching MailService. */
public final class L014PetitionReceiptNotifier {
  private static final String RECEIPT_SENDER_NAME = "GM";
  private static final int MAX_NOTICE_NOTE_LENGTH = 200;

  public record PendingReceipt(long ticketId, long characterId, String gmNote, long resolvedAt) {}

  public record ReceiptDelivery(
      long ticketId,
      long characterId,
      String gmNote,
      long resolvedAt,
      long deliveredAt,
      String noticeText,
      Packet frame) {}

  private L014PetitionReceiptNotifier() {}

  /** Write-free read of undelivered receipts for a character. */
  public static List<PendingReceipt> peekPendingReceipts(Database db, long characterId)
      throws SQLException {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid character id");
    }
    try (Connection conn = db.open()) {
      if (!L014PetitionStoreSupport.tableExists(conn, "l014_petition_receipt")) {
        return List.of();
      }
      return loadPendingRows(conn, characterId);
    }
  }

  /**
   * Atomically claims undelivered receipts for characterId, marks delivered_at inside WriteTxn,
   * and emits plain-text S2C system notice frames via frameSender after commit.
   */
  public static List<ReceiptDelivery> deliverPendingReceipts(
      Database db, long characterId, Consumer<Packet> frameSender) throws SQLException {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid character id");
    }
    if (db.isReadOnlySnapshot() || !hasPendingReceipt(db, characterId)) {
      return List.of();
    }
    long now = Instant.now().getEpochSecond();
    List<PendingReceipt> claimed = claimPendingInTransaction(db, characterId, now);
    if (claimed.isEmpty()) {
      return List.of();
    }
    List<ReceiptDelivery> deliveries = new ArrayList<>(claimed.size());
    for (PendingReceipt item : claimed) {
      String noticeText = formatNoticeText(item.ticketId(), item.gmNote());
      Packet frame = buildPlainTextNoticeFrame(noticeText);
      if (frameSender != null) {
        frameSender.accept(frame);
      }
      deliveries.add(
          new ReceiptDelivery(
              item.ticketId(),
              item.characterId(),
              item.gmNote(),
              item.resolvedAt(),
              now,
              noticeText,
              frame));
    }
    return List.copyOf(deliveries);
  }

  public static Packet buildPlainTextNoticeFrame(String noticeText) {
    String safe = L014InputSanitizer.sanitizeText(noticeText, 240);
    Packet built = P12ProgressionMiscService.buildAnnoncePush(RECEIPT_SENDER_NAME, 1, safe);
    if (built != null) {
      return built;
    }
    PacketWriter pw = new PacketWriter().u32(1);
    Phase9Wire.wide(pw, RECEIPT_SENDER_NAME);
    pw.u32(1);
    Phase9Wire.wide(pw, safe);
    pw.u32(0).u64(0L).u32(0);
    return new Packet(P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE, pw.toByteArray());
  }

  private static String formatNoticeText(long ticketId, String gmNote) {
    String safeNote = L014InputSanitizer.sanitizeText(gmNote, MAX_NOTICE_NOTE_LENGTH);
    return "[GM工单回执 #" + ticketId + "] " + safeNote;
  }

  private static boolean hasPendingReceipt(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open()) {
      if (!L014PetitionStoreSupport.tableExists(conn, "l014_petition_receipt")) {
        return false;
      }
      String sql =
          "SELECT 1 FROM l014_petition_receipt WHERE character_id=? AND delivered_at IS NULL LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
  }

  private static List<PendingReceipt> claimPendingInTransaction(
      Database db, long characterId, long now) throws SQLException {
    List<PendingReceipt> claimed = new ArrayList<>();
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      List<PendingReceipt> pending = loadPendingRows(conn, characterId);
      for (PendingReceipt item : pending) {
        if (markDelivered(conn, item.ticketId(), now) == 1) {
          claimed.add(item);
        }
      }
      tx.commit();
    }
    return claimed;
  }

  private static List<PendingReceipt> loadPendingRows(Connection conn, long characterId)
      throws SQLException {
    String sql =
        "SELECT ticket_id, character_id, gm_note, resolved_at "
            + "FROM l014_petition_receipt "
            + "WHERE character_id=? AND delivered_at IS NULL "
            + "ORDER BY resolved_at ASC, ticket_id ASC";
    List<PendingReceipt> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new PendingReceipt(
                  rs.getLong(1),
                  rs.getLong(2),
                  L014InputSanitizer.sanitizeText(
                      rs.getString(3), L014InputSanitizer.MAX_RESOLUTION_NOTE_LENGTH),
                  rs.getLong(4)));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static int markDelivered(Connection conn, long ticketId, long deliveredAt)
      throws SQLException {
    String sql =
        "UPDATE l014_petition_receipt SET delivered_at=? "
            + "WHERE ticket_id=? AND delivered_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, deliveredAt);
      ps.setLong(2, ticketId);
      return ps.executeUpdate();
    }
  }
}
