// 【模块职责】在角色登录或城镇刷新时只读拉取未投递工单回执，先发纯文本系统通知帧再在写事务内确认已投递。
// 【上游入口与下游输出】供登录或城镇刷新回调调用；读写 l014_petition_receipt 并输出 0x2DBC 系统公告帧，不触碰邮件系统。
// 【线程模型与不变量】无待投递回执时零写锁；按角色分片互斥序列化，先发包成功再在 WriteTxn.withFiveSecondWait 内按版本号标记 delivered_at，发包失败绝不吞消息。
// 【修改后的验证入口】运行 org.jfzr.expansion.L014GmWorkbenchAndReceiptTest 与 L014GmPetitionWorkbenchTest 验证回执投递与失败重试。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

/** Delivers pending GM petition receipts as plain-text S2C system notice frames without touching MailService. */
public final class L014PetitionReceiptNotifier {
  private static final String RECEIPT_SENDER_NAME = "GM";
  private static final int ANNONCE_TYPE_SYSTEM_GM = 2;
  private static final int MAX_NOTICE_NOTE_LENGTH = 200;
  private static final Object[] CHARACTER_DELIVERY_LOCKS = initStripedLocks(64);

  public record PendingReceipt(long ticketId, long characterId, String gmNote, long resolvedAt) {}

  public record ReceiptDelivery(
      long ticketId,
      long characterId,
      String gmNote,
      long resolvedAt,
      long deliveredAt,
      String noticeText,
      Packet frame) {}

  private record VersionedReceipt(
      PendingReceipt receipt, int revision, boolean hasRevisionColumn) {}

  private record SentReceipt(VersionedReceipt versioned, String noticeText, Packet frame) {}

  private L014PetitionReceiptNotifier() {}

  private static Object[] initStripedLocks(int count) {
    Object[] locks = new Object[count];
    for (int i = 0; i < count; i++) {
      locks[i] = new Object();
    }
    return locks;
  }

