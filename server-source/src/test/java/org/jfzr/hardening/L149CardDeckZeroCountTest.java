// 【模块职责】验证 CardDeckSupport.readDeckSlots 过滤 count<=0 幽灵卡与汇总/被动缓存一致性。
// 【上下游】测试 CardDeckSupport、Phase9WireCardCollection 与 CollectionPassiveService。
// 【线程模型与不变量】使用隔离临时 SQLite 与合成 SDB XML；读路径无写副作用，不隐式删槽，零数量卡不注入被动属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.CardDeckSupport;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireCardCollection;

public final class L149CardDeckZeroCountTest {
  private static int assertions;

  private L149CardDeckZeroCountTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L149 zero-count assertion failed: " + label);
    }
    assertions++;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }

  private static Path prepareResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Ghost"/>
            <RewardStatus><item><key value="AttackPower"/><value value="50.0"/></item></RewardStatus>
          </item>
          <item><Id value="Card_Valid"/>
            <RewardStatus>
              <item><key value="AttackPower"/><value value="12.0"/></item>
              <item><key value="Defense"/><value value="30.0"/></item>
            </RewardStatus>
          </item>
          <item><Id value="Card_Negative"/>
            <RewardStatus><item><key value="CritRate"/><value value="15.0"/></item></RewardStatus>
          </item>
          <item><Id value="Card_Helper"/>
            <RewardStatus><item><key value="MaxHp"/><value value="5.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE p4_account_collection (account_id INTEGER NOT NULL,"
            + " category TEXT NOT NULL, collection_id TEXT NOT NULL,"
            + " PRIMARY KEY(account_id,category,collection_id))");
    execSql(
        db,
        "CREATE TABLE account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
            + " count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0,"
            + " win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0,"
            + " lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000)");
    execSql(db, "INSERT INTO game_character VALUES (102,1,'HeroB',60,50000)");
    execSql(
        db,
        "INSERT INTO RandomCardInfo VALUES"
            + " ('Card_Ghost','HIGH'),"
            + " ('Card_Valid','RARE'),"
            + " ('Card_Negative','LOW'),"
            + " ('Card_Helper','LOW')");
  }

  private static void setupMixedDeck(Database db, String root) throws Exception {
    Phase9WireCardCollection.collectCards(db, 1L, "Card_Ghost", 1, root);
    Phase9WireCardCollection.collectCards(db, 1L, "Card_Valid", 1, root);
    Phase9WireCardCollection.collectCards(db, 1L, "Card_Negative", 1, root);
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Ghost", root, 1000L);
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 1, "Card_Valid", root, 1001L);
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 2, "Card_Negative", root, 1002L);
    execSql(
        db,
        "UPDATE account_login_card SET count=0, level=3, win_count=5, draw_count=2, lose_count=1"
            + " WHERE account_id=1 AND card_id='Card_Ghost'");
    execSql(
        db,
        "UPDATE account_login_card SET count=1, level=2, win_count=4, draw_count=1, lose_count=0"
            + " WHERE account_id=1 AND card_id='Card_Valid'");
    execSql(
        db,
        "UPDATE account_login_card SET count=-1, level=5, win_count=9, draw_count=3, lose_count=2"
            + " WHERE account_id=1 AND card_id='Card_Negative'");
  }

  private static void testMixedValidGhostAndNegative(Database db, String root) throws Exception {
    List<CardDeckSupport.DeckSlot> slots = Phase9WireCardCollection.listDeckSlots(db, 1L);
    check(slots.size() == 1, "listDeckSlots returns only count>0 card: " + slots);
    check(slots.get(0).slotIndex() == 1, "remaining slot index is 1");
    check("Card_Valid".equals(slots.get(0).cardId()), "remaining card is Card_Valid");
    check(slots.get(0).count() == 1, "remaining card count is 1");
    check(
        scalar(db, "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=1") == 3,
        "listDeckSlots has no write side effects on p9_card_deck_slot");

    Phase9WireCardCollection.collectCards(db, 1L, "Card_Helper", 1, root);

    CardDeckSupport.DeckSummary summary = Phase9WireCardCollection.deckSummary(db, 1L);
    check(summary.equippedCount() == 1, "summary equippedCount excludes count<=0 cards");
    check(summary.totalStarLevel() == 2, "summary totalStarLevel matches only Card_Valid");
    check(summary.totalWins() == 4, "summary totalWins matches only Card_Valid");
    check(summary.totalDraws() == 1, "summary totalDraws matches only Card_Valid");
    check(summary.totalLosses() == 0, "summary totalLosses matches only Card_Valid");
    check(
        summary.staticPassiveStats().equals(Map.of("AttackPower", 12.0, "Defense", 30.0)),
        "summary staticPassiveStats matches only Card_Valid: " + summary.staticPassiveStats());

    for (long charId : List.of(101L, 102L)) {
      Map<String, Double> bonuses = CollectionPassiveService.bonuses(db, root, charId);
      check(
          bonuses.equals(Map.of("AttackPower", 12.0, "Defense", 30.0)),
          "bonuses for char " + charId + " exclude ghost/negative cards: " + bonuses);
    }
    CollectionPassiveService.invalidateAll();
    Map<String, Double> cold = CollectionPassiveService.bonuses(db, root, 101L);
    check(
        cold.equals(Map.of("AttackPower", 12.0, "Defense", 30.0)),
        "cold bonuses match refreshed summary: " + cold);
    check(
        scalar(db, "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=1") == 3,
        "persistSummary preserves p9_card_deck_slot rows without implicit delete");
  }

  private static void testAllZeroAndExplicitUnequip(Database db, String root) throws Exception {
    execSql(
        db,
        "UPDATE account_login_card SET count=0 WHERE account_id=1 AND card_id='Card_Valid'");
    check(
        Phase9WireCardCollection.listDeckSlots(db, 1L).isEmpty(),
        "listDeckSlots empty when all equipped cards have count<=0");

    Phase9WireCardCollection.collectCards(db, 1L, "Card_Helper", 1, root);

    CardDeckSupport.DeckSummary emptySummary = Phase9WireCardCollection.deckSummary(db, 1L);
    check(emptySummary.equippedCount() == 0, "all-zero summary equippedCount is 0");
    check(emptySummary.totalStarLevel() == 0, "all-zero summary totalStarLevel is 0");
    check(emptySummary.totalWins() == 0, "all-zero summary totalWins is 0");
    check(emptySummary.totalDraws() == 0, "all-zero summary totalDraws is 0");
    check(emptySummary.totalLosses() == 0, "all-zero summary totalLosses is 0");
    check(
        emptySummary.staticPassiveStats().isEmpty(),
        "all-zero summary has no static passive stats: " + emptySummary.staticPassiveStats());
    check(
        scalar(
                db,
                "SELECT count(*) FROM p9_card_deck_summary"
                    + " WHERE account_id=1 AND is_static_stat=1")
            == 0,
        "no is_static_stat=1 rows remain when all equipped cards have count<=0");
    check(
        CollectionPassiveService.bonuses(db, root, 101L).isEmpty(),
        "CollectionPassiveService.bonuses empty when all equipped cards have count<=0");

    Phase9WireCardCollection.unequipDeckSlot(db, 1L, 0, root);
    check(
        scalar(db, "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=1") == 2,
        "explicit unequipDeckSlot on ghost slot still satisfies DELETE==1 contract");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l149-card-deck-zero-count-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("l149-zero-count.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        setupMixedDeck(db, resRoot.toString());
        testMixedValidGhostAndNegative(db, resRoot.toString());
        testAllZeroAndExplicitUnequip(db, resRoot.toString());
      }
      System.out.println("PASS L149CardDeckZeroCountTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
