// 【模块职责】读取邮箱、元数据、已托管附件及石英余额。
// 【上游入口与下游输出】发送和领取逻辑传入当前 SQL 连接；返回持久化记录。
// 【线程模型与不变量】不另开事务；查找与写入均保持角色和邮件的归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对普通与已领取邮件、附件恢复槽和重复投递。
package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.economy.MailService.AttachmentItem;
import org.jfzr.economy.MailService.MailDetail;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.util.InventoryTabIndex;
import static org.jfzr.economy.MailService.DEFAULT_SENDER;

final class MailRows {
  private MailRows() {}

  static List<Message> visible(Connection inputConnection, long owner) throws SQLException {
    try (var findTrack =
        inputConnection.prepareStatement(
            "SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed "
                + "FROM track2_mail WHERE owner=? AND deleted=0 ORDER BY id DESC LIMIT 64")) {
      findTrack.setLong(1, owner);
      try (var rows = findTrack.executeQuery()) {
        var out = new ArrayList<Message>();
        while (rows.next()) {
          out.add(message(rows));
        }
        return List.copyOf(out);
      }
    }
  }

  static Long receipt(Connection connection, long owner, String key) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT mail_id FROM p4_mail_delivery WHERE owner=? AND source_key=?")) {
      query.setLong(1, owner);
      query.setString(2, key);
      try (var result = query.executeQuery()) {
        return result.next() ? result.getLong(1) : null;
      }
    }
  }

  static void recordDelivery(Connection connection, long owner, String key, long mailId)
      throws SQLException {
    String sql = "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(?,?,?)";
    if (EconomyTransaction.change(connection, sql, owner, key, mailId) != 1
        || !Objects.equals(receipt(connection, owner, key), mailId)) {
      throw new SQLException("Mail delivery receipt was not stored");
    }
  }

  static Message getAny(Connection connection, long owner, long id) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed FROM track2_mail
            WHERE owner=? AND id=?
            """)) {
      query.setLong(1, owner);
      query.setLong(2, id);
      try (var result = query.executeQuery()) {
        if (!result.next()) {
          throw new SQLException("Mail receipt has no matching delivery");
        }

        return message(result);
      }
    }
  }

  static void requireEscrowDelivery(Connection conn, long owner, long id, String title,
      String content, int gold, long dia, long quartz, String senderName, String kind,
      EscrowedItemSpec item) throws SQLException {
    Message saved = getAny(conn, owner, id);
    String itemId = item == null ? "" : item.itemId();
    int count = item == null ? 0 : item.stackCount();
    if (!saved.title().equals(title) || !saved.content().equals(content) || saved.gold() != gold
        || !saved.item().equals(itemId) || saved.count() != count) {
      throw new SQLException("Mail source key collision");
    }
    requireMailMeta(conn, id, 0L, senderName, dia, quartz, kind);
    // Claiming or deleting a mail does not erase its original attachment identity.
    List<EscrowedItemSpec> expected = item == null ? List.of() : List.of(item);
    if (!loadAttachments(conn, id, false).equals(expected)) {
      throw new SQLException("Mail source key collision: different attachments");
    }
  }

  static void requireKnownItem(Connection connection, String item) throws SQLException {
    try (var query = connection.prepareStatement("SELECT 1 FROM ItemInfo WHERE Id=? LIMIT 1")) {
      query.setString(1, item);
      try (var result = query.executeQuery()) {
        if (!result.next()) {
          throw new IllegalArgumentException("Unknown system attachment");
        }
      }
    }
  }

  static long insertMail(
      Connection connection,
      long owner,
      String title,
      String content,
      int gold,
      String item,
      int count)
      throws SQLException {
    return insertMailRow(connection, owner, title, content, gold, item, count, false);
  }

  static long insertSystemEscrowMail(
      Connection connection,
      long owner,
      String title,
      String content,
      int gold,
      String item,
      int count)
      throws SQLException {
    return insertMailRow(connection, owner, title, content, gold, item, count, true);
  }

  private static long insertMailRow(
      Connection connection,
      long owner,
      String title,
      String content,
      int gold,
      String item,
      int count,
      boolean allowSoftDeletedRecipient)
      throws SQLException {
    // Ordinary and system deliveries share negative milestones; original milestones are positive.
    long mailId;
    String recipientFilter = allowSoftDeletedRecipient ? "id=?" : "id=? AND delete_at IS NULL";
    String sql =
        "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) "
            + "SELECT id,(SELECT min(0,coalesce(min(milestone),0))-1 FROM track2_mail WHERE owner=?),"
            + "?,?,unixepoch(),?,?,? FROM game_character WHERE " + recipientFilter + " RETURNING id";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setString(2, title);
      statement.setString(3, content);
      statement.setInt(4, gold);
      statement.setString(5, item);
      statement.setInt(6, count);
      statement.setLong(7, owner);
      try (var result = statement.executeQuery()) {
        if (!result.next()) {
          String reason = allowSoftDeletedRecipient
              ? "System mail recipient does not exist"
              : "System mail recipient is not active";
          throw new IllegalArgumentException(reason);
        }

        mailId = result.getLong(1);
      }
    }
    Message saved = get(connection, owner, mailId);
    if (!saved.title().equals(title) || !saved.content().equals(content)
        || saved.gold() != gold || !saved.item().equals(item) || saved.count() != count
        || saved.read() || saved.claimed()) {
      throw new SQLException("New mail differs from its delivery");
    }
    return mailId;
  }

  static boolean characterExists(Connection connection, long characterId) throws SQLException {
    if (characterId <= 0L) {
      return false;
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM game_character WHERE id=? LIMIT 1")) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  static List<Message> loadUnclaimedMails(Connection connection, long owner) throws SQLException {
    var out = new ArrayList<Message>();
    String sql =
        "SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed "
            + "FROM track2_mail WHERE owner=? AND claimed=0 AND deleted=0 ORDER BY id ASC";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(message(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  static void require(long owner, long id) {
    if (owner <= 0 || id <= 0) {
      throw new IllegalArgumentException("Invalid mail owner or id");
    }
  }

  static Message get(Connection inputConnection, long owner, long id) throws SQLException {
    try (var findTrack =
        inputConnection.prepareStatement(
            "SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed FROM track2_mail WHERE owner=? AND id=? AND deleted=0")) {
      findTrack.setLong(1, owner);
      findTrack.setLong(2, id);
      try (var rows = findTrack.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No such mail");
        }
        return message(rows);
      }
    }
  }

  static Message message(ResultSet rows) throws SQLException {
    return new Message(
        rows.getLong(1),
        rows.getString(2),
        rows.getString(3),
        rows.getLong(4),
        rows.getInt(5),
        rows.getString(6),
        rows.getInt(7),
        rows.getInt(8) != 0,
        rows.getInt(9) != 0);
  }

  static MailDetail loadDetail(Connection conn, Message msg) throws SQLException {
    long senderId = 0L, dia = 0L, quartz = 0L;
    String senderName = DEFAULT_SENDER, mailKind = "SYSTEM";
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT sender_id,sender_name,dia,quartz,mail_kind FROM mail_currency_meta WHERE mail_id=?")) {
      stmt.setLong(1, msg.id());
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          senderId = rows.getLong(1);
          senderName = rows.getString(2);
          dia = rows.getLong(3);
          quartz = rows.getLong(4);
          mailKind = rows.getString(5);
        }
      }
    }
    var items = new ArrayList<AttachmentItem>();
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT item_uid,item_id,stack_count,grade,enhance_level,tab,origin_slot "
            + "FROM mail_attachments WHERE mail_id=? ORDER BY attach_id")) {
      stmt.setLong(1, msg.id());
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          items.add(new AttachmentItem(rows.getLong(1), rows.getString(2), rows.getInt(3),
              rows.getString(4), rows.getInt(5), rows.getInt(6), rows.getInt(7)));
        }
      }
    }
    return new MailDetail(msg, senderId, senderName, dia, quartz, mailKind, List.copyOf(items));
  }

  static long[] readMetaCurrencies(Connection conn, long mailId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT dia,quartz FROM mail_currency_meta WHERE mail_id=?")) {
      stmt.setLong(1, mailId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new long[] {rows.getLong(1), rows.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  static long[] readMetaSenderAndCurrencies(Connection conn, long mailId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT sender_id,dia,quartz FROM mail_currency_meta WHERE mail_id=?")) {
      stmt.setLong(1, mailId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next()
            ? new long[] {rows.getLong(1), rows.getLong(2), rows.getLong(3)}
            : new long[] {0L, 0L, 0L};
      }
    }
  }

  static void insertMailMeta(
      Connection conn, long mailId, long senderId, String senderName,
      long dia, long quartz, String mailKind) throws SQLException {
    String sql = """
        INSERT INTO mail_currency_meta(mail_id,sender_id,sender_name,dia,quartz,mail_kind)
        VALUES(?,?,?,?,?,?)
        """;
    if (EconomyTransaction.change(conn, sql, mailId, senderId, senderName, dia, quartz, mailKind) != 1) {
      throw new SQLException("Mail currency metadata was not stored");
    }
    requireMailMeta(conn, mailId, senderId, senderName, dia, quartz, mailKind);
  }

  private static void requireMailMeta(Connection conn, long mailId, long senderId,
      String senderName, long dia, long quartz, String mailKind) throws SQLException {
    try (var query = conn.prepareStatement("""
        SELECT sender_id,sender_name,dia,quartz,mail_kind FROM mail_currency_meta WHERE mail_id=?
        """)) {
      query.setLong(1, mailId);
      try (var row = query.executeQuery()) {
        if (!row.next() || row.getLong(1) != senderId || !senderName.equals(row.getString(2))
            || row.getLong(3) != dia || row.getLong(4) != quartz || !mailKind.equals(row.getString(5))) {
          throw new SQLException("Mail currency metadata differs from its delivery");
        }
      }
    }
  }

  static void insertAttachment(Connection conn, long mailId, EscrowedItemSpec s)
      throws SQLException {
    String sql = """
        INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,
          durability,stack_count,enhance_level,option_choice,tab,origin_slot,state)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'HELD')
        """;
    if (EconomyTransaction.change(conn, sql, mailId, s.itemUid(), s.originUid(), s.itemId(),
        s.itemRowId(), s.grade(), s.durability(), s.stackCount(), s.enhanceLevel(),
        s.optionChoice(), s.tab(), s.originSlot()) != 1) {
      throw new SQLException("Mail attachment was not stored");
    }
    try (var query = conn.prepareStatement("""
        SELECT item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,
          enhance_level,option_choice,tab,origin_slot FROM mail_attachments
        WHERE mail_id=? AND item_uid=? AND state='HELD'
        """)) {
      query.setLong(1, mailId);
      query.setLong(2, s.itemUid());
      try (var row = query.executeQuery()) {
        if (!row.next() || !s.equals(escrowedItem(row)) || row.next()) {
          throw new SQLException("Mail attachment differs from its original item");
        }
      }
    }
  }

  static long generatedRewardUid(Connection connection, long mailId) throws SQLException {
    var saved = loadAttachments(connection, mailId, false);
    if (saved.size() != 1 || saved.getFirst().itemUid() != saved.getFirst().originUid()) {
      throw new SQLException("System reward receipt has no unique generated attachment");
    }
    return saved.getFirst().itemUid();
  }

  static List<EscrowedItemSpec> loadHeldAttachments(Connection conn, long mailId)
      throws SQLException {
    return loadAttachments(conn, mailId, true);
  }

  private static List<EscrowedItemSpec> loadAttachments(Connection conn, long mailId,
      boolean heldOnly) throws SQLException {
    var out = new ArrayList<EscrowedItemSpec>();
    String state = heldOnly ? " AND state='HELD'" : "";
    String sql = "SELECT item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,"
        + "enhance_level,option_choice,tab,origin_slot FROM mail_attachments "
        + "WHERE mail_id=?" + state + " ORDER BY attach_id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, mailId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(escrowedItem(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  private static EscrowedItemSpec escrowedItem(ResultSet row) throws SQLException {
    return new EscrowedItemSpec(row.getLong(1), row.getLong(2), row.getString(3),
        row.getLong(4), row.getString(5), row.getDouble(6), row.getInt(7),
        row.getInt(8), row.getString(9), row.getInt(10), row.getInt(11));
  }

  static void markAttachmentsClaimed(Connection conn, long mailId, List<EscrowedItemSpec> expected)
      throws SQLException {
    String update = "UPDATE mail_attachments SET state='CLAIMED' WHERE mail_id=? AND state='HELD'";
    if (EconomyTransaction.change(conn, update, mailId) != expected.size()) {
      throw new SQLException("Not all mail attachments were marked claimed");
    }
    var saved = new ArrayList<Long>();
    try (var query = conn.prepareStatement("""
        SELECT item_uid FROM mail_attachments WHERE mail_id=? AND state='CLAIMED' ORDER BY attach_id
        """)) {
      query.setLong(1, mailId);
      try (var row = query.executeQuery()) {
        while (row.next()) {
          saved.add(row.getLong(1));
        }
      }
    }
    if (!saved.equals(expected.stream().map(EscrowedItemSpec::itemUid).toList())) {
      throw new SQLException("Mail attachment claim state differs from its receipt");
    }
  }

  static void markMetadataClaimed(Connection conn, long mailId) throws SQLException {
    String read = "SELECT claimed_at FROM mail_currency_meta WHERE mail_id=?";
    try (var query = conn.prepareStatement(read)) {
      query.setLong(1, mailId);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return; // Earlier plain system mail has no separate currency metadata.
        }
      }
      long expected = storeClaimTime(conn, mailId);
      try (var row = query.executeQuery()) {
        if (!row.next() || row.getLong(1) != expected || row.wasNull()) {
          throw new SQLException("Mail claim time differs from its receipt");
        }
      }
    }
  }

  private static long storeClaimTime(Connection conn, long mailId) throws SQLException {
    String sql = "UPDATE mail_currency_meta SET claimed_at=unixepoch() WHERE mail_id=? RETURNING claimed_at";
    try (var update = conn.prepareStatement(sql)) {
      update.setLong(1, mailId);
      try (var row = update.executeQuery()) {
        if (!row.next()) {
          throw new SQLException("Mail claim time was not stored");
        }
        return row.getLong(1);
      }
    }
  }

  static boolean isDeleted(Connection conn, long owner, long mailId) throws SQLException {
    try (var query = conn.prepareStatement("SELECT deleted FROM track2_mail WHERE owner=? AND id=?")) {
      query.setLong(1, owner);
      query.setLong(2, mailId);
      try (var row = query.executeQuery()) {
        return row.next() && row.getInt(1) == 1;
      }
    }
  }

  static long readQuartz(Connection conn, long owner) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT balance FROM character_currency_balance WHERE character_id=? AND asset='QUARTZ'")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static long adjustQuartz(Connection conn, long owner, long delta) throws SQLException {
    long current = readQuartz(conn, owner);
    long next = Math.addExact(current, delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Insufficient quartz or balance limit");
    }
    if (delta == 0L) {
      return current;
    }
    String sql = """
        INSERT INTO character_currency_balance(character_id,asset,balance) VALUES(?,'QUARTZ',?)
        ON CONFLICT(character_id,asset) DO UPDATE SET balance=excluded.balance
        """;
    if (EconomyTransaction.change(conn, sql, owner, next) != 1 || readQuartz(conn, owner) != next) {
      throw new SQLException("Mail quartz balance differs from its receipt");
    }
    return next;
  }

  static int resolveTabId(Connection conn, String tabName) throws SQLException {
    if (tabName == null || tabName.isBlank() || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return InventoryTabIndex.of(tabName);
    }
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT tab_value FROM inventory_tab_map WHERE code=? AND code<>'PENDING' LIMIT 1")) {
      stmt.setString(1, tabName.trim().toUpperCase(Locale.ROOT));
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          return rows.getInt(1);
        }
      }
    }
    return InventoryTabIndex.of(tabName);
  }

  static long findRestoredRowId(Connection conn, long owner, long uid) throws SQLException {
    String sql = "SELECT id FROM character_inventory WHERE character_id=? AND "
        + "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setLong(2, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Restored mail attachment missing");
        }
        return rows.getLong(1);
      }
    }
  }

  static int findRestoredSlot(Connection conn, long rowId) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT slot_index FROM character_inventory WHERE id=?")) {
      stmt.setLong(1, rowId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }
}
