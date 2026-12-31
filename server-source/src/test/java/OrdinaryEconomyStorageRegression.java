// 【职责】现有Phase D回归中普通托管库存、UID序列、钱包和邮件写入失败/重试用例。
// 【上下游】自建临时合成角色及真实SQLite事务，完全不涉及原玩家或接入身份。
// 【不变量】普通数量与价格不改；写入失败整个库存和钱款不变，正常重试一次。
// 【修改指南】仅用普通合法对象及模拟数据库失败，不构造网络请求或权限绕过。
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;

final class OrdinaryEconomyStorageRegression {
  private static final long BASE = 0x5000000000000001L;
  private OrdinaryEconomyStorageRegression() {}

  static void run(Database db, String mode) throws Exception {
    long seeded = TradeModels.runImmediate(db, TradeModels::allocateSplitUid);
    need(seeded == BASE, "ordinary initial split UID");
    long mailId = setupMail(db, mode);
    if (!mode.endsWith("-normal")) {
      requireRollback(db, mode, mailId);
    }
    long result = apply(db, mode, mailId);
    verify(db, mode, result, mailId);
    System.out.println("PASS ordinary storage " + mode + " exact rollback and normal retry");
  }

  private static long setupMail(Database db, String mode) throws Exception {
    try (var connection = db.open()) {
      MailService.ensureSchema(connection);
    }
    if (mode.startsWith("mail-claim")) {
      var sent = new MailService(db).sendMail(1L, "Bob", "Practice", "Owned test", 250L, 0L, 0L, List.of());
      return sent.mailId();
    }
    return 0L;
  }

  private static void requireRollback(Database db, String mode, long mailId) throws Exception {
    List<String> before = rows(db);
    execute(db, trigger(mode));
    try {
      apply(db, mode, mailId);
      throw new AssertionError("ordinary storage failure returned instead of rejecting " + mode);
    } catch (SQLException | IllegalStateException rejected) {
      need(rejected.getMessage() != null && !rejected.getMessage().isBlank(), "ordinary write error");
    }
    need(before.equals(rows(db)), "ordinary storage rollback " + mode);
    execute(db, "DROP TRIGGER ordinary_fault");
  }

  private static long apply(Database db, String mode, long mailId) throws Exception {
    if (mode.startsWith("mail-send")) {
      return new MailService(db).sendMail(1L, "Bob", "Practice", "Owned test", 250L, 0L, 0L, List.of()).mailId();
    }
    if (mode.startsWith("mail-claim")) {
      return new MailService(db).claimDetailed(2L, mailId).gold();
    }
    return TradeModels.runImmediate(db, connection -> {
      if (mode.startsWith("restore")) {
        TradeModels.insertRestoredItem(connection, 2L,
            new EscrowedItemSpec(9001L, 9001L, "Material_Ore_01", 13L,
                "LOW", 0d, 2, 0, "ordinary", 3, 0));
        return 9001L;
      }
      if (mode.startsWith("whole")) {
        return TradeModels.extractItemForEscrow(connection, 1L, 0, 0, 1, 1001L).itemUid();
      }
      if (mode.startsWith("partial")) {
        return TradeModels.extractItemForEscrow(connection, 1L, 3, 0, 3, 1003L).itemUid();
      }
      if (mode.startsWith("wallet-gold")) {
        return TradeModels.adjustCharacterCurrency(connection, 1L, "gold", -125L);
      }
      if (mode.startsWith("wallet-dia")) {
        return TradeModels.adjustCharacterCurrency(connection, 1L, "dia", -75L);
      }
      if (mode.startsWith("sequence")) {
        return TradeModels.allocateSplitUid(connection);
      }
      throw new IllegalArgumentException("unknown ordinary storage mode " + mode);
    });
  }

  private static void verify(Database db, String mode, long result, long mailId) throws Exception {
    if (mode.startsWith("restore")) {
      need(result == 9001L && scalar(db, """
          SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=9001
          AND item_id='Material_Ore_01' AND item_row_id=13 AND grade='LOW'
          AND stack_count=2 AND option_choice='ordinary' AND tab=3 AND slot_index=0
          """) == 1L, "exact restored item");
    } else if (mode.startsWith("whole")) {
      need(result == 1001L && scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1001") == 0L,
          "whole item removed once");
    } else if (mode.startsWith("partial")) {
      need(result == BASE + 1L && scalar(db, "SELECT stack_count FROM character_inventory WHERE item_serial=1003")
          == 7L, "partial stack conservation");
    } else if (mode.startsWith("wallet-gold")) {
      need(result == 4875L && scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4875L, "exact gold");
    } else if (mode.startsWith("wallet-dia")) {
      need(result == 925L && scalar(db, "SELECT dia FROM game_character WHERE id=1") == 925L, "exact dia");
    } else if (mode.startsWith("sequence")) {
      need(result == BASE + 1L && scalar(db, "SELECT next_uid FROM economy_uid_seq") == BASE + 2L,
          "sequence committed once");
    } else {
      verifyMail(db, mode, result, mailId);
    }
  }

