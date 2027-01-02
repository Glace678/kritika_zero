// 【模块职责】处理普通邮件的校验、资金和物品托管与领取账本。
// 【上游入口与下游输出】MailService 的单一发送或领取事务调用。
// 【线程模型与不变量】同一连接完成扣款、交接和分录；不在本层提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】先核对收件人、余额和物品，再验证失败整体回滚。
package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.MailService.SendResult;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.MilestoneMailJournal;
import org.jfzr.economy.zenith.OrdinaryMailJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.MailRows.adjustQuartz;
import static org.jfzr.economy.MailRows.characterExists;
import static org.jfzr.economy.MailRows.findRestoredRowId;
import static org.jfzr.economy.MailRows.findRestoredSlot;
import static org.jfzr.economy.MailRows.insertAttachment;
import static org.jfzr.economy.MailRows.insertMail;
import static org.jfzr.economy.MailRows.insertMailMeta;
import static org.jfzr.economy.MailRows.insertSystemEscrowMail;
import static org.jfzr.economy.MailRows.loadHeldAttachments;
import static org.jfzr.economy.MailRows.loadUnclaimedMails;
import static org.jfzr.economy.MailRows.readMetaSenderAndCurrencies;
import static org.jfzr.economy.MailRows.receipt;
import static org.jfzr.economy.MailService.DEFAULT_SENDER;
import static org.jfzr.economy.MailService.ensureSchema;

final class MailEscrow {
  private MailEscrow() {}

  static List<FeatureDb.InventoryChange> grantLegacyItem(
      Connection conn, long owner, Message mail) throws Exception {
    return mail.count() == 0 ? List.of() : RewardInventory.give(conn, owner, mail.item(), mail.count());
  }

  static List<FeatureDb.InventoryChange> restoreEscrowedItems(
      Connection conn, long owner, long mailId, List<EscrowedItemSpec> held) throws Exception {
    var grants = new ArrayList<FeatureDb.InventoryChange>(held.size());
    for (EscrowedItemSpec spec : held) {
      EscrowedItemSpec resolved = TradeModels.reallocateUidIfColliding(conn, spec);
      if (resolved.itemUid() != spec.itemUid()) {
        int updated = EconomyTransaction.change(
            conn,
            "UPDATE mail_attachments SET item_uid=? WHERE mail_id=? AND item_uid=? AND state='HELD'",
            resolved.itemUid(), mailId, spec.itemUid());
        if (updated != 1) {
          throw new IllegalStateException(
              "Failed to reallocate colliding mail attachment UID: mailId=" + mailId
                  + " oldUid=" + spec.itemUid());
        }
      }
      TradeModels.insertRestoredItem(conn, owner, resolved);
      long rowId = findRestoredRowId(conn, owner, resolved.itemUid());
      int slot = findRestoredSlot(conn, rowId);
      grants.add(new FeatureDb.InventoryChange(
          new FeatureDb.InvRow(rowId, slot, resolved.tab(), resolved.itemRowId(), resolved.itemId(),
              resolved.stackCount(), false, resolved.optionChoice()),
          resolved.stackCount()));
    }
    EconomyTransaction.change(
        conn, "UPDATE mail_attachments SET state='CLAIMED' WHERE mail_id=? AND state='HELD'", mailId);
    return grants;
  }

  static void recordClaimJournals(
      Connection conn, long owner, Message mail, long before, long goldAfter, long diaAfter,
      long heldCount, boolean milestone, OrdinaryMailJournal.BookedEscrow escrow,
      List<FeatureDb.InventoryChange> grants) throws Exception {
    if (milestone) {
      var receipt = new MilestoneMailJournal.Receipt(
          owner, mail.id(), mail.gold(), before, goldAfter, mail.item(), mail.count(), heldCount);
      MilestoneMailJournal.record(conn, receipt, grants);
    }
    if (escrow != null) {
      OrdinaryMailJournal.claimed(conn, owner, mail, escrow, goldAfter, diaAfter);
    }
  }

