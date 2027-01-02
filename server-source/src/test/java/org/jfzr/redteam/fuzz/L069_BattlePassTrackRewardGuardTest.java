// 【模块职责】验证 L069_BattlePassTrackRewardGuard 在正常道具、缺表/缺道具/PENDING/部分缺失回滚及纯金币档位下的 fail-closed 契约。
// 【上游入口与下游输出】在隔离临时 SQLite 上构造 ItemInfo、inventory_tab_map 与 progression_reward_claim，驱动 P12WaveStateDao.runAtomic 与守卫胶囊。
// 【线程模型与不变量】单测独占临时库并在退出时清理；异常拒绝路径必须完整回滚，确保 progression_reward_claim 为 0 行且金币无漂移。
// 【安全修改指南】运行 build.py 后编译并执行 org.jfzr.redteam.fuzz.L069_BattlePassTrackRewardGuardTest。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.ProgressionRewardGrantor;
import org.jfzr.redteam.guards.L069_BattlePassTrackRewardGuard;

/** Verification unit tests for {@link L069_BattlePassTrackRewardGuard}. */
public final class L069_BattlePassTrackRewardGuardTest {
  private static final int CHAR_ID = 701;
  private static final long INITIAL_GOLD = 10_000L;
  private static final String STONE_ID = "Event_Bind_EnhanceStone";
  private static final String POTION_ID = "Event_Bind_HpPotion";
  private static final String PENDING_ID = "Event_Pending_Box";
  private static final String MISSING_ID = "Event_Missing_Item";

  private int assertions;

  public static void main(String[] args) throws Exception {
    L069_BattlePassTrackRewardGuardTest suite = new L069_BattlePassTrackRewardGuardTest();
    suite.runAll();
    System.out.println(
        "L069_BattlePassTrackRewardGuardTest PASS (" + suite.assertions + " assertions)");
  }

  private void runAll() throws Exception {
    testValidConfiguredItemsPassAndCommitClaim();
    testMissingItemInfoTableRejectsAndRollsBack();
    testMissingInventoryTabMapTableRejectsAndRollsBack();
    testMissingItemRowRejectsAndRollsBack();
    testPendingItemRejectsAndRollsBack();
    testPartialMissingMultiItemTierRollsBackAtomically();
    testPureGoldTierPassesEvenWithoutCatalogTables();
    testInvalidArgumentsAndMalformedEntriesRejected();
  }

  private void testValidConfiguredItemsPassAndCommitClaim() throws Exception {
    withFixture(
        true,
        true,
        (db, dao) -> {
          Map<String, Integer> configured = orderedMap(STONE_ID, 3, POTION_ID, 2);
          Map<String, Integer> granted =
              dao.runAtomic(
                  true,
                  conn -> executeGuardedClaim(conn, "S1_g1_s10", configured, 2000L));
          check(granted.equals(configured), "normal tier returns all configured items");
          check(claimRowCount(db) == 1, "normal tier writes exactly 1 progression_reward_claim row");
          check(readGold(db) == INITIAL_GOLD + 2000L, "normal tier credits gold");
        });
  }

