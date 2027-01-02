// 【模块职责】维护普通角色邮件、里程碑及附件领取。
// 【上游入口与下游输出】MailSync 调用，按角色访问 track2_mail，领取后返回钱包和物品变化。
// 【线程模型与不变量】普通发送和领取分别与自己的金币账本分录、里程碑记录在同一事务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试重复领取、错误角色和背包满，勿将打开邮件等同领取。

package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.MilestoneMailJournal;
import org.jfzr.economy.zenith.OrdinaryMailJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.MailEscrow.executeSend;
import static org.jfzr.economy.MailEscrow.grantLegacyItem;
import static org.jfzr.economy.MailEscrow.recordClaimJournals;
import static org.jfzr.economy.MailEscrow.restoreEscrowedItems;
import static org.jfzr.economy.MailEscrow.returnUnclaimedForCharacter;
import static org.jfzr.economy.MailEscrow.validateSendArgs;
import static org.jfzr.economy.MailMilestones.ensure;
import static org.jfzr.economy.MailMilestones.matchesMilestone;
import static org.jfzr.economy.MailMilestones.pendingGift;
import static org.jfzr.economy.MailRows.adjustQuartz;
import static org.jfzr.economy.MailRows.get;
import static org.jfzr.economy.MailRows.getAny;
import static org.jfzr.economy.MailRows.insertAttachment;
import static org.jfzr.economy.MailRows.insertMail;
import static org.jfzr.economy.MailRows.insertMailMeta;
import static org.jfzr.economy.MailRows.insertSystemEscrowMail;
import static org.jfzr.economy.MailRows.loadDetail;
import static org.jfzr.economy.MailRows.loadHeldAttachments;
import static org.jfzr.economy.MailRows.message;
import static org.jfzr.economy.MailRows.readMetaCurrencies;
import static org.jfzr.economy.MailRows.readQuartz;
import static org.jfzr.economy.MailRows.receipt;
import static org.jfzr.economy.MailRows.recordDelivery;
import static org.jfzr.economy.MailRows.markMetadataClaimed;
import static org.jfzr.economy.MailRows.isDeleted;
import static org.jfzr.economy.MailRows.require;
import static org.jfzr.economy.MailRows.requireKnownItem;
import static org.jfzr.economy.MailRows.resolveTabId;
import static org.jfzr.economy.MailRows.visible;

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

  static final String DEFAULT_SENDER = "冒险者协会";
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
      if (TradeModels.tableExists(conn, "track2_mail")) {
        ensureUnclaimedMailDeleteTrigger(stmt);
      }
    }
  }

  private static void ensureUnclaimedMailDeleteTrigger(Statement stmt) throws SQLException {
    String existingSql = null;
    try (ResultSet rows = stmt.executeQuery(
        "SELECT sql FROM sqlite_master WHERE type='trigger' "
            + "AND name='tr_track2_mail_protect_unclaimed'")) {
      if (rows.next()) {
        existingSql = rows.getString(1);
      }
    }
    if (existingSql != null && existingSql.contains("OLD.quantity")) {
      return;
    }
    stmt.execute("DROP TRIGGER IF EXISTS tr_track2_mail_protect_unclaimed");
    stmt.execute(
        "CREATE TRIGGER tr_track2_mail_protect_unclaimed "
            + "BEFORE DELETE ON track2_mail "
            + "WHEN OLD.claimed = 0 AND OLD.deleted = 0 AND ("
            + "OLD.gold > 0 OR OLD.quantity > 0 "
            + "OR EXISTS (SELECT 1 FROM mail_currency_meta m WHERE m.mail_id = OLD.id "
            + "AND (m.dia > 0 OR m.quartz > 0)) "
            + "OR EXISTS (SELECT 1 FROM mail_attachments a WHERE a.mail_id = OLD.id "
            + "AND a.state = 'HELD')) "
            + "BEGIN SELECT RAISE(ABORT, 'UNCLAIMED_ESCROW_MAIL_DELETE_BLOCKED'); END");
  }

  public int ensureMilestones(long owner) throws Exception {
    require(owner, 1);
    return EconomyTransaction.write(db, inputConnection -> ensure(db.solo().enabled(), inputConnection, owner));
  }

  public List<Message> list(long owner) throws Exception {
    require(owner, 1);
    try (var currentConnection = db.open()) {
      currentConnection.setAutoCommit(false);
      if (!pendingGift(db.solo().enabled(), currentConnection, owner)) {
        var messages = visible(currentConnection, owner);
        currentConnection.commit();
        return messages;
      }
      currentConnection.rollback();
    }
    return TradeModels.runImmediate(
        db,
        inputConnection -> {
          ensure(db.solo().enabled(), inputConnection, owner);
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
          Message saved = get(inputConnection, owner, id);
          if (!saved.read()) {
            throw new SQLException("Mail read state was not stored");
          }
          return saved;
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
    Message saved = get(conn, owner, id);
    if (!saved.claimed() || !saved.read()) {
      throw new SQLException("Mail claim state was not stored");
    }
    long[] meta = readMetaCurrencies(conn, id);
    List<EscrowedItemSpec> heldItems = loadHeldAttachments(conn, id);
    var escrow = OrdinaryMailJournal.bookedEscrow(conn, owner, mail, meta[0], heldItems);
    boolean milestone = db.solo().enabled() && UnifiedGameLedgerRepository.enabled()
        && mail.gold() > 0 && matchesMilestone(conn, owner, mail);
    long before = milestone ? EconomyTransaction.wallet(conn, owner) : 0L;
    long heldCount = milestone ? MilestoneMailJournal.beforeAttachment(conn, owner, mail.item()) : -1L;
    long goldAfter = EconomyTransaction.gold(conn, owner, mail.gold());
    long diaAfter = TradeModels.adjustCharacterCurrency(conn, owner, "dia", meta[0]);
    long quartzAfter = adjustQuartz(conn, owner, meta[1]);
    List<FeatureDb.InventoryChange> grants = heldItems.isEmpty()
        ? grantLegacyItem(conn, owner, mail)
        : restoreEscrowedItems(conn, owner, id, heldItems);
    recordClaimJournals(conn, owner, mail, before, goldAfter, diaAfter, heldCount, milestone, escrow, grants);
    markMetadataClaimed(conn, id);
    return new ClaimDetail(goldAfter, diaAfter, quartzAfter, List.copyOf(grants));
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
          recordDelivery(connection, owner, sourceKey, id);
          return id;
        });
  }

  public static long deliverEscrowedItem(
      Connection connection, long owner, String sourceKey, String title, String content,
      int gold, long dia, long quartz, String senderName, String mailKind, EscrowedItemSpec item)
      throws SQLException {
    ensureSchema(connection);
    Long existing = receipt(connection, owner, sourceKey);
    return deliverChecked(connection, owner, sourceKey, title, content, gold, dia, quartz,
        senderName, mailKind, item, existing);
  }

  /** A retry of the same generated system reward uses its *original* attachment identity. */
  public static long deliverGeneratedSystemItem(
      Connection connection, long owner, String sourceKey, String title, String content,
      String itemId, long rowId, String grade, double durability, int count, int tab) throws SQLException {
    ensureSchema(connection);
    Long existing = receipt(connection, owner, sourceKey);
    long uid = existing == null ? TradeModels.allocateSplitUid(connection)
        : MailRows.generatedRewardUid(connection, existing);
    var item = new EscrowedItemSpec(uid, uid, itemId, rowId, grade, durability, count, 0, null, tab, 0);
    return deliverChecked(connection, owner, sourceKey, title, content, 0, 0L, 0L,
        null, "SYSTEM", item, existing);
  }

  private static long deliverChecked(
      Connection connection, long owner, String sourceKey, String title, String content,
      int gold, long dia, long quartz, String senderName, String mailKind, EscrowedItemSpec item,
      Long existing) throws SQLException {
    String safeSender = senderName == null || senderName.isBlank() ? DEFAULT_SENDER : senderName;
    String safeKind = mailKind == null || mailKind.isBlank() ? "SYSTEM" : mailKind;
    String itemId = item == null ? "" : item.itemId();
    int count = item == null ? 0 : item.stackCount();
    if (existing != null) {
      MailRows.requireEscrowDelivery(connection, owner, existing, title, content,
          gold, dia, quartz, safeSender, safeKind, item);
      return existing;
    }
    boolean escrowRefund = "AUCTION".equals(safeKind) || "CASH_EXCHANGE".equals(safeKind)
        || "TRADE".equals(safeKind);
    long mailId = escrowRefund
        ? insertSystemEscrowMail(connection, owner, title, content, gold, itemId, count)
        : insertMail(connection, owner, title, content, gold, itemId, count);
    insertMailMeta(connection, mailId, 0L, safeSender, dia, quartz, safeKind);
    if (item != null) {
      insertAttachment(connection, mailId, item);
    }
    recordDelivery(connection, owner, sourceKey, mailId);
    return mailId;
  }

  public static long deliverCurrencyMail(
      Connection connection, long owner, String sourceKey, String title, String content,
      int gold, long dia, long quartz, String senderName, String mailKind) throws SQLException {
    return deliverEscrowedItem(
        connection, owner, sourceKey, title, content, gold, dia, quartz, senderName, mailKind, null);
  }

  public static int returnUnclaimedPlayerMailForCharacter(
      Connection connection, long recipientId) throws SQLException {
    return returnUnclaimedForCharacter(connection, recipientId);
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
          if (!isDeleted(conn, owner, id)) {
            throw new SQLException("Mail deletion was not stored");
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

}