  private static Object lockForCharacter(long characterId) {
    return CHARACTER_DELIVERY_LOCKS[Math.floorMod(Long.hashCode(characterId), CHARACTER_DELIVERY_LOCKS.length)];
  }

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
      List<VersionedReceipt> rows = loadPendingVersionedRows(conn, characterId);
      List<PendingReceipt> result = new ArrayList<>(rows.size());
      for (VersionedReceipt row : rows) {
        result.add(row.receipt());
      }
      return List.copyOf(result);
    }
  }

  /**
   * Reads undelivered receipts without holding a DB write lock, sends each frame via frameSender,
   * and commits delivered_at inside WriteTxn only for receipts whose send succeeded.
   */
  public static List<ReceiptDelivery> deliverPendingReceipts(
      Database db, long characterId, Consumer<Packet> frameSender) throws SQLException {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid character id");
    }
    if (frameSender == null) {
      throw new IllegalArgumentException("frameSender must not be null");
    }
    if (db.isReadOnlySnapshot() || !hasPendingReceipt(db, characterId)) {
      return List.of();
    }
    synchronized (lockForCharacter(characterId)) {
      return deliverUnderCharacterLock(db, characterId, frameSender);
    }
  }

  private static List<ReceiptDelivery> deliverUnderCharacterLock(
      Database db, long characterId, Consumer<Packet> frameSender) throws SQLException {
    List<VersionedReceipt> pending = loadPendingReadOnly(db, characterId);
    if (pending.isEmpty()) {
      return List.of();
    }
    List<SentReceipt> sent = new ArrayList<>(pending.size());
    RuntimeException sendFailure = null;
    for (VersionedReceipt item : pending) {
      String noticeText = formatNoticeText(item.receipt().ticketId(), item.receipt().gmNote());
      Packet frame = buildPlainTextNoticeFrame(noticeText);
      try {
        frameSender.accept(frame);
      } catch (RuntimeException ex) {
        sendFailure = ex;
        break;
      }
      sent.add(new SentReceipt(item, noticeText, frame));
    }
    List<ReceiptDelivery> deliveries =
        sent.isEmpty() ? List.of() : commitDeliveredReceipts(db, sent, Instant.now().getEpochSecond());
    if (sendFailure != null) {
      throw sendFailure;
    }
    return deliveries;
  }

  /**
   * Builds a plain-text 0x2DBC (AnnonceSystem::WorldNoticeByUser) frame with all wire fields
   * explicitly populated (Type=2 SYSTEM_GM_NOTICE, PlayerID="GM", Level=1, TargetItemName=notice,
   * Result=0, LinkItemRdbSerial=0, Gold=0). See docs/expansion_wiring/L014_wiring.md for details.
   */
  public static Packet buildPlainTextNoticeFrame(String noticeText) {
    String safe = L014InputSanitizer.sanitizeText(noticeText, 240);
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("Type", ANNONCE_TYPE_SYSTEM_GM);
    values.put("PlayerID", RECEIPT_SENDER_NAME);
    values.put("Level", 1L);
    values.put("TargetItemName", safe);
    values.put("Result", 0);
    values.put("LinkItemRdbSerial", 0L);
    values.put("Gold", 0L);
    Packet built = P12BinaryWireCodec.encodeS2c(P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE, values);
    if (built != null) {
      return built;
    }
    Packet fallback = P12ProgressionMiscService.buildAnnoncePush(RECEIPT_SENDER_NAME, 1, safe);
    if (fallback != null) {
      return fallback;
    }
    PacketWriter pw = new PacketWriter().u32(ANNONCE_TYPE_SYSTEM_GM);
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

  private static List<VersionedReceipt> loadPendingReadOnly(Database db, long characterId)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (!L014PetitionStoreSupport.tableExists(conn, "l014_petition_receipt")) {
        return List.of();
      }
      return loadPendingVersionedRows(conn, characterId);
    }
  }

  private static List<ReceiptDelivery> commitDeliveredReceipts(
      Database db, List<SentReceipt> sent, long now) throws SQLException {
    List<ReceiptDelivery> deliveries = new ArrayList<>(sent.size());
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      for (SentReceipt item : sent) {
        PendingReceipt receipt = item.versioned().receipt();
        if (markDelivered(conn, receipt.ticketId(), item.versioned().revision(),
            item.versioned().hasRevisionColumn(), now) == 1) {
          deliveries.add(
              new ReceiptDelivery(
                  receipt.ticketId(),
                  receipt.characterId(),
                  receipt.gmNote(),
                  receipt.resolvedAt(),
                  now,
                  item.noticeText(),
                  item.frame()));
        }
      }
      tx.commit();
    }
    return List.copyOf(deliveries);
  }

  private static List<VersionedReceipt> loadPendingVersionedRows(Connection conn, long characterId)
      throws SQLException {
    boolean hasRevision =
        L014PetitionStoreSupport.columnExists(conn, "l014_petition_receipt", "revision");
    String sql =
        (hasRevision
                ? "SELECT ticket_id, character_id, gm_note, resolved_at, revision "
                : "SELECT ticket_id, character_id, gm_note, resolved_at, 1 ")
            + "FROM l014_petition_receipt "
            + "WHERE character_id=? AND delivered_at IS NULL "
            + "ORDER BY resolved_at ASC, ticket_id ASC";
    List<VersionedReceipt> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          PendingReceipt receipt =
              new PendingReceipt(
                  rs.getLong(1),
                  rs.getLong(2),
                  L014InputSanitizer.sanitizeText(
                      rs.getString(3), L014InputSanitizer.MAX_RESOLUTION_NOTE_LENGTH),
                  rs.getLong(4));
          rows.add(new VersionedReceipt(receipt, rs.getInt(5), hasRevision));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static int markDelivered(
      Connection conn, long ticketId, int revision, boolean hasRevisionColumn, long deliveredAt)
      throws SQLException {
    String sql =
        hasRevisionColumn
            ? "UPDATE l014_petition_receipt SET delivered_at=? "
                + "WHERE ticket_id=? AND delivered_at IS NULL AND revision=?"
            : "UPDATE l014_petition_receipt SET delivered_at=? "
                + "WHERE ticket_id=? AND delivered_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, deliveredAt);
      ps.setLong(2, ticketId);
      if (hasRevisionColumn) {
        ps.setInt(3, revision);
      }
      return ps.executeUpdate();
    }
  }
}
