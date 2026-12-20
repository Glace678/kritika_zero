// 【模块职责】维护普通角色邮件、里程碑及附件领取。
// 【上游入口与下游输出】MailSync 调用，按角色访问 track2_mail，领取后返回钱包和物品变化。
// 【线程模型与不变量】普通发送和领取分别与自己的金币账本分录、里程碑记录在同一事务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试重复领取、错误角色和背包满，勿将打开邮件等同领取。

package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.MilestoneMailJournal;
import org.jfzr.economy.zenith.OrdinaryMailJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

/** Local mailbox storage. The ordinary send caller verifies the active game session. */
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

  private record Gift(int level, String title, int gold, int stones) {}

  private static final List<Gift> GIFTS =
      List.of(
          new Gift(3, "初次通关补给", 90, 1),
          new Gift(10, "成长补给", 300, 2),
          new Gift(30, "冒险者补给", 900, 4));
  private static final String MILESTONE_CONTENT = "这是本地单人冒险的里程碑补给。";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private final Database db;

  public MailService(Database db) {
    this.db = db;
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
    return EconomyTransaction.write(
        db,
        inputConnection -> {
          ensure(inputConnection, owner);
          return visible(inputConnection, owner);
        });
  }

  public Message read(long owner, long id) throws Exception {
    require(owner, id);
    return EconomyTransaction.write(
        db,
        inputConnection -> {
          if (EconomyTransaction.change(
                  inputConnection,
                  "UPDATE track2_mail SET is_read=1 WHERE owner=? AND id=? AND deleted=0",
                  owner,
                  id)
              != 1) {
            throw new IllegalArgumentException("No such mail");
          }

          return get(inputConnection, owner, id);
        });
  }

  public Claim claim(long owner, long id) throws Exception {
    require(owner, id);
    return EconomyTransaction.write(
        db,
        inputConnection -> {
          var mail = get(inputConnection, owner, id);
          if (mail.claimed()) {
            throw new IllegalArgumentException("Mail is already claimed");
          }

          if (EconomyTransaction.change(
                  inputConnection,
                  "UPDATE track2_mail SET claimed=1,is_read=1 WHERE id=? AND owner=? AND deleted=0 AND claimed=0",
                  id,
                  owner)
              != 1) {
            throw new IllegalArgumentException("Mail is no longer claimable");
          }

          String escrow = OrdinaryMailJournal.bookedEscrow(inputConnection, owner, mail);
          boolean milestone = db.solo().enabled() && UnifiedGameLedgerRepository.enabled()
              && mail.gold() > 0 && matchesMilestone(inputConnection, owner, mail);
          long before = milestone ? EconomyTransaction.wallet(inputConnection, owner) : 0;
          long held = -1;
          if (milestone) {
            held = MilestoneMailJournal.beforeAttachment(inputConnection, owner, mail.item());
          }
          long gold = EconomyTransaction.gold(inputConnection, owner, mail.gold());
          List<FeatureDb.InventoryChange> grants =
              mail.count() == 0
                  ? List.of()
                  : RewardInventory.give(inputConnection, owner, mail.item(), mail.count());
          if (milestone) {
            var receipt = new MilestoneMailJournal.Receipt(
                owner, mail.id(), mail.gold(), before, gold, mail.item(), mail.count(), held);
            MilestoneMailJournal.record(inputConnection, receipt, grants);
          }
          if (escrow != null) {
            OrdinaryMailJournal.claimed(inputConnection, owner, mail, escrow, gold);
          }
          return new Claim(gold, List.copyOf(grants));
        });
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
  long send(long sender, String name, String title, String content, int gold) throws Exception {
    require(sender, 1);
    if (!db.solo().enabled()
        || name == null
        || name.isBlank()
        || title == null
        || title.isBlank()
        || title.length() > 120
        || title.indexOf(0) >= 0
        || content == null
        || content.length() > 2048
        || content.indexOf(0) >= 0
        || gold < 0) {
      throw new IllegalArgumentException("Invalid ordinary mail");
    }
    return EconomyTransaction.write(
        db,
        connection -> {
          requireActiveSender(connection, sender);
          long recipient = activeRecipient(connection, name);
          if (recipient == sender) {
            throw new IllegalArgumentException("Invalid ordinary mail recipient");
          }
          long wallet = EconomyTransaction.gold(connection, sender, -((long) gold));
          long id = insertMail(connection, recipient, title, content, gold, "", 0);
          if (gold > 0 && UnifiedGameLedgerRepository.enabled()) {
            OrdinaryMailJournal.sent(connection, sender, recipient, id, gold, wallet);
          }
          return wallet;
        });
  }

  private static void requireActiveSender(Connection connection, long sender) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL")) {
      query.setLong(1, sender);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Invalid ordinary mail sender");
        }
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
    if (!db.solo().enabled()
        || sourceKey == null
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
    return EconomyTransaction.write(
        db,
        connection -> {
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

          long id =
              insertMail(
                  connection,
                  owner,
                  title,
                  content,
                  gold,
                  Objects.requireNonNullElse(item, ""),
                  count);
          EconomyTransaction.change(
              connection,
              "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(?,?,?)",
              owner,
              sourceKey,
              id);
          return id;
        });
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
    EconomyTransaction.write(
        db,
        inputConnection -> {
          if (EconomyTransaction.change(
                  inputConnection,
                  "UPDATE track2_mail SET deleted=1 WHERE owner=? AND id=? AND is_read=1 AND deleted=0 AND (claimed=1 OR (gold=0 AND quantity=0))",
                  owner,
                  id)
              != 1) {
            throw new IllegalArgumentException(
                "Read the mail and collect its contents before deleting it");
          }

          return null;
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
}