  static SendResult executeSend(
      Connection conn, long sender, String name, String title, String content,
      long gold, long dia, long quartz, List<AttachmentSpec> items) throws Exception {
    ensureSchema(conn);
    String senderName = requireActiveSenderName(conn, sender);
    long recipient = activeRecipient(conn, name);
    if (recipient == sender) {
      throw new IllegalArgumentException("Invalid ordinary mail recipient");
    }
    var extracted = new ArrayList<EscrowedItemSpec>(items.size());
    var sourceRemaining = new HashMap<Long, Integer>();
    for (AttachmentSpec spec : items) {
      EscrowedItemSpec item = TradeModels.extractItemForEscrow(
          conn, sender, spec.tab(), spec.slotIndex(), spec.count(), 0L);
      extracted.add(item);
      if (item.originUid() != 0L && item.originUid() != item.itemUid()) {
        sourceRemaining.put(
            item.itemUid(), queryRemainingStack(conn, sender, item.tab(), item.originSlot()));
      }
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
    if ((gold > 0L || dia > 0L || !extracted.isEmpty()) && UnifiedGameLedgerRepository.enabled()) {
      // QUARTZ is excluded because LedgerSchema CHECK constraint only allows GOLD, DIA, and ITEM:?*.
      OrdinaryMailJournal.sent(
          conn, sender, recipient, mailId, (int) gold, goldAfter, dia, diaAfter,
          extracted, sourceRemaining);
    }
    return new SendResult(mailId, goldAfter, diaAfter, quartzAfter);
  }

  private static int queryRemainingStack(
      Connection conn, long owner, int tab, int slotIndex) throws SQLException {
    try (var query = conn.prepareStatement(
        "SELECT stack_count FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0 LIMIT 1")) {
      query.setLong(1, owner);
      query.setInt(2, tab);
      query.setInt(3, slotIndex);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  static int returnUnclaimedForCharacter(Connection conn, long recipientId) throws SQLException {
    if (recipientId <= 0L) {
      throw new IllegalArgumentException("Invalid mail recipient: " + recipientId);
    }
    ensureSchema(conn);
    List<Message> unclaimed = loadUnclaimedMails(conn, recipientId);
    int liquidated = 0;
    for (Message mail : unclaimed) {
      liquidateSingleMail(conn, recipientId, mail);
      liquidated++;
    }
    return liquidated;
  }

  private static void liquidateSingleMail(Connection conn, long recipientId, Message mail)
      throws SQLException {
    long[] meta = readMetaSenderAndCurrencies(conn, mail.id());
    long senderId = meta[0];
    long dia = meta[1];
    long quartz = meta[2];
    List<EscrowedItemSpec> heldItems = loadHeldAttachments(conn, mail.id());
    var bookedEscrow = OrdinaryMailJournal.bookedEscrow(conn, recipientId, mail, dia, heldItems);
    boolean hasAssets =
        mail.gold() > 0 || dia > 0L || quartz > 0L || !heldItems.isEmpty() || mail.count() > 0;
    boolean returnToSender = hasAssets && senderId > 0L && characterExists(conn, senderId);
    if (!heldItems.isEmpty()) {
      EconomyTransaction.change(
          conn, "UPDATE mail_attachments SET state='RETURNED' WHERE mail_id=? AND state='HELD'",
          mail.id());
    }
    long returnMailId = 0L;
    if (returnToSender) {
      returnMailId = deliverReturnedPlayerMail(conn, recipientId, senderId, mail, dia, quartz, heldItems);
    } else {
      for (EscrowedItemSpec spec : heldItems) {
        EscrowMetadataSnapshot.discard(conn, spec.itemUid());
      }
    }
    settleLiquidationJournal(
        conn, recipientId, senderId, mail, dia, heldItems, bookedEscrow, returnToSender, returnMailId);
    EconomyTransaction.change(
        conn, "UPDATE track2_mail SET deleted=1 WHERE id=? AND owner=? AND deleted=0",
        mail.id(), recipientId);
  }

  private static long deliverReturnedPlayerMail(
      Connection conn,
      long recipientId,
      long senderId,
      Message orig,
      long dia,
      long quartz,
      List<EscrowedItemSpec> heldItems)
      throws SQLException {
    String sourceKey = "mail:return:" + recipientId + ":" + orig.id();
    Long existing = receipt(conn, senderId, sourceKey);
    if (existing != null) {
      return existing;
    }
    String firstItem = heldItems.isEmpty() ? orig.item() : heldItems.getFirst().itemId();
    int firstCount = heldItems.isEmpty() ? orig.count() : heldItems.getFirst().stackCount();
    long returnMailId = insertSystemEscrowMail(
        conn, senderId, "邮件退回：" + orig.title(),
        "收件角色已清理，未领取的附件与货币已退回您的邮箱。",
        orig.gold(), firstItem, firstCount);
    insertMailMeta(conn, returnMailId, 0L, DEFAULT_SENDER, dia, quartz, "MAIL_RETURN");
    for (EscrowedItemSpec spec : heldItems) {
      insertAttachment(conn, returnMailId, spec);
    }
    EconomyTransaction.change(
        conn,
        "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(?,?,?)",
        senderId, sourceKey, returnMailId);
    return returnMailId;
  }

  private static void settleLiquidationJournal(
      Connection conn,
      long recipientId,
      long senderId,
      Message mail,
      long dia,
      List<EscrowedItemSpec> heldItems,
      OrdinaryMailJournal.BookedEscrow bookedEscrow,
      boolean returnedToSender,
      long returnMailId)
      throws SQLException {
    if (bookedEscrow != null) {
      if (returnedToSender && returnMailId > 0L) {
        OrdinaryMailJournal.returned(conn, recipientId, mail.id(), senderId, returnMailId, bookedEscrow);
      } else if (!returnedToSender) {
        OrdinaryMailJournal.forfeited(
            conn, recipientId, mail.id(), bookedEscrow,
            "ordinary-mail:refund:" + recipientId + ":" + mail.id());
      }
      return;
    }
    if (returnedToSender || !UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    if (mail.gold() <= 0 && dia <= 0L && heldItems.isEmpty()) {
      return;
    }
    String source = "escrow:mail:orphan:" + recipientId + ":" + mail.id();
    var ledger = new UnifiedGameLedgerRepository(
        conn, 0x3097, "orphan-mail:" + recipientId + ":" + mail.id());
    if (mail.gold() > 0) {
      ledger.forfeitToOrphanEscrow(source, "GOLD", mail.gold());
    }
    if (dia > 0L) {
      ledger.forfeitToOrphanEscrow(source, "DIA", dia);
    }
    for (EscrowedItemSpec spec : heldItems) {
      ledger.forfeitToOrphanEscrow(
          source, UnifiedGameLedgerRepository.item(spec.itemId()), spec.itemUid(), spec.stackCount());
    }
  }

  static void validateSendArgs(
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

  static String requireActiveSenderName(Connection connection, long sender)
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

  static long activeRecipient(Connection connection, String name) throws SQLException {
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
}
