// 【模块职责】回归验证 CardDeckSupport 零持有卡牌过滤、过期槽位清理及 p9_card_deck_summary 触发器去重。
// 【上下游】直接测试 CardDeckSupport、Phase9WireCardCollection、Phase9Expansion 触发器与 CollectionPassiveService。
// 【线程模型与不变量】仅使用临时目录与隔离 SQLite 库；不修改生产数据，验证单套触发器与 count>0 过滤不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】先执行 python3 server-source/build.py，再运行本回归与 LoopG07CollectionSoulRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class CardDeckZeroCountRegression {
  private static int assertions;

  private CardDeckZeroCountRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("CardDeckZeroCountRegression failed: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("card-deck-zero-count-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      testZeroCountFilteringAndReequip(tmpDir.resolve("zero.db"), resRoot.toString());
      testDeletedCardPruning(tmpDir.resolve("deleted.db"), resRoot.toString());
      testPhase9FirstThenCardDeckTriggers(tmpDir.resolve("p9-first.db"), resRoot.toString());
      testCardDeckFirstThenPhase9Triggers(tmpDir.resolve("cd-first.db"), resRoot.toString());
      testStandaloneCardDeckTriggers(tmpDir.resolve("standalone.db"), resRoot.toString());
      System.out.println("PASS CardDeckZeroCountRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testZeroCountFilteringAndReequip(Path dbPath, String root) throws Exception {
    try (Database db = openSeededDb(dbPath)) {
      Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 1000L);
      check(Phase9WireCardCollection.listDeckSlots(db, 1L).size() == 1, "初始装配返回 1 个槽位");
      CardDeckSupport.DeckSummary before = Phase9WireCardCollection.deckSummary(db, 1L);
      check(
          before.equippedCount() == 1
              && before.totalStarLevel() == 5
              && Double.valueOf(12.0).equals(before.staticPassiveStats().get("AttackPower")),
          "初始汇总包含已装配卡牌星级与 AttackPower");
      check(
          Double.valueOf(12.0)
              .equals(CollectionPassiveService.bonuses(db, root, 101L).get("AttackPower")),
          "被动缓存包含已装配卡牌 AttackPower");

      execSql(db, "UPDATE account_login_card SET count=0 WHERE account_id=1 AND card_id='Card_Alpha'");
      check(
          Phase9WireCardCollection.listDeckSlots(db, 1L).isEmpty(),
          "卡牌数量归零后 listDeckSlots 立即过滤零持有卡牌");

      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        CardDeckSupport.persistSummary(conn, 1L, root);
        tx.commit();
      }
      CollectionPassiveService.invalidateAccount(1L);

      CardDeckSupport.DeckSummary afterZero = Phase9WireCardCollection.deckSummary(db, 1L);
      check(
          afterZero.equippedCount() == 0
              && afterZero.totalStarLevel() == 0
              && afterZero.staticPassiveStats().isEmpty(),
          "persistSummary 将零持有卡牌的 equippedCount、totalStarLevel 与静态被动归零");
      check(
          CollectionPassiveService.bonuses(db, root, 101L).isEmpty(),
          "零持有卡牌归零后不再贡献被动属性");
      check(
          scalarLong(db, "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=1") == 0,
          "persistSummary 清理零持有卡牌的过期占位槽位");

      // Re-acquire Card_Alpha and equip into a different slot without UNIQUE(account_id, card_id) conflict
      execSql(db, "UPDATE account_login_card SET count=1 WHERE account_id=1 AND card_id='Card_Alpha'");
      Phase9WireCardCollection.equipDeckSlot(db, 1L, 2, "Card_Alpha", root, 1005L);
      List<CardDeckSupport.DeckSlot> reequipped = Phase9WireCardCollection.listDeckSlots(db, 1L);
      check(
          reequipped.size() == 1 && reequipped.get(0).slotIndex() == 2,
          "重新获得卡牌后可无冲突装配到新槽位");
      CardDeckSupport.DeckSummary restored = Phase9WireCardCollection.deckSummary(db, 1L);
      check(
          restored.equippedCount() == 1
              && restored.totalStarLevel() == 5
              && Double.valueOf(12.0).equals(restored.staticPassiveStats().get("AttackPower")),
          "重新装配后汇总与静态被动属性恢复正常");
    }
  }

  private static void testDeletedCardPruning(Path dbPath, String root) throws Exception {
    try (Database db = openSeededDb(dbPath)) {
      Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 1000L);
      execSql(db, "DELETE FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'");
      check(
          Phase9WireCardCollection.listDeckSlots(db, 1L).isEmpty(),
          "卡牌记录删除后 listDeckSlots 不再返回幽灵槽位");
      Phase9WireCardCollection.equipDeckSlot(db, 1L, 1, "Card_Beta", root, 1001L);
      check(
          scalarLong(db, "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=1") == 1,
          "装备其他卡牌时同步清理已删除卡牌的过期占位");
      CardDeckSupport.DeckSummary summary = Phase9WireCardCollection.deckSummary(db, 1L);
      check(
          summary.equippedCount() == 1
              && summary.totalStarLevel() == 3
              && Double.valueOf(3.0).equals(summary.staticPassiveStats().get("CritRate"))
              && !summary.staticPassiveStats().containsKey("AttackPower"),
          "汇总仅包含当前有效持有卡牌 Card_Beta");
    }
  }

  private static void testPhase9FirstThenCardDeckTriggers(Path dbPath, String root)
      throws Exception {
    try (Database db = openSeededDb(dbPath)) {
      Phase9Endgame.install(db);
      try (Connection conn = db.open()) {
        CardDeckSupport.ensureSchema(conn);
      }
      assertSingleTriggerSetAndSingleIncrement(db, root, "p9_rev_p9_card_deck_summary_");
    }
  }

  private static void testCardDeckFirstThenPhase9Triggers(Path dbPath, String root)
      throws Exception {
    try (Database db = openSeededDb(dbPath)) {
      try (Connection conn = db.open()) {
        CardDeckSupport.ensureSchema(conn);
      }
      Phase9Endgame.install(db);
      // Next persistSummary (without even calling ensureSchema) must drop legacy duplicates
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        CardDeckSupport.persistSummary(conn, 1L, root);
        tx.commit();
      }
      assertSingleTriggerSetAndSingleIncrement(db, root, "p9_rev_p9_card_deck_summary_");
    }
  }

  private static void testStandaloneCardDeckTriggers(Path dbPath, String root) throws Exception {
    try (Database db = openSeededDb(dbPath)) {
      try (Connection conn = db.open()) {
        CardDeckSupport.ensureSchema(conn);
      }
      assertSingleTriggerSetAndSingleIncrement(db, root, "p9_rev_card_deck_summary_");
    }
  }

  private static void assertSingleTriggerSetAndSingleIncrement(
      Database db, String root, String expectedPrefix) throws Exception {
    long totalOnSummary =
        scalarLong(
            db,
            "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND tbl_name='p9_card_deck_summary'");
    check(totalOnSummary == 3, "p9_card_deck_summary 上仅保留一套 3 个修订触发器");
    long matchingPrefix =
        scalarLong(
            db,
            "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND tbl_name='p9_card_deck_summary'"
                + " AND name LIKE '"
                + expectedPrefix
                + "%'");
    check(matchingPrefix == 3, "保留的触发器前缀应为 " + expectedPrefix);

    long revBeforeInsert = revisionOf(db, 101L);
    execSql(
        db,
        "INSERT OR REPLACE INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES (1,'probe_metric',1.0,0)");
    check(
        revisionOf(db, 101L) == revBeforeInsert + 1,
        "单次 INSERT p9_card_deck_summary 仅递增 p3_status_revision 一次");

    long revBeforeUpdate = revisionOf(db, 101L);
    execSql(
        db,
        "UPDATE p9_card_deck_summary SET stat_value=2.0 WHERE account_id=1 AND stat_key='probe_metric'");
    check(
        revisionOf(db, 101L) == revBeforeUpdate + 1,
        "单次 UPDATE p9_card_deck_summary 仅递增 p3_status_revision 一次");

    long revBeforeDelete = revisionOf(db, 101L);
    execSql(
        db,
        "DELETE FROM p9_card_deck_summary WHERE account_id=1 AND stat_key='probe_metric'");
    check(
        revisionOf(db, 101L) == revBeforeDelete + 1,
        "单次 DELETE p9_card_deck_summary 仅递增 p3_status_revision 一次");

    // Equip flow must not double-increment: 0 deleted + 6 inserted rows (5 base + 1 AttackPower) = +6
    execSql(db, "DELETE FROM p9_card_deck_summary WHERE account_id=1");
    long revBeforeEquip = revisionOf(db, 101L);
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 2000L);
    check(
        revisionOf(db, 101L) == revBeforeEquip + 6,
        "equipDeckSlot 写入 6 条汇总行时 p3_status_revision 精确递增 6 而非 12");
  }

  private static Database openSeededDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE p3_status_revision (character_id INTEGER PRIMARY KEY,"
            + " revision INTEGER NOT NULL DEFAULT 0)");
    execSql(
        db,
        "CREATE TABLE account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
            + " count INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 0,"
            + " win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0,"
            + " lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
    execSql(db, "INSERT INTO account VALUES (1, 'hero')");
    execSql(db, "INSERT INTO game_character VALUES (101, 1, 'HeroA', 60, 50000)");
    execSql(db, "INSERT INTO p3_status_revision VALUES (101, 10)");
    execSql(db, "INSERT INTO account_login_card VALUES (1, 'Card_Alpha', 2, 5, 3, 1, 2)");
    execSql(db, "INSERT INTO account_login_card VALUES (1, 'Card_Beta', 1, 3, 0, 0, 0)");
    return db;
  }

  private static Path prepareResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Alpha"/>
            <RewardStatus><item><key value="AttackPower"/><value value="12.0"/></item></RewardStatus>
          </item>
          <item><Id value="Card_Beta"/>
            <RewardStatus><item><key value="CritRate"/><value value="3.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  private static long revisionOf(Database db, long characterId) throws Exception {
    return scalarLong(
        db, "SELECT revision FROM p3_status_revision WHERE character_id=" + characterId);
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }
}
