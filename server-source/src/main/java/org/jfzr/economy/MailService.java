// 【模块职责】维护普通角色邮件、里程碑及附件领取。
// 【上游入口与下游输出】MailSync 调用，按角色访问 track2_mail，领取后返回钱包和物品变化。
// 【线程模型与不变量】普通发送和领取分别与自己的金币账本分录、里程碑记录在同一事务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试重复领取、错误角色和背包满，勿将打开邮件等同领取。

package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.MilestoneMailJournal;
import org.jfzr.economy.zenith.OrdinaryMailJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import org.jfzr.util.InventoryTabIndex;

/** Local and cross-player mailbox storage with atomic currency and item escrow. */
public final class MailService {
  public record Message(
      long id,
      String title,
      String content,
      long sentAt,
      int gold,
      String item,
      int count,
      boolean read,
      boolean claimed) {}

  public record Claim(long wallet, List<FeatureDb.InventoryChange> grants) {}

  public record AttachmentSpec(int tab, int slotIndex, int count) {}

  public record AttachmentSpecByName(String inventoryTab, int slotIndex, int count) {}

  public record AttachmentItem(
      long itemUid,
      String itemId,
      int stackCount,
      String grade,
      int enhanceLevel,
      int tab,
      int originSlot) {}

  public record MailDetail(
      Message message,
      long senderId,
      String senderName,
      long dia,
      long quartz,
      String mailKind,
      List<AttachmentItem> attachments) {}

  public record SendResult(long mailId, long goldAfter, long diaAfter, long quartzAfter) {}

  public record ClaimDetail(
      long gold, long dia, long quartz, List<FeatureDb.InventoryChange> grants) {}

  private record Gift(int level, String title, int gold, int stones) {}

  private static final List<Gift> GIFTS =
      List.of(
          new Gift(3, "初次通关补给", 90, 1),
          new Gift(10, "成长补给", 300, 2),
          new Gift(30, "冒险者补给", 900, 4));
  private static final String MILESTONE_CONTENT = "这是本地单人冒险的里程碑补给。";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final String DEFAULT_SENDER = "冒险者协会";
  private final Database db;

