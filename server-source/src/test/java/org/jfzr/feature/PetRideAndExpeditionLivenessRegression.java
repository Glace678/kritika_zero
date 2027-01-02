// 【模块职责】验证随从骑乘只读存活过滤、远征账本统一背包存活守卫与精简夹具表兼容性。
// 【上下游】联动 PetAndServantLifecycleService、Phase9PetExpeditionLedger 与 Phase9WirePetGarden，在独立临时 SQLite 库中端到端校验。
// 【线程模型与不变量】每组用例独占临时数据库；只读查询零写锁（验证 ?mode=ro）；过期/负槽位/零堆叠/删行宠物不泄漏骑乘态或远征属性。
// 【修改后的验证入口】先执行 python3 server-source/build.py，再编译运行本类及 PetAndServantLifecycleRegression、L147PetInventoryExpiryOrphanTest、PetExpeditionMutexRegression。
package org.jfzr.feature;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService.MountStatus;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;

public final class PetRideAndExpeditionLivenessRegression {
  private static final long ACCOUNT_ID = 10L;
  private static final long CHAR_ID = 1L;
  private static final long NOW_EPOCH = 1_760_000_000L;
  private static int assertions;

  private PetRideAndExpeditionLivenessRegression() {}

  public static void main(String[] args) throws Exception {
    verifyRidingExpiryAndDeletionLiveness();
    verifyExpeditionLedgerFiltersInvalidInventoryAndInstances();
    verifyMinimalCharacterInventoryFixtureCompatibility();
    System.out.println("PetRideAndExpeditionLivenessRegression PASS assertions=" + assertions);
  }

