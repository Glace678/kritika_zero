// 【模块职责】验证普通邮件持久回执、附件、石英及状态改变的失败回滚。
// 【上游入口与下游输出】复用 Phase D 新建合成数据库的 MailService 正常公开入口。
// 【线程模型与不变量】模拟真实 SQLite 失败；一次正常发送、领取或系统投递，绝不接触真实玩家。
// 【安全修改指南】对比失败前后完整行和正常重试，保留既有邮件表现与合成余额。
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;

final class OrdinaryMailReceiptRegression {
  private OrdinaryMailReceiptRegression() {}

  static void run(Database db, String mode) throws Exception {
    var mail = new MailService(db);
    if (mode.startsWith("escrow-replay-")) {
      escrowReplay(db, mail, mode.substring("escrow-replay-".length()));
      return;
    }
    long existing = setup(db, mail, mode);
    if (!mode.endsWith("-normal")) {
      failureAndRollback(db, mail, mode, existing);
    }
    long result = action(db, mail, mode, existing);
    verify(db, mail, mode, result, existing);
    String normal = String.join("\n", rows(db, false));
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
        .digest(normal.getBytes(StandardCharsets.UTF_8)));
    System.out.println("PASS ordinary mail " + mode + " exact rollback/retry " + sha);
  }

  private static void escrowReplay(Database db, MailService mail, String mode) throws Exception {
    var item = new TradeModels.EscrowedItemSpec(990001, 990001, "Equip_Blade_01", 10,
        "RARE", 95.0, 1, 7, "CRIT+5", 0, 0);
    long existing = replayDelivery(db, "Original award", 3, 5, 7, "Fixture", item);
    require(replayDelivery(db, "Original award", 3, 5, 7, "Fixture", item) == existing,
        "same escrow receipt changed id");
    if (mode.equals("normal")) {
      var claim = mail.claimDetailed(2, existing);
      require(claim.gold() == 5003 && claim.dia() == 1005 && claim.quartz() == 7,
          "normal original escrow currencies");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=990001") == 1,
          "original item claimed once");
      mail.remove(2, existing);
      var before = rows(db, true);
      require(replayDelivery(db, "Original award", 3, 5, 7, "Fixture", item) == existing
          && before.equals(rows(db, true)), "deleted claimed escrow receipt must replay without writes");
      System.out.println("PASS exact escrow before and after claim/deletion");
      return;
    }
    if (mode.equals("missing-meta")) {
      execute(db, "DELETE FROM mail_currency_meta WHERE mail_id=" + existing);
    } else if (mode.equals("missing-item")) {
      execute(db, "DELETE FROM mail_attachments WHERE mail_id=" + existing);
    } else if (mode.equals("item-field")) {
      execute(db, "UPDATE mail_attachments SET option_choice='DIFFERENT' WHERE mail_id=" + existing);
    }
    var before = rows(db, true);
    try {
      String title = mode.equals("message") ? "Changed award" : "Original award";
      int gold = mode.equals("gold") ? 4 : 3;
      long dia = mode.equals("dia") ? 6 : 5;
      long quartz = mode.equals("quartz") ? 8 : 7;
      String sender = mode.equals("sender") ? "Other" : "Fixture";
      var attachment = mode.equals("different-item") ? null : item;
      replayDelivery(db, title, gold, dia, quartz, sender, attachment);
      throw new AssertionError("Conflicting escrow receipt returned success: " + mode);
    } catch (SQLException expected) {
      require(expected.getMessage().startsWith("Mail "), "wrong failure: " + expected.getMessage());
    }
    require(before.equals(rows(db, true)), "conflicting escrow replay changed stored rows");
    System.out.println("PASS conflicting escrow rollback " + mode);
  }

  private static long replayDelivery(Database db, String title, int gold, long dia, long quartz,
      String sender, TradeModels.EscrowedItemSpec item) throws Exception {
    return TradeModels.runImmediate(db, conn -> MailService.deliverEscrowedItem(
        conn, 2, "owned-escrow-replay", title, "Receipt", gold, dia, quartz, sender, "AUCTION", item));
  }

  private static long setup(Database db, MailService mail, String mode) throws Exception {
    try (var conn = db.open()) {
      MailService.ensureSchema(conn);
    }
    if (mode.startsWith("send") || mode.startsWith("claim")) {
      mail.creditQuartz(1, 500);
    }
    if (mode.startsWith("legacy-claim")) {
      return mail.deliver(2, "owned-legacy", "Ordinary receipt", "Owned message", 3, "", 0);
    }
    if (mode.startsWith("claim")) {
      return send(mail);
    }
    if (mode.startsWith("read") || mode.startsWith("remove")) {
      long id = mail.deliver(2, "owned-read", "Ordinary receipt", "Owned message", 0, "", 0);
      if (mode.startsWith("remove")) {
        mail.read(2, id);
      }
      return id;
    }
    return 0;
  }

  private static long send(MailService mail) throws Exception {
    return mail.sendMail(1, "Bob", "Ordinary receipt", "Owned message", 250, 120, 80,
        List.of(new MailService.AttachmentSpec(0, 0, 1))).mailId();
  }

  private static long deliverCurrency(Database db) throws Exception {
    return TradeModels.runImmediate(db, connection -> MailService.deliverCurrencyMail(
        connection, 2, "owned-delivery", "Ordinary receipt", "Owned message", 3, 5, 7, "Fixture", "SYSTEM"));
  }

  private static long action(Database db, MailService mail, String mode, long id) throws Exception {
    if (mode.startsWith("deliver")) {
      return mail.deliver(2, "owned-delivery", "Ordinary receipt", "Owned message", 3, "", 0);
    }
    if (mode.startsWith("escrow")) {
      return deliverCurrency(db);
    }
    if (mode.startsWith("send")) {
      return send(mail);
    }
    if (mode.startsWith("claim") || mode.startsWith("legacy-claim")) {
      return mail.claimDetailed(2, id).gold();
    }
    if (mode.startsWith("read")) {
      return mail.read(2, id).id();
    }
    if (mode.startsWith("remove")) {
      mail.remove(2, id);
      return id;
    }
    throw new IllegalArgumentException("Unknown ordinary mail mode: " + mode);
  }

  private static void failureAndRollback(Database db, MailService mail, String mode, long id) throws Exception {
    List<String> before = rows(db, true);
    execute(db, "CREATE TRIGGER failed_mail " + fault(mode));
    boolean failed = false;
    try {
      action(db, mail, mode, id);
    } catch (SQLException | IllegalStateException rejected) {
      failed = rejected.getMessage() != null && !rejected.getMessage().isBlank();
    }
    require(failed, "ordinary mail storage returned false success: " + mode);
    require(before.equals(rows(db, true)), "mail write escaped rollback: " + mode);
    execute(db, "DROP TRIGGER failed_mail");
  }

  private static String fault(String mode) {
    if (mode.startsWith("deliver") || mode.startsWith("escrow")) {
      return deliveryFault(mode);
    }
    if (mode.startsWith("send")) {
      return sendFault(mode);
    }
    if (mode.startsWith("claim")) {
      return claimFault(mode);
    }
    return statusFault(mode);
  }

  private static String deliveryFault(String mode) {
    return switch (mode) {
      case "deliver-receipt-ignore", "escrow-receipt-ignore" -> """
          BEFORE INSERT ON p4_mail_delivery WHEN NEW.source_key='owned-delivery'
          BEGIN SELECT RAISE(IGNORE); END
          """;
      case "deliver-receipt-rewrite" -> """
          AFTER INSERT ON p4_mail_delivery WHEN NEW.source_key='owned-delivery'
          BEGIN UPDATE p4_mail_delivery SET mail_id=NEW.mail_id+10000
          WHERE owner=NEW.owner AND source_key=NEW.source_key; END
          """;
      case "deliver-mail-rewrite" -> """
          AFTER INSERT ON track2_mail WHEN NEW.title='Ordinary receipt'
          BEGIN UPDATE track2_mail SET gold=NEW.gold+1 WHERE id=NEW.id; END
          """;
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static String sendFault(String mode) {
    return switch (mode) {
      case "send-meta-ignore" -> """
          BEFORE INSERT ON mail_currency_meta BEGIN SELECT RAISE(IGNORE); END
          """;
      case "send-meta-rewrite" -> """
          AFTER INSERT ON mail_currency_meta
          BEGIN UPDATE mail_currency_meta SET dia=NEW.dia+1 WHERE mail_id=NEW.mail_id; END
          """;
      case "send-attachment-ignore" -> """
          BEFORE INSERT ON mail_attachments BEGIN SELECT RAISE(IGNORE); END
          """;
      case "send-attachment-rewrite" -> """
          AFTER INSERT ON mail_attachments
          BEGIN UPDATE mail_attachments SET enhance_level=NEW.enhance_level+1 WHERE attach_id=NEW.attach_id; END
          """;
      case "send-quartz-ignore" -> """
          BEFORE UPDATE ON character_currency_balance WHEN NEW.character_id=1 AND NEW.asset='QUARTZ'
          BEGIN SELECT RAISE(IGNORE); END
          """;
      case "send-quartz-rewrite" -> """
          AFTER UPDATE ON character_currency_balance WHEN NEW.character_id=1 AND NEW.asset='QUARTZ'
          BEGIN UPDATE character_currency_balance SET balance=NEW.balance+1
          WHERE character_id=1 AND asset='QUARTZ'; END
          """;
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static String claimFault(String mode) {
    return switch (mode) {
      case "claim-state-rewrite" -> """
          AFTER UPDATE OF claimed ON track2_mail WHEN NEW.claimed=1
          BEGIN UPDATE track2_mail SET claimed=0,is_read=0 WHERE id=NEW.id; END
          """;
      case "claim-attachment-ignore" -> """
          BEFORE UPDATE OF state ON mail_attachments WHEN NEW.state='CLAIMED'
          BEGIN SELECT RAISE(IGNORE); END
          """;
      case "claim-attachment-rewrite" -> """
          AFTER UPDATE OF state ON mail_attachments WHEN NEW.state='CLAIMED'
          BEGIN UPDATE mail_attachments SET state='RETURNED' WHERE attach_id=NEW.attach_id; END
          """;
      case "claim-quartz-ignore" -> """
          BEFORE INSERT ON character_currency_balance WHEN NEW.character_id=2 AND NEW.asset='QUARTZ'
          BEGIN SELECT RAISE(IGNORE); END
          """;
      case "claim-meta-ignore" -> """
          BEFORE UPDATE OF claimed_at ON mail_currency_meta BEGIN SELECT RAISE(IGNORE); END
          """;
      case "claim-meta-rewrite" -> """
          AFTER UPDATE OF claimed_at ON mail_currency_meta
          BEGIN UPDATE mail_currency_meta SET claimed_at=NULL WHERE mail_id=NEW.mail_id; END
          """;
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static String statusFault(String mode) {
    return switch (mode) {
      case "read-rewrite" -> """
          AFTER UPDATE OF is_read ON track2_mail WHEN NEW.is_read=1
          BEGIN UPDATE track2_mail SET is_read=0 WHERE id=NEW.id; END
          """;
      case "remove-rewrite" -> """
          AFTER UPDATE OF deleted ON track2_mail WHEN NEW.deleted=1
          BEGIN UPDATE track2_mail SET deleted=0 WHERE id=NEW.id; END
          """;
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static void verify(Database db, MailService mail, String mode, long result, long existing)
      throws Exception {
    if (mode.startsWith("legacy-claim")) {
      require(result == 5003 && mail.list(2).getFirst().claimed()
          && scalar(db, "SELECT count(*) FROM mail_currency_meta") == 0,
          "legacy mail without currency metadata still claims normally");
    } else if (mode.startsWith("deliver") || mode.startsWith("escrow")) {
      verifyDelivery(db, mail, mode, result);
    } else if (mode.startsWith("send")) {
      verifySend(db, mail, result);
    } else if (mode.startsWith("claim")) {
      verifyClaim(db, mail, result, existing);
    } else if (mode.startsWith("read")) {
      require(mail.list(2).getFirst().read(), "read state not saved");
    } else {
      require(mail.list(2).isEmpty() && scalar(db, "SELECT deleted FROM track2_mail") == 1,
          "deletion not saved");
    }
  }

  private static void verifyDelivery(Database db, MailService mail, String mode, long id) throws Exception {
    require(id > 0 && scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2 AND gold=3") == 1,
        "exact system delivery");
    require(scalar(db, "SELECT mail_id FROM p4_mail_delivery WHERE source_key='owned-delivery'") == id,
        "exact source receipt");
    var before = rows(db, true);
    require(action(db, mail, mode, 0) == id && rows(db, true).equals(before), "duplicate delivery");
    if (mode.startsWith("escrow")) {
      require(mail.listDetailed(2).getFirst().dia() == 5 && mail.listDetailed(2).getFirst().quartz() == 7,
          "ordinary system currency metadata");
    }
  }

  private static void verifySend(Database db, MailService mail, long id) throws Exception {
    require(id > 0 && scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4750
        && scalar(db, "SELECT dia FROM game_character WHERE id=1") == 880 && mail.getQuartz(1) == 420,
        "sender debit exactly once");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1001") == 0,
        "original item held out of inventory");
    var detail = mail.listDetailed(2).getFirst();
    require(detail.message().id() == id && detail.dia() == 120 && detail.quartz() == 80
        && detail.attachments().size() == 1, "exact mail metadata");
    var item = detail.attachments().getFirst();
    require(item.itemUid() == 1001 && item.enhanceLevel() == 7 && item.stackCount() == 1,
        "exact original mail attachment");
  }

  private static void verifyClaim(Database db, MailService mail, long result, long id) throws Exception {
    require(result == 5250 && scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5250
        && scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1120 && mail.getQuartz(2) == 80,
        "recipient exact single credit");
    require(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2
        && scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=1001") == 7,
        "same enhanced item delivered");
    require(scalar(db, "SELECT count(*) FROM mail_attachments WHERE state='CLAIMED'") == 1
        && scalar(db, "SELECT count(*) FROM mail_currency_meta WHERE claimed_at>0") == 1,
        "all claim metadata committed");
    var before = rows(db, true);
    try {
      mail.claimDetailed(2, id);
      throw new AssertionError("replayed claim succeeded");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().equals("Mail is already claimed"), "wrong replay rejection");
    }
    require(rows(db, true).equals(before), "replayed claim changed state");
  }

  private static List<String> rows(Database db, boolean includeTime) throws SQLException {
    var queries = new ArrayList<String>();
    queries.add("SELECT * FROM game_character ORDER BY id");
    queries.add("SELECT * FROM character_inventory ORDER BY id");
    queries.add("SELECT * FROM p4_mail_delivery ORDER BY owner,source_key");
    queries.add("SELECT * FROM mail_attachments ORDER BY attach_id");
    queries.add("SELECT * FROM character_currency_balance ORDER BY character_id,asset");
    queries.add(includeTime ? "SELECT * FROM track2_mail ORDER BY id" : """
        SELECT id,owner,milestone,title,message,gold,item,quantity,is_read,claimed,deleted
        FROM track2_mail ORDER BY id
        """);
    queries.add(includeTime ? "SELECT * FROM mail_currency_meta ORDER BY mail_id" : """
        SELECT mail_id,sender_id,sender_name,dia,quartz,mail_kind,claimed_at IS NOT NULL
        FROM mail_currency_meta ORDER BY mail_id
        """);
    return queryRows(db, queries);
  }

  private static List<String> queryRows(Database db, List<String> queries) throws SQLException {
    var result = new ArrayList<String>();
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (String query : queries) {
        collectRows(statement, query, result);
      }
    }
    return List.copyOf(result);
  }

  private static void collectRows(java.sql.Statement statement, String query, List<String> result)
      throws SQLException {
    try (var rows = statement.executeQuery(query)) {
      result.add(query);
      while (rows.next()) {
        result.add(rowValues(rows));
      }
    }
  }

  private static String rowValues(java.sql.ResultSet row) throws SQLException {
    var result = new ArrayList<String>();
    for (int index = 1; index <= row.getMetaData().getColumnCount(); index++) {
      result.add(String.valueOf(row.getString(index)));
    }
    return String.join("|", result);
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      require(row.next(), "missing ordinary scalar " + sql);
      return row.getLong(1);
    }
  }

  private static void execute(Database db, String sql) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void require(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }
}