  private void testMissingItemInfoTableRejectsAndRollsBack() throws Exception {
    withFixture(
        false,
        true,
        (db, dao) -> {
          Map<String, Integer> configured = Map.of(STONE_ID, 1);
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn -> executeGuardedClaim(conn, "S1_g1_s1", configured, 500L)),
              "missing ItemInfo table must throw BusinessRejectionException");
          check(claimRowCount(db) == 0, "missing ItemInfo leaves 0 progression_reward_claim rows");
          check(readGold(db) == INITIAL_GOLD, "missing ItemInfo leaves gold unchanged");
        });
  }

  private void testMissingInventoryTabMapTableRejectsAndRollsBack() throws Exception {
    withFixture(
        true,
        false,
        (db, dao) -> {
          Map<String, Integer> configured = Map.of(STONE_ID, 1);
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn -> executeGuardedClaim(conn, "S1_g1_s2", configured, 500L)),
              "missing inventory_tab_map table must throw BusinessRejectionException");
          check(
              claimRowCount(db) == 0,
              "missing inventory_tab_map leaves 0 progression_reward_claim rows");
          check(readGold(db) == INITIAL_GOLD, "missing inventory_tab_map leaves gold unchanged");
        });
  }

  private void testMissingItemRowRejectsAndRollsBack() throws Exception {
    withFixture(
        true,
        true,
        (db, dao) -> {
          Map<String, Integer> configured = Map.of(MISSING_ID, 1);
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn -> executeGuardedClaim(conn, "S1_g1_s3", configured, 500L)),
              "absent ItemInfo row must throw BusinessRejectionException");
          check(claimRowCount(db) == 0, "absent item leaves 0 progression_reward_claim rows");
          check(readGold(db) == INITIAL_GOLD, "absent item leaves gold unchanged");
        });
  }

  private void testPendingItemRejectsAndRollsBack() throws Exception {
    withFixture(
        true,
        true,
        (db, dao) -> {
          Map<String, Integer> configured = Map.of(PENDING_ID, 1);
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn -> executeGuardedClaim(conn, "S1_g1_s4", configured, 500L)),
              "PENDING InventoryTab item must throw BusinessRejectionException");
          check(claimRowCount(db) == 0, "PENDING item leaves 0 progression_reward_claim rows");
          check(readGold(db) == INITIAL_GOLD, "PENDING item leaves gold unchanged");
        });
  }

  private void testPartialMissingMultiItemTierRollsBackAtomically() throws Exception {
    withFixture(
        true,
        true,
        (db, dao) -> {
          Map<String, Integer> partialMissing = orderedMap(STONE_ID, 5, MISSING_ID, 1);
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn -> executePreWriteThenGuard(conn, "S1_g2_s50", partialMissing, 10_000L)),
              "partial missing multi-item tier must throw BusinessRejectionException");
          check(
              claimRowCount(db) == 0,
              "partial missing multi-item tier rolls back progression_reward_claim to 0 rows");
          check(
              readGold(db) == INITIAL_GOLD,
              "partial missing multi-item tier rolls back gold changes");

          Map<String, Integer> partialPending = orderedMap(STONE_ID, 5, PENDING_ID, 1);
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn -> executePreWriteThenGuard(conn, "S1_g2_s40", partialPending, 5_000L)),
              "partial PENDING multi-item tier must throw BusinessRejectionException");
          check(
              claimRowCount(db) == 0,
              "partial PENDING multi-item tier rolls back progression_reward_claim to 0 rows");
        });
  }

  private void testPureGoldTierPassesEvenWithoutCatalogTables() throws Exception {
    withFixture(
        false,
        false,
        (db, dao) -> {
          Map<String, Integer> granted =
              dao.runAtomic(
                  true,
                  conn -> executeGuardedClaim(conn, "S1_g1_gold_only", Map.of(), 1500L));
          check(granted.isEmpty(), "pure gold tier returns empty item map");
          check(
              claimRowCount(db) == 1,
              "pure gold tier commits progression_reward_claim without ItemInfo tables");
          check(readGold(db) == INITIAL_GOLD + 1500L, "pure gold tier credits gold");
        });
  }

  private void testInvalidArgumentsAndMalformedEntriesRejected() throws Exception {
    withFixture(
        true,
        true,
        (db, dao) -> {
          try {
            L069_BattlePassTrackRewardGuard.requireAllUsableItemsInTx(null, Map.of());
            throw new AssertionError("null connection must throw IllegalArgumentException");
          } catch (IllegalArgumentException expected) {
            assertions++;
          }
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn ->
                          L069_BattlePassTrackRewardGuard.requireAllUsableItemsInTx(
                              conn, Map.of(STONE_ID, 0))),
              "non-positive quantity must throw BusinessRejectionException");
          expectRejected(
              () ->
                  dao.runAtomic(
                      true,
                      conn ->
                          L069_BattlePassTrackRewardGuard.requireAllUsableItemsInTx(
                              conn, Map.of("   ", 1))),
              "blank itemId must throw BusinessRejectionException");
        });
  }

  private Map<String, Integer> executeGuardedClaim(
      Connection conn, String rewardKey, Map<String, Integer> configured, long gold)
      throws SQLException {
    ProgressionRewardGrantor.ensureSchema(conn);
    Map<String, Integer> usable =
        L069_BattlePassTrackRewardGuard.requireAllUsableItemsInTx(conn, configured);
    insertClaimRow(conn, rewardKey, usable, gold);
    addGold(conn, gold);
    return usable;
  }

  private Map<String, Integer> executePreWriteThenGuard(
      Connection conn, String rewardKey, Map<String, Integer> configured, long gold)
      throws SQLException {
    ProgressionRewardGrantor.ensureSchema(conn);
    addGold(conn, gold);
    insertClaimRow(conn, rewardKey, configured, gold);
    return L069_BattlePassTrackRewardGuard.requireAllUsableItemsInTx(conn, configured);
  }

  private void insertClaimRow(
      Connection conn, String rewardKey, Map<String, Integer> items, long gold)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO progression_reward_claim"
            + "(character_id,reward_scope,reward_key,items_summary,gold_granted,claimed_at) "
            + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, CHAR_ID);
      ps.setString(2, ProgressionRewardGrantor.SCOPE_BATTLE_PASS);
      ps.setString(3, rewardKey);
      ps.setString(4, items.toString());
      ps.setLong(5, gold);
      ps.setLong(6, System.currentTimeMillis() / 1000L);
      ps.executeUpdate();
    }
  }

  private void addGold(Connection conn, long delta) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold = gold + ? WHERE id = ?")) {
      ps.setLong(1, delta);
      ps.setInt(2, CHAR_ID);
      ps.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface FixtureCase {
    void run(Database db, P12WaveStateDao dao) throws Exception;
  }

  private void withFixture(boolean createItemInfo, boolean createTabMap, FixtureCase testCase)
      throws Exception {
    Path dbFile = Files.createTempFile("l069-bp-track-guard-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedFixture(db, createItemInfo, createTabMap);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      try {
        testCase.run(db, dao);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void seedFixture(Database db, boolean createItemInfo, boolean createTabMap)
      throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      ProgressionRewardGrantor.ensureSchema(conn);
      st.execute("INSERT INTO account(id,login,cash_point) VALUES(701,'l069_bp_user',1000)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
              + CHAR_ID + ",701,0,'BpHero',60," + INITIAL_GOLD + ")");
      if (createTabMap) {
        st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
        st.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
        st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB',2,'ROLE')");
        st.execute("INSERT INTO inventory_tab_map VALUES('PENDING',99,'ROLE')");
      }
      if (createItemInfo) {
        st.execute(
            "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT)");
        st.execute("INSERT INTO ItemInfo VALUES(1,'" + STONE_ID + "','MATERIAL_TAB')");
        st.execute("INSERT INTO ItemInfo VALUES(2,'" + POTION_ID + "','CONSUME_TAB')");
        st.execute("INSERT INTO ItemInfo VALUES(3,'" + PENDING_ID + "','PENDING')");
      }
    }
  }

  private int claimRowCount(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id = ?")) {
      ps.setInt(1, CHAR_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private long readGold(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, CHAR_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private Map<String, Integer> orderedMap(String k1, int v1, String k2, int v2) {
    Map<String, Integer> map = new LinkedHashMap<>();
    map.put(k1, v1);
    map.put(k2, v2);
    return map;
  }

  private void expectRejected(Runnable action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}