  private static void verifyRidingExpiryAndDeletionLiveness() throws Exception {
    Path dir = Files.createTempDirectory("p19-ride-liveness-");
    Path dbFile = dir.resolve("ride-liveness.sqlite");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_EPOCH), ZoneOffset.UTC);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      seedFullDatabase(db);
      Phase9Endgame game = new Phase9Endgame(db, CHAR_ID, dir.toString(), clock);
      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db);

      long serialA = 50001L;
      long serialB = 50002L;
      lifecycle.hatchOrAdoptPet(CHAR_ID, serialA, "Pet_Timed");
      lifecycle.hatchOrAdoptPet(CHAR_ID, serialB, "Pet_Timed");
      exec(
          db,
          "INSERT INTO p4_account_collection(account_id, category, collection_id) VALUES "
              + "(10, 'PET', 'Pet_Timed'), (10, 'SERVANT', 'Servant_CollectionOnly')");
      exec(
          db,
          "INSERT INTO character_inventory("
              + "id, character_id, slot_index, item_serial, item_serial_hi, item_id, stack_count, equipped, tab, grade, expire_time)"
              + " VALUES "
              + "(1, 1, 0, 50001, 0, 'Pet_Timed', 1, 0, 6, 'N', '2099-12-31 23:59:59'),"
              + "(2, 1, 1, 50002, 0, 'Pet_Timed', 1, 0, 6, 'N', '')");
      exec(
          db,
          "INSERT INTO p19_pet_inventory_link(pet_serial, character_id, created_at) VALUES "
              + "(50001, 1, 100), (50002, 1, 100)");

      // Mount timed pet A
      ServantRideState mounted = lifecycle.mountServant(CHAR_ID, "Pet_Timed", serialA);
      check(mounted.riding() && mounted.servantSerial() == serialA, "pet A mounted");
      check(lifecycle.getMountStatus(CHAR_ID, 0).ridingServant(), "mount status true while alive");
      check(
          !lifecycle.canDispatchToExpedition(CHAR_ID, serialB),
          "riding pet A blocks same pet_id B from expedition");

      // 1a) Expire pet A
      exec(
          db,
          "UPDATE character_inventory SET expire_time='2000-01-01 00:00:00'"
              + " WHERE character_id=1 AND item_serial="
              + serialA);
      check(
          lifecycle.getServantRideState(CHAR_ID).isEmpty(),
          "expired pet A returns empty ride state");
      MountStatus expiredMount = lifecycle.getMountStatus(CHAR_ID, 0);
      check(
          !expiredMount.ridingServant() && expiredMount.servantRide().isEmpty(),
          "expired pet A reports ridingServant=false");
      try (Connection roConn =
          DriverManager.getConnection("jdbc:sqlite:file:" + dbFile.toAbsolutePath() + "?mode=ro")) {
        check(
            lifecycle.getServantRideStateInTx(roConn, CHAR_ID).isEmpty(),
            "read-only connection hides expired ride state without writes");
        check(
            !lifecycle.getMountStatusInTx(roConn, CHAR_ID, 0).ridingServant(),
            "read-only connection getMountStatusInTx returns ridingServant=false");
      }
      check(
          lifecycle.canDispatchToExpedition(CHAR_ID, serialB),
          "expired ridden pet A unblocks same pet_id B for expedition");
      try (Connection conn = db.open()) {
        Phase9ResponseData.Pet dispatched =
            Phase9WirePetGarden.dispatchExplore(conn, game, CHAR_ID, NOW_EPOCH, 1, 0, false);
        check(dispatched != null, "dispatchExplore succeeds for B when A expired");
      }
      check(
          scalar(db, "SELECT pet_serial FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")
              == serialB,
          "dispatchExplore binds live pet B serial");
      exec(db, "DELETE FROM p9_explore_pet_binding WHERE owner=1");
      exec(db, "DELETE FROM p9_explore WHERE owner=1");

      // 1b) Non-destructive reversibility when restoring A's expire_time
      exec(
          db,
          "UPDATE character_inventory SET expire_time='2099-12-31 23:59:59'"
              + " WHERE character_id=1 AND item_serial="
              + serialA);
      Optional<ServantRideState> restored = lifecycle.getServantRideState(CHAR_ID);
      check(
          restored.isPresent() && restored.get().riding() && restored.get().servantSerial() == serialA,
          "restored pet A ride state is non-destructively reversible");
      check(
          !lifecycle.canDispatchToExpedition(CHAR_ID, serialB),
          "restored pet A blocks same pet_id B again");

      // 1c) Delete pet A's character_inventory row directly
      exec(
          db,
          "DELETE FROM character_inventory WHERE character_id=1 AND item_serial=" + serialA);
      check(
          lifecycle.getServantRideState(CHAR_ID).isEmpty(),
          "deleted inventory row hides ride state");
      check(
          !lifecycle.getMountStatus(CHAR_ID, 0).ridingServant(),
          "deleted inventory row reports ridingServant=false");
      check(
          lifecycle.canDispatchToExpedition(CHAR_ID, serialB),
          "deleted ridden pet A unblocks same pet_id B");
      try (Connection conn = db.open()) {
        Phase9ResponseData.Pet dispatched =
            Phase9WirePetGarden.dispatchExplore(conn, game, CHAR_ID, NOW_EPOCH, 1, 0, false);
        check(dispatched != null, "dispatchExplore succeeds for B after A row deleted");
      }
      check(
          scalar(db, "SELECT pet_serial FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")
              == serialB,
          "dispatchExplore binds live pet B after A row deleted");

      // 1d) Non-inventory collection-only servant remains riding=true
      ServantRideState colRide =
          lifecycle.mountServant(CHAR_ID, "Servant_CollectionOnly", 77003L);
      check(colRide.riding(), "collection-only servant mounted");
      Optional<ServantRideState> colState = lifecycle.getServantRideState(CHAR_ID);
      check(
          colState.isPresent()
              && colState.get().riding()
              && "Servant_CollectionOnly".equals(colState.get().servantId()),
          "collection-only servant ride state preserved");
      check(
          lifecycle.getMountStatus(CHAR_ID, 0).ridingServant(),
          "collection-only servant mount status ridingServant=true");
    }
  }

  private static void verifyExpeditionLedgerFiltersInvalidInventoryAndInstances() throws Exception {
    Path dir = Files.createTempDirectory("p19-ledger-liveness-");
    Path dbFile = dir.resolve("ledger-liveness.sqlite");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_EPOCH), ZoneOffset.UTC);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      seedFullDatabase(db);
      Phase9Endgame game = new Phase9Endgame(db, CHAR_ID, dir.toString(), clock);

      // Seed 3 invalid MYTH high-level pets (expired, negative slot, zero stack) + 1 live N pet
      exec(
          db,
          "INSERT INTO character_inventory("
              + "id, character_id, slot_index, item_serial, item_serial_hi, item_id, stack_count, equipped, tab, grade, expire_time)"
              + " VALUES "
              + "(11, 1, 0, 60001, 0, 'Pet_Mixed', 1, 0, 6, 'MYTH', '2000-01-01 00:00:00'),"
              + "(12, 1, -1, 60002, 0, 'Pet_Mixed', 1, 0, 6, 'MYTH', '2099-12-31 23:59:59'),"
              + "(13, 1, 1, 60003, 0, 'Pet_Mixed', 0, 0, 6, 'MYTH', '2099-12-31 23:59:59'),"
              + "(14, 1, 2, 60004, 0, 'Pet_Mixed', 1, 0, 6, 'N', '2099-12-31 23:59:59')");
      exec(
          db,
          "INSERT INTO p19_pet_inventory_link(pet_serial, character_id, created_at) VALUES "
              + "(60001, 1, 100), (60002, 1, 100), (60003, 1, 100), (60004, 1, 100)");
      exec(
          db,
          "INSERT INTO p19_pet_instance("
              + "pet_serial, character_id, pet_id, level, exp, satiety, max_satiety, evolve_stage, summoned, shape_id, updated_at)"
              + " VALUES "
              + "(60001, 1, 'Pet_Mixed', 50, 0, 100, 100, 3, 0, 'Pet_Mixed', 100),"
              + "(60002, 1, 'Pet_Mixed', 40, 0, 100, 100, 2, 0, 'Pet_Mixed', 100),"
              + "(60003, 1, 'Pet_Mixed', 30, 0, 100, 100, 2, 0, 'Pet_Mixed', 100),"
              + "(60004, 1, 'Pet_Mixed', 10, 0, 100, 100, 1, 0, 'Pet_Mixed', 100)");
      exec(db, "INSERT INTO p9_goods(owner, item, n) VALUES (1, 'Special_Ticket', 10)");

      StockPetExpeditions.Catalog catalog = testCatalog();
      try (Connection conn = db.open()) {
        long resolvedSerial = Phase9PetExpeditionLedger.resolvePetSerial(conn, CHAR_ID, "Pet_Mixed");
        check(
            resolvedSerial == 60004L,
            "resolvePetSerial skips expired/neg-slot/zero-stack and picks live 60004");

        int levelWithDeadSerial =
            Phase9PetExpeditionLedger.resolvePetLevel(conn, CHAR_ID, "Pet_Mixed", 60001L);
        check(
            levelWithDeadSerial == 10,
            "resolvePetLevel skips expired 60001 and falls back to live 60004 level=10");

        int derivedCharm =
            Phase9PetExpeditionLedger.derivePetCharm(conn, CHAR_ID, "Pet_Mixed", 60001L);
        // Live instance 60004: level 10 / 2 = 5, evolve_stage 1 * 15 = 15, grade N bonus = 0 -> 20
        check(
            derivedCharm == 20,
            "derivePetCharm excludes expired MYTH +45 bonus and dead instance charm (got="
                + derivedCharm
                + ")");

        Phase9PetExpeditionLedger.SlotRewards rewards =
            Phase9PetExpeditionLedger.settleSlotRewards(
                conn,
                game,
                catalog,
                CHAR_ID,
                NOW_EPOCH,
                0,
                1,
                "Pet_Mixed",
                60001L,
                0,
                Phase9PetExpeditionLedger.CLAIM_MODE_SPECIAL);
        check(rewards.special().size() == 1, "special reward granted");
      }
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='Special_Ticket'") == 9L,
          "special claim deducted N grade cost (1) instead of expired MYTH cost (5)");

      // Invalidate the last live pet 60004 -> everything must fall back cleanly
      exec(
          db,
          "UPDATE character_inventory SET expire_time='2000-01-01 00:00:00'"
              + " WHERE character_id=1 AND item_serial=60004");
      try (Connection conn = db.open()) {
        check(
            Phase9PetExpeditionLedger.resolvePetSerial(conn, CHAR_ID, "Pet_Mixed") == 0L,
            "resolvePetSerial returns 0 when all inventory rows and instances are expired");
        check(
            Phase9PetExpeditionLedger.resolvePetLevel(conn, CHAR_ID, "Pet_Mixed", 60004L) == 1,
            "resolvePetLevel falls back to default 1 when all instances are expired");
        check(
            Phase9PetExpeditionLedger.derivePetCharm(conn, CHAR_ID, "Pet_Mixed", 60004L) == 0,
            "derivePetCharm returns 0 when all inventory rows and instances are expired");

        Phase9PetExpeditionLedger.SlotRewards fallbackRewards =
            Phase9PetExpeditionLedger.settleSlotRewards(
                conn,
                game,
                catalog,
                CHAR_ID,
                NOW_EPOCH + 1,
                0,
                1,
                "Pet_Mixed",
                60004L,
                0,
                Phase9PetExpeditionLedger.CLAIM_MODE_SPECIAL);
        check(fallbackRewards.special().size() == 1, "fallback special reward granted");
      }
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='Special_Ticket'") == 8L,
          "all-expired special claim falls back to default N cost (1)");
    }
  }

  private static void verifyMinimalCharacterInventoryFixtureCompatibility() throws Exception {
    Path dir = Files.createTempDirectory("p19-minimal-inv-");
    Path dbFile = dir.resolve("minimal-inv.sqlite");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_EPOCH), ZoneOffset.UTC);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      db.applySchema();
      Phase9Endgame.install(db);
      PetAndServantLifecycleService.ensureSchema(db);
      // Drop and recreate character_inventory without expire_time, slot_index, stack_count
      exec(db, "DROP TABLE IF EXISTS character_inventory");
      exec(
          db,
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER, item_serial INTEGER,"
              + " item_id TEXT, tab INTEGER, grade TEXT)");
      exec(db, "INSERT INTO account(id, login, password_hash) VALUES(10, 'hero', '')");
      exec(
          db,
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(1, 10, 0, 'Hero', 1, 60, 1000)");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER, category TEXT, collection_id TEXT,"
              + " PRIMARY KEY(account_id, category, collection_id))");
      exec(db, "INSERT INTO p4_account_collection VALUES(10, 'PET', 'Pet_Minimal')");
      exec(
          db,
          "INSERT INTO character_inventory(id, character_id, item_serial, item_id, tab, grade)"
              + " VALUES(1, 1, 80001, 'Pet_Minimal', 6, 'RARE')");
      exec(
          db,
          "INSERT INTO p19_pet_inventory_link(pet_serial, character_id, created_at)"
              + " VALUES(80001, 1, 100)");

      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db);
      lifecycle.hatchOrAdoptPet(CHAR_ID, 80001L, "Pet_Minimal");
      lifecycle.mountServant(CHAR_ID, "Pet_Minimal", 80001L);

      try (Connection conn = db.open()) {
        check(
            PetAndServantLifecycleService.liveInventoryPredicate(conn).isEmpty(),
            "minimal fixture table produces empty liveInventoryPredicate");
        check(
            PetAndServantLifecycleService.isPetInventoryAliveInTx(conn, CHAR_ID, 80001L),
            "minimal fixture table treats present row as alive without SQLException");
        check(
            lifecycle.getServantRideStateInTx(conn, CHAR_ID).isPresent(),
            "minimal fixture getServantRideStateInTx succeeds");
        check(
            lifecycle.getMountStatusInTx(conn, CHAR_ID, 0).ridingServant(),
            "minimal fixture getMountStatusInTx succeeds");
        check(
            !lifecycle.canDispatchToExpeditionInTx(conn, CHAR_ID, 80001L),
            "minimal fixture canDispatchToExpeditionInTx respects live riding state");
        check(
            Phase9PetExpeditionLedger.resolvePetSerial(conn, CHAR_ID, "Pet_Minimal") == 80001L,
            "minimal fixture resolvePetSerial returns 80001");
        check(
            Phase9PetExpeditionLedger.resolvePetLevel(conn, CHAR_ID, "Pet_Minimal", 80001L) == 1,
            "minimal fixture resolvePetLevel returns 1");
        check(
            Phase9PetExpeditionLedger.derivePetCharm(conn, CHAR_ID, "Pet_Minimal", 80001L) == 10,
            "minimal fixture derivePetCharm includes RARE (+10) grade bonus");
      }

      lifecycle.dismountServant(CHAR_ID);
      Phase9Endgame game = new Phase9Endgame(db, CHAR_ID, dir.toString(), clock);
      try (Connection conn = db.open()) {
        Phase9ResponseData.Pet dispatched =
            Phase9WirePetGarden.dispatchExplore(conn, game, CHAR_ID, NOW_EPOCH, 1, 0, false);
        check(dispatched != null, "minimal fixture dispatchExplore succeeds after dismount");
      }
    }
  }

  private static StockPetExpeditions.Catalog testCatalog() {
    return new StockPetExpeditions.Catalog(
        Map.of(1, new StockPetExpeditions.Area(1, 10, 0, "T1", "Area1")),
        Map.of(
            "T1",
            List.of(
                new StockPetExpeditions.Reward("Normal_Reward", 1, BigDecimal.ONE, false, true),
                new StockPetExpeditions.Reward("Special_Reward", 1, BigDecimal.ONE, true, true))),
        "Special_Ticket",
        Map.of("N", 1, "MYTH", 5),
        10);
  }

  private static void seedFullDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    PetAndServantLifecycleService.ensureSchema(db);
    exec(db, "INSERT INTO account(id, login, password_hash) VALUES(10, 'hero', '')");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES(1, 10, 0, 'Hero', 1, 60, 1000)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p4_account_collection("
            + "account_id INTEGER, category TEXT, collection_id TEXT,"
            + " PRIMARY KEY(account_id, category, collection_id))");
    exec(db, "DROP TABLE IF EXISTS character_inventory");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER DEFAULT 0, slot_index INTEGER DEFAULT 0,"
            + " item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, stack_count INTEGER DEFAULT 1,"
            + " equipped INTEGER DEFAULT 0, tab INTEGER DEFAULT 6,"
            + " grade TEXT DEFAULT 'N', expire_time TEXT DEFAULT '')");
  }

  private static void exec(Database db, String sql) throws Exception {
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

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }
}