  public MailService(Database db) {
    this.db = db;
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS mail_currency_meta ("
              + "mail_id INTEGER PRIMARY KEY REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "sender_id INTEGER NOT NULL DEFAULT 0,"
              + "sender_name TEXT NOT NULL DEFAULT '冒险者协会',"
              + "dia INTEGER NOT NULL DEFAULT 0 CHECK(dia>=0),"
              + "quartz INTEGER NOT NULL DEFAULT 0 CHECK(quartz>=0),"
              + "mail_kind TEXT NOT NULL DEFAULT 'SYSTEM', claimed_at INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS mail_attachments ("
              + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "mail_id INTEGER NOT NULL REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL,"
              + "stack_count INTEGER NOT NULL CHECK(stack_count>0),"
              + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT,"
              + "tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL,"
              + "state TEXT NOT NULL CHECK(state IN ('HELD','CLAIMED','RETURNED')))");
      stmt.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS ux_mail_attach_held_uid "
              + "ON mail_attachments(item_uid) WHERE state='HELD'");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_currency_balance ("
              + "character_id INTEGER NOT NULL, asset TEXT NOT NULL,"
              + "balance INTEGER NOT NULL CHECK(balance>=0), PRIMARY KEY(character_id,asset))");
    }
  }

  private int ensure(Connection inputConnection, long owner) throws SQLException {
    if (!db.solo().enabled()) {
      return 0;
    }

    int granted = 0;
    for (Gift currentGift : GIFTS) {
      granted +=
          EconomyTransaction.change(
              inputConnection,
              """
                INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)
                SELECT id,?,?,?,unixepoch(),?,?,? FROM game_character WHERE id=? AND level>=?
                ON CONFLICT(owner,milestone) DO NOTHING""",
              currentGift.level,
              currentGift.title,
              MILESTONE_CONTENT,
              currentGift.gold,
              STONE,
              currentGift.stones,
              owner,
              currentGift.level);
    }
    return granted;
  }

  public int ensureMilestones(long owner) throws Exception {
    require(owner, 1);
    return EconomyTransaction.write(db, inputConnection -> ensure(inputConnection, owner));
  }

  private boolean pendingGift(Connection inputConnection, long owner) throws SQLException {
    if (!db.solo().enabled()) {
      return false;
    }

    try (var findGameCharacter =
        inputConnection.prepareStatement(
            "SELECT ch.level,m.milestone FROM game_character ch LEFT JOIN track2_mail m "
                + "ON m.owner=ch.id AND m.milestone>=0 WHERE ch.id=?")) {
      findGameCharacter.setLong(1, owner);
      try (var rows = findGameCharacter.executeQuery()) {
        int level = 0;
        var recorded = new java.util.HashSet<Integer>();
        while (rows.next()) {
          level = rows.getInt(1);
          int mark = rows.getInt(2);
          if (!rows.wasNull()) {
            recorded.add(mark);
          }
        }
        for (Gift gift : GIFTS) {
          if (gift.level <= level && !recorded.contains(gift.level)) {
            return true;
          }
        }

        return false;
      }
    }
  }

  private static List<Message> visible(Connection inputConnection, long owner) throws SQLException {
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

  public List<Message> list(long owner) throws Exception {
    require(owner, 1);
    try (var currentConnection = db.open()) {
      currentConnection.setAutoCommit(false);
      if (!pendingGift(currentConnection, owner)) {
        var messages = visible(currentConnection, owner);
        currentConnection.commit();
        return messages;
      }
      currentConnection.rollback();
    }
    return TradeModels.runImmediate(
        db,
        inputConnection -> {
          ensure(inputConnection, owner);
          return visible(inputConnection, owner);
        });
  }

  public List<MailDetail> listDetailed(long owner) throws Exception {
    List<Message> rows = list(owner);
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      var out = new ArrayList<MailDetail>(rows.size());
      for (Message msg : rows) {
        out.add(loadDetail(conn, msg));
      }
      return List.copyOf(out);
    }
  }

  public Message read(long owner, long id) throws Exception {
    require(owner, id);
    return TradeModels.runImmediate(
        db,
        inputConnection -> {
          ensureSchema(inputConnection);
          if (EconomyTransaction.change(
                  inputConnection,
                  "UPDATE track2_mail SET is_read=1 WHERE owner=? AND id=? AND deleted=0",
                  owner, id)
              != 1) {
            throw new IllegalArgumentException("No such mail");
          }
          return get(inputConnection, owner, id);
        });
  }

  public MailDetail readDetailed(long owner, long id) throws Exception {
    Message msg = read(owner, id);
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      return loadDetail(conn, msg);
    }
  }

  public Claim claim(long owner, long id) throws Exception {
    ClaimDetail detail = claimDetailed(owner, id);
    return new Claim(detail.gold(), detail.grants());
  }

  public ClaimDetail claimDetailed(long owner, long id) throws Exception {
    require(owner, id);
    return TradeModels.runImmediate(
        db, conn -> executeClaim(conn, owner, id));
  }

  private ClaimDetail executeClaim(Connection conn, long owner, long id) throws Exception {
    ensureSchema(conn);
    var mail = get(conn, owner, id);
    if (mail.claimed()) {
      throw new IllegalArgumentException("Mail is already claimed");
    }
    if (EconomyTransaction.change(
            conn,
            "UPDATE track2_mail SET claimed=1,is_read=1 WHERE id=? AND owner=? AND deleted=0 AND claimed=0",
            id, owner)
        != 1) {
      throw new IllegalArgumentException("Mail is no longer claimable");
    }
    long[] meta = readMetaCurrencies(conn, id);
    String escrow = OrdinaryMailJournal.bookedEscrow(conn, owner, mail);
    boolean milestone = db.solo().enabled() && UnifiedGameLedgerRepository.enabled()
        && mail.gold() > 0 && matchesMilestone(conn, owner, mail);
    long before = milestone ? EconomyTransaction.wallet(conn, owner) : 0L;
    long heldCount = milestone ? MilestoneMailJournal.beforeAttachment(conn, owner, mail.item()) : -1L;
    long goldAfter = EconomyTransaction.gold(conn, owner, mail.gold());
    long diaAfter = TradeModels.adjustCharacterCurrency(conn, owner, "dia", meta[0]);
    long quartzAfter = adjustQuartz(conn, owner, meta[1]);
    List<EscrowedItemSpec> heldItems = loadHeldAttachments(conn, id);
    List<FeatureDb.InventoryChange> grants = heldItems.isEmpty()
        ? grantLegacyItem(conn, owner, mail)
        : restoreEscrowedItems(conn, owner, id, heldItems);
    recordClaimJournals(conn, owner, mail, before, goldAfter, heldCount, milestone, escrow, grants);
    EconomyTransaction.change(
        conn, "UPDATE mail_currency_meta SET claimed_at=unixepoch() WHERE mail_id=?", id);
    return new ClaimDetail(goldAfter, diaAfter, quartzAfter, List.copyOf(grants));
  }

  private static List<FeatureDb.InventoryChange> grantLegacyItem(
      Connection conn, long owner, Message mail) throws Exception {
    return mail.count() == 0 ? List.of() : RewardInventory.give(conn, owner, mail.item(), mail.count());
  }

  private static List<FeatureDb.InventoryChange> restoreEscrowedItems(
      Connection conn, long owner, long mailId, List<EscrowedItemSpec> held) throws Exception {
    var grants = new ArrayList<FeatureDb.InventoryChange>(held.size());
    for (EscrowedItemSpec spec : held) {
      TradeModels.insertRestoredItem(conn, owner, spec);
      long rowId = findRestoredRowId(conn, owner, spec.itemUid());
      int slot = findRestoredSlot(conn, rowId);
      grants.add(new FeatureDb.InventoryChange(
          new FeatureDb.InvRow(rowId, slot, spec.tab(), spec.itemRowId(), spec.itemId(),
              spec.stackCount(), false, spec.optionChoice()),
          spec.stackCount()));
    }
    EconomyTransaction.change(
        conn, "UPDATE mail_attachments SET state='CLAIMED' WHERE mail_id=? AND state='HELD'", mailId);
    return grants;
  }

  private static void recordClaimJournals(
      Connection conn, long owner, Message mail, long before, long goldAfter, long heldCount,
      boolean milestone, String escrow, List<FeatureDb.InventoryChange> grants) throws Exception {
    if (milestone) {
      var receipt = new MilestoneMailJournal.Receipt(
          owner, mail.id(), mail.gold(), before, goldAfter, mail.item(), mail.count(), heldCount);
      MilestoneMailJournal.record(conn, receipt, grants);
    }
    if (escrow != null) {
      OrdinaryMailJournal.claimed(conn, owner, mail, escrow, goldAfter);
    }
  }

  private static boolean matchesMilestone(Connection connection, long owner, Message mail)
      throws SQLException {
    if (!MILESTONE_CONTENT.equals(mail.content()) || !STONE.equals(mail.item())) {
      return false;
    }
    String sql = "SELECT milestone FROM track2_mail WHERE owner=? AND id=? AND claimed=1 AND deleted=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setLong(2, mail.id());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        int level = rows.getInt(1);
        for (Gift gift : GIFTS) {
          if (gift.level() == level && gift.title().equals(mail.title())
              && gift.gold() == mail.gold() && gift.stones() == mail.count()) {
            return true;
          }
        }
        return false;
      }
    }
  }

  /** Ordinary game mail; called with the server-verified character, never an id from the packet. */
  public long send(long sender, String name, String title, String content, int gold)
      throws Exception {
    return sendMail(sender, name, title, content, gold, 0L, 0L, List.of()).goldAfter();
  }

  public SendResult sendMailByTabName(
      long sender, String name, String title, String content,
      long gold, long dia, long quartz, List<AttachmentSpecByName> rawItems) throws Exception {
    var resolved = new ArrayList<AttachmentSpec>(rawItems == null ? 0 : rawItems.size());
    if (rawItems != null && !rawItems.isEmpty()) {
      try (Connection conn = db.open()) {
        for (AttachmentSpecByName raw : rawItems) {
          int tab = resolveTabId(conn, raw.inventoryTab());
          resolved.add(new AttachmentSpec(tab, raw.slotIndex(), raw.count()));
        }
      }
    }
    return sendMail(sender, name, title, content, gold, dia, quartz, resolved);
  }

  public SendResult sendMail(
      long sender, String name, String title, String content,
      long gold, long dia, long quartz, List<AttachmentSpec> attachments) throws Exception {
    require(sender, 1);
    validateSendArgs(name, title, content, gold, dia, quartz, attachments);
    List<AttachmentSpec> safeItems = attachments == null ? List.of() : List.copyOf(attachments);
    return TradeModels.runImmediate(
        db,
        conn -> executeSend(conn, sender, name.trim(), title.trim(), content, gold, dia, quartz, safeItems));
  }

  private SendResult executeSend(
      Connection conn, long sender, String name, String title, String content,
      long gold, long dia, long quartz, List<AttachmentSpec> items) throws Exception {
    ensureSchema(conn);
    String senderName = requireActiveSenderName(conn, sender);
    long recipient = activeRecipient(conn, name);
    if (recipient == sender) {
      throw new IllegalArgumentException("Invalid ordinary mail recipient");
    }
    var extracted = new ArrayList<EscrowedItemSpec>(items.size());
    for (AttachmentSpec spec : items) {
      extracted.add(TradeModels.extractItemForEscrow(
          conn, sender, spec.tab(), spec.slotIndex(), spec.count(), 0L));
    }
    long goldAfter = EconomyTransaction.gold(conn, sender, -gold);
    long diaAfter = TradeModels.adjustCharacterCurrency(conn, sender, "dia", -dia);
    long quartzAfter = adjustQuartz(conn, sender, -quartz);
    String firstItem = extracted.isEmpty() ? "" : extracted.getFirst().itemId();
    int firstCount = extracted.isEmpty() ? 0 : extracted.getFirst().stackCount();
    long mailId = insertMail(conn, recipient, title, content, (int) gold, firstItem, firstCount);
    insertMailMeta(conn, mailId, sender, senderName, dia, quartz, "PLAYER");
    for (EscrowedItemSpec spec : extracted) {
      insertAttachment(conn, mailId, spec);
    }
    boolean plainGold = dia == 0L && quartz == 0L && extracted.isEmpty();
    if (plainGold && gold > 0L && UnifiedGameLedgerRepository.enabled()) {
      OrdinaryMailJournal.sent(conn, sender, recipient, mailId, (int) gold, goldAfter);
    }
    return new SendResult(mailId, goldAfter, diaAfter, quartzAfter);
  }

  private static void validateSendArgs(
      String name, String title, String content, long gold, long dia, long quartz,
      List<AttachmentSpec> attachments) {
    if (name == null || name.isBlank() || title == null || title.isBlank()
        || title.length() > 120 || title.indexOf(0) >= 0 || content == null
        || content.length() > 2048 || content.indexOf(0) >= 0
        || gold < 0L || gold > Integer.MAX_VALUE || dia < 0L || dia > Integer.MAX_VALUE
        || quartz < 0L || quartz > Integer.MAX_VALUE
        || (attachments != null && attachments.size() > 16)) {
      throw new IllegalArgumentException("Invalid ordinary mail");
    }
  }

  private static String requireActiveSenderName(Connection connection, long sender)
      throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT name FROM game_character WHERE id=? AND delete_at IS NULL")) {
      query.setLong(1, sender);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Invalid ordinary mail sender");
        }
        String n = rows.getString(1);
        return n == null || n.isBlank() ? DEFAULT_SENDER : n;
      }
    }
  }

  private static long activeRecipient(Connection connection, String name) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT id FROM game_character WHERE name=? AND delete_at IS NULL LIMIT 2")) {
      query.setString(1, name);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Invalid ordinary mail recipient");
        }
        long recipient = rows.getLong(1);
        if (recipient <= 0 || rows.next()) {
          throw new IllegalArgumentException("Invalid ordinary mail recipient");
        }
        return recipient;
      }
    }
  }

  /**
   * Queue an authoritative local-system delivery. All retries of the same source key return the
   * original id, including after the recipient deleted the claimed mail from the UI.
   */
  public long deliver(
      long owner, String sourceKey, String title, String content, int gold, String item, int count)
      throws Exception {
    require(owner, 1);
    if (sourceKey == null
        || !sourceKey.matches("[A-Za-z0-9_.:-]{1,100}")
        || title == null
        || title.isBlank()
        || title.length() > 120
        || title.indexOf(0) >= 0
        || content == null
        || content.length() > 2048
        || content.indexOf(0) >= 0
        || gold < 0
        || count < 0
        || count > 10000
        || count > 0 && (item == null || !item.matches("[A-Za-z0-9_.:-]{1,160}"))
        || count == 0 && item != null && !item.isEmpty()) {
      throw new IllegalArgumentException("Invalid system mail grant");
    }
    return TradeModels.runImmediate(
        db,
        connection -> {
          ensureSchema(connection);
          Long received = receipt(connection, owner, sourceKey);
          if (received != null) {
            var original = getAny(connection, owner, received);
            String itemId = Objects.requireNonNullElse(item, "");
            if (!original.title().equals(title)
                || !original.content().equals(content)
                || original.gold() != gold
                || !original.item().equals(itemId)
                || original.count() != count) {
              throw new IllegalArgumentException("Mail source key collision");
            }
            return received;
          }
          if (count > 0) {
            requireKnownItem(connection, item);
          }
          long id = insertMail(
              connection, owner, title, content, gold, Objects.requireNonNullElse(item, ""), count);
          EconomyTransaction.change(
              connection,
              "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(?,?,?)",
              owner, sourceKey, id);
          return id;
        });
  }

  public static long deliverEscrowedItem(
      Connection connection, long owner, String sourceKey, String title, String content,
      int gold, long dia, long quartz, String senderName, String mailKind, EscrowedItemSpec item)
      throws SQLException {
    ensureSchema(connection);
    Long existing = receipt(connection, owner, sourceKey);
    if (existing != null) {
      return existing;
    }
    String safeSender = senderName == null || senderName.isBlank() ? DEFAULT_SENDER : senderName;
    String safeKind = mailKind == null || mailKind.isBlank() ? "SYSTEM" : mailKind;
    String itemId = item == null ? "" : item.itemId();
    int count = item == null ? 0 : item.stackCount();
    long mailId = insertMail(connection, owner, title, content, gold, itemId, count);
    insertMailMeta(connection, mailId, 0L, safeSender, dia, quartz, safeKind);
    if (item != null) {
      insertAttachment(connection, mailId, item);
    }
    EconomyTransaction.change(
        connection,
        "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(?,?,?)",
        owner, sourceKey, mailId);
    return mailId;
  }

  public static long deliverCurrencyMail(
      Connection connection, long owner, String sourceKey, String title, String content,
      int gold, long dia, long quartz, String senderName, String mailKind) throws SQLException {
    return deliverEscrowedItem(
        connection, owner, sourceKey, title, content, gold, dia, quartz, senderName, mailKind, null);
  }

  private static Long receipt(Connection connection, long owner, String key) throws SQLException {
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

  private static Message getAny(Connection connection, long owner, long id) throws SQLException {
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

  private static void requireKnownItem(Connection connection, String item) throws SQLException {
    try (var query = connection.prepareStatement("SELECT 1 FROM ItemInfo WHERE Id=? LIMIT 1")) {
      query.setString(1, item);
      try (var result = query.executeQuery()) {
        if (!result.next()) {
          throw new IllegalArgumentException("Unknown system attachment");
        }
      }
    }
  }

  private static long insertMail(
      Connection connection,
      long owner,
      String title,
      String content,
      int gold,
      String item,
      int count)
      throws SQLException {
    // Ordinary and system deliveries share negative milestones; original milestones are positive.
    try (var statement =
        connection.prepareStatement(
            """
            INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)
            SELECT id,(SELECT min(0,coalesce(min(milestone),0))-1 FROM track2_mail WHERE owner=?),
                ?,?,unixepoch(),?,?,? FROM game_character WHERE id=? AND delete_at IS NULL
            RETURNING id
            """)) {
      statement.setLong(1, owner);
      statement.setString(2, title);
      statement.setString(3, content);
      statement.setInt(4, gold);
      statement.setString(5, item);
      statement.setInt(6, count);
      statement.setLong(7, owner);
      try (var result = statement.executeQuery()) {
        if (!result.next()) {
          throw new IllegalArgumentException("System mail recipient is not active");
        }

        return result.getLong(1);
      }
    }
  }

  public void remove(long owner, long id) throws Exception {
    require(owner, id);
    TradeModels.runImmediate(
        db,
        conn -> {
          ensureSchema(conn);
          long[] meta = readMetaCurrencies(conn, id);
          int held = loadHeldAttachments(conn, id).size();
          boolean hasAssets = meta[0] > 0L || meta[1] > 0L || held > 0;
          if (hasAssets && !get(conn, owner, id).claimed()) {
            throw new IllegalArgumentException(
                "Collect attached currencies and items before deleting mail");
          }
          if (EconomyTransaction.change(
                  conn,
                  "UPDATE track2_mail SET deleted=1 WHERE owner=? AND id=? AND is_read=1 "
                      + "AND deleted=0 AND (claimed=1 OR (gold=0 AND quantity=0))",
                  owner, id)
              != 1) {
            throw new IllegalArgumentException(
                "Read the mail and collect its contents before deleting it");
          }
          return null;
        });
  }

  public long getQuartz(long owner) throws Exception {
    require(owner, 1);
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      return readQuartz(conn, owner);
    }
  }

  public long creditQuartz(long owner, long amount) throws Exception {
    require(owner, 1);
    if (amount <= 0L) {
      throw new IllegalArgumentException("Quartz credit must be positive");
    }
    return TradeModels.runImmediate(
        db,
        conn -> {
          ensureSchema(conn);
          return adjustQuartz(conn, owner, amount);
        });
  }

  private static void require(long owner, long id) {
    if (owner <= 0 || id <= 0) {
      throw new IllegalArgumentException("Invalid mail owner or id");
    }
  }

  private static Message get(Connection inputConnection, long owner, long id) throws SQLException {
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

  private static Message message(ResultSet rows) throws SQLException {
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

  private static MailDetail loadDetail(Connection conn, Message msg) throws SQLException {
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

  private static long[] readMetaCurrencies(Connection conn, long mailId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT dia,quartz FROM mail_currency_meta WHERE mail_id=?")) {
      stmt.setLong(1, mailId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new long[] {rows.getLong(1), rows.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static void insertMailMeta(
      Connection conn, long mailId, long senderId, String senderName,
      long dia, long quartz, String mailKind) throws SQLException {
    EconomyTransaction.change(
        conn,
        "INSERT INTO mail_currency_meta(mail_id,sender_id,sender_name,dia,quartz,mail_kind) "
            + "VALUES(?,?,?,?,?,?)",
        mailId, senderId, senderName, dia, quartz, mailKind);
  }

  private static void insertAttachment(Connection conn, long mailId, EscrowedItemSpec s)
      throws SQLException {
    EconomyTransaction.change(
        conn,
        "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,"
            + "durability,stack_count,enhance_level,option_choice,tab,origin_slot,state) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'HELD')",
        mailId, s.itemUid(), s.originUid(), s.itemId(), s.itemRowId(), s.grade(),
        s.durability(), s.stackCount(), s.enhanceLevel(), s.optionChoice(), s.tab(), s.originSlot());
  }

  private static List<EscrowedItemSpec> loadHeldAttachments(Connection conn, long mailId)
      throws SQLException {
    var out = new ArrayList<EscrowedItemSpec>();
    String sql = "SELECT item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,"
        + "enhance_level,option_choice,tab,origin_slot FROM mail_attachments "
        + "WHERE mail_id=? AND state='HELD' ORDER BY attach_id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, mailId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(new EscrowedItemSpec(rows.getLong(1), rows.getLong(2), rows.getString(3),
              rows.getLong(4), rows.getString(5), rows.getDouble(6), rows.getInt(7),
              rows.getInt(8), rows.getString(9), rows.getInt(10), rows.getInt(11)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static long readQuartz(Connection conn, long owner) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT balance FROM character_currency_balance WHERE character_id=? AND asset='QUARTZ'")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long adjustQuartz(Connection conn, long owner, long delta) throws SQLException {
    long current = readQuartz(conn, owner);
    long next = Math.addExact(current, delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Insufficient quartz or balance limit");
    }
    if (delta == 0L) {
      return current;
    }
    EconomyTransaction.change(
        conn,
        "INSERT INTO character_currency_balance(character_id,asset,balance) VALUES(?,'QUARTZ',?) "
            + "ON CONFLICT(character_id,asset) DO UPDATE SET balance=excluded.balance",
        owner, next);
    return next;
  }

  private static int resolveTabId(Connection conn, String tabName) throws SQLException {
    if (tabName != null && !tabName.isBlank() && TradeModels.tableExists(conn, "inventory_tab_map")) {
      try (PreparedStatement stmt = conn.prepareStatement(
          "SELECT tab_value FROM inventory_tab_map WHERE code=? AND code<>'PENDING' LIMIT 1")) {
        stmt.setString(1, tabName.trim().toUpperCase(Locale.ROOT));
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            return rows.getInt(1);
          }
        }
      }
    }
    return InventoryTabIndex.of(tabName);
  }

  private static long findRestoredRowId(Connection conn, long owner, long uid) throws SQLException {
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

  private static int findRestoredSlot(Connection conn, long rowId) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT slot_index FROM character_inventory WHERE id=?")) {
      stmt.setLong(1, rowId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }
}