  private static void verifyMail(Database db, String mode, long result, long mailId) throws Exception {
    need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4750L, "single sender debit");
    if (mode.startsWith("mail-send")) {
      need(result > 0 && scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2 AND gold=250") == 1L,
          "exact sent mail");
      need(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "recipient not yet credited");
    } else {
      need(mailId > 0 && result == 5250L && scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5250L,
          "single actual credit");
      need(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2 AND claimed=1") == 1L,
          "exact claimed row");
    }
  }

  private static String trigger(String mode) {
    String definition = switch (mode) {
      case "restore-delete" -> "AFTER INSERT ON character_inventory WHEN NEW.item_serial=9001"
          + " BEGIN DELETE FROM character_inventory WHERE id=NEW.id; END";
      case "restore-stack" -> "AFTER INSERT ON character_inventory WHEN NEW.item_serial=9001"
          + " BEGIN UPDATE character_inventory SET stack_count=NEW.stack_count+1 WHERE id=NEW.id; END";
      case "restore-option" -> "AFTER INSERT ON character_inventory WHEN NEW.item_serial=9001"
          + " BEGIN UPDATE character_inventory SET option_choice='changed' WHERE id=NEW.id; END";
      case "restore-ignore" -> "BEFORE INSERT ON character_inventory WHEN NEW.item_serial=9001"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "whole-reinsert" -> """
          AFTER DELETE ON character_inventory WHEN OLD.item_serial=1001 BEGIN
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice,expire_time)
          VALUES(OLD.id,OLD.character_id,OLD.slot_key,OLD.slot_index,OLD.item_serial,OLD.item_serial_hi,
              OLD.item_id,OLD.item_row_id,OLD.grade,OLD.durability,OLD.stack_count,OLD.equipped,
              OLD.tab,OLD.enhance_level,OLD.option_choice,OLD.expire_time);
          END
          """;
      case "whole-ignore" -> "BEFORE DELETE ON character_inventory WHEN OLD.item_serial=1001"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "partial-rewrite" -> "AFTER UPDATE OF stack_count ON character_inventory WHEN NEW.item_serial=1003"
          + " BEGIN UPDATE character_inventory SET stack_count=OLD.stack_count WHERE id=NEW.id; END";
      case "partial-ignore" -> "BEFORE UPDATE OF stack_count ON character_inventory WHEN NEW.item_serial=1003"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "wallet-gold-rewrite", "mail-send-rewrite" -> "AFTER UPDATE OF gold ON game_character WHEN NEW.id=1"
          + " BEGIN UPDATE game_character SET gold=NEW.gold+1 WHERE id=1; END";
      case "wallet-dia-rewrite" -> "AFTER UPDATE OF dia ON game_character WHEN NEW.id=1"
          + " BEGIN UPDATE game_character SET dia=NEW.dia+1 WHERE id=1; END";
      case "wallet-gold-ignore" -> "BEFORE UPDATE OF gold ON game_character WHEN NEW.id=1"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "mail-claim-rewrite" -> "AFTER UPDATE OF gold ON game_character WHEN NEW.id=2"
          + " BEGIN UPDATE game_character SET gold=NEW.gold+1 WHERE id=2; END";
      case "sequence-rewrite" -> "AFTER UPDATE OF next_uid ON economy_uid_seq"
          + " BEGIN UPDATE economy_uid_seq SET next_uid=OLD.next_uid WHERE id=1; END";
      case "sequence-ignore" -> "BEFORE UPDATE ON economy_uid_seq BEGIN SELECT RAISE(IGNORE); END";
      default -> throw new IllegalArgumentException("unknown ordinary storage fault " + mode);
    };
    return "CREATE TRIGGER ordinary_fault " + definition;
  }

  private static List<String> rows(Database db) throws Exception {
    var result = new ArrayList<String>();
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String table : List.of("game_character", "character_inventory", "economy_uid_seq",
          "track2_mail", "mail_currency_meta", "mail_attachments", "character_currency_balance")) {
        collect(statement, table, result);
      }
    }
    return List.copyOf(result);
  }

  private static void collect(Statement statement, String table, List<String> result) throws Exception {
    try (var rows = statement.executeQuery("SELECT * FROM " + table + " ORDER BY 1")) {
      result.add(table);
      while (rows.next()) {
        StringBuilder line = new StringBuilder();
        for (int column = 1; column <= rows.getMetaData().getColumnCount(); ++column) {
          line.append(rows.getString(column)).append('|');
        }
        result.add(line.toString());
      }
    }
  }

  private static void execute(Database db, String text) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute(text);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      need(row.next(), sql);
      return row.getLong(1);
    }
  }

  private static void need(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }
}
