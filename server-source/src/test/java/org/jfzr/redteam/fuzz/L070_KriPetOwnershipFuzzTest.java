/* 【模块职责】红队边界压测套件，验证 L070_KriPetOwnershipGuard 的稳定序列号绑定、活跃库存校验、活跃远征互斥与奖励防刷去重。
 * 【上游入口与下游输出】创建独立临时 SQLite 库，直接压测 L070_KriPetOwnershipGuard 与 p19/inventory/p9/p12/game_character 契约。
 * 【线程模型与不变量】每次运行使用独占临时目录并在结束时清理；不依赖外部数据库或修改存量生产代码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译 build.py 后，以 java -cp /tmp/l070-test-classes:/tmp/l070-build/server.jar:... 运行本类 main。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12KriPetEventService;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.redteam.guards.L070_KriPetOwnershipGuard;
import org.jfzr.redteam.guards.L070_KriPetOwnershipGuard.ResolvedPet;

/** Live boundary, drift, inventory-liveness, and expedition-mutex test suite for L070. */
public final class L070_KriPetOwnershipFuzzTest {
  private static final int CHAR_UNOWNED = 1001;
  private static final int CHAR_SINGLE_PET = 1002;
  private static final int CHAR_MULTI_PET = 1003;
  private static final int CHAR_OTHER_ACCOUNT = 1004;
  private static final int CHAR_SAME_ACCOUNT_ALT = 1005;
  private static final int CHAR_ZOMBIE_TEST = 1006;
  private static final int CHAR_GROWTH_BOUND = 1007;

  private static final long ACCOUNT_PRIMARY = 7001L;
  private static final long ACCOUNT_SECONDARY = 7002L;

  private static final long BIG_SERIAL_1 = 9_000_000_000_101L;
  private static final long BIG_SERIAL_2 = 9_000_000_000_202L;
  private static final long BIG_SERIAL_3 = 9_000_000_000_303L;
  private static final long BIG_SERIAL_SINGLE = 9_100_000_000_001L;
  private static final long BIG_SERIAL_OTHER = 9_200_000_000_001L;
  private static final long BIG_SERIAL_ALT = 9_300_000_000_001L;
  // Lower 32 bits have bit 31 set (negative signed int) to verify 64-bit hi|lo reconstruction
  private static final long BIG_SERIAL_SIGNED_LO = (2L << 32) | 0x8000_0055L;
  private static final long BIG_SERIAL_EXPIRED = (3L << 32) | 0x0000_0101L;
  private static final long BIG_SERIAL_NEG_SLOT = (3L << 32) | 0x0000_0102L;
  private static final long BIG_SERIAL_ZERO_STACK = (3L << 32) | 0x0000_0103L;
  private static final long BIG_SERIAL_DIRTY_EXPIRE = (3L << 32) | 0x0000_0104L;

  private static final AtomicInteger assertions = new AtomicInteger();

  private L070_KriPetOwnershipFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l070-kripet-guard-fuzz-");
    try {
      runMissingTableChecks(tempDir);
      runFullMatrixChecks(tempDir);
      runInventoryLivenessChecks(tempDir);
      runGrowthSerialPrecedenceChecks(tempDir);
      runLegacySchemaChecks(tempDir);
      System.out.println("L070_KriPetOwnershipFuzzTest PASS assertions=" + assertions.get());
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void runMissingTableChecks(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("missing_tables.sqlite");
    try (Database db = openDatabase(dbPath);
        Connection conn = db.open()) {
      int[] probeIndices = {0, 777, 1024, -1, 1025};
      for (int idx : probeIndices) {
        Optional<ResolvedPet> resolved =
            L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_UNOWNED, idx);
        check(resolved.isEmpty(), "missing p19_pet_instance must block petIndex=" + idx);
        expectReject(
            conn,
            CHAR_UNOWNED,
            idx,
            P12KriPetEventService.RESULT_INVALID_REQUEST,
            "missing table guard rejects petIndex=" + idx);
      }
      System.out.println("[PASS] Missing-table fail-closed check verified");
    }
  }

  private static void runFullMatrixChecks(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("full_matrix.sqlite");
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      P12KriPetEventService.ensureSchema(stateDao);
      try (Connection conn = db.open()) {
        PetAndServantLifecycleService.ensureSchema(conn);
        createGameCharacterTable(conn);
        createExploreBindingTable(conn);
        createEventProgressTable(conn);
        seedCharactersAndPets(conn);

        verifyUnownedCharacterFullSweepBlocked(conn);
        verifySinglePetBoundary(conn);
        verifyDeterministicOrderingAndFuzzSweep(conn);
        verifyActiveAndInactiveExpeditionMutex(conn);
        verifyCrossCharacterSameAccountExpeditionMutex(conn);
        verifyIdlePetPositiveFlowAndRewardDedup(conn);
        verifyStableBindingNoDriftOnInsertAndDelete(conn);
      }
    }
  }

  private static void runInventoryLivenessChecks(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("inventory_liveness.sqlite");
    try (Database db = openDatabase(dbPath);
        Connection conn = db.open()) {
      PetAndServantLifecycleService.ensureSchema(conn);
      createInventoryTable(conn);

      // Seed zombie pets and one active pet with 64-bit split serial (negative lower 32 bits)
      insertPet(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_EXPIRED, "Pet_Expired");
      insertInventoryRow(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_EXPIRED, 0, 1, "2000-01-01 00:00:00");

      insertPet(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_NEG_SLOT, "Pet_NegSlot");
      insertInventoryRow(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_NEG_SLOT, -1, 1, "");

      insertPet(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_ZERO_STACK, "Pet_ZeroStack");
      insertInventoryRow(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_ZERO_STACK, 1, 0, "");

      insertPet(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_DIRTY_EXPIRE, "Pet_DirtyExpire");
      insertInventoryRow(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_DIRTY_EXPIRE, 2, 1, "not-a-timestamp");

      insertPet(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_SIGNED_LO, "Pet_AliveSplit64");
      insertInventoryRow(conn, CHAR_ZOMBIE_TEST, BIG_SERIAL_SIGNED_LO, 3, 1, "2099-12-31 23:59:59");

      // Only the 1 active pet should resolve at petIndex=0; zombies are filtered out
      ResolvedPet alive =
          L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_ZOMBIE_TEST, 0)
              .orElseThrow();
      check(
          alive.petSerial() == BIG_SERIAL_SIGNED_LO,
          "only active non-expired split-64 pet resolves at index 0");
      check("Pet_AliveSplit64".equals(alive.petId()), "active petId matches");

      // Indices 1..4 must be rejected because the other 4 pets are zombies
      for (int idx = 1; idx <= 4; idx++) {
        expectReject(
            conn,
            CHAR_ZOMBIE_TEST,
            idx,
            P12KriPetEventService.RESULT_INVALID_REQUEST,
            "zombie pet must not resolve at index=" + idx);
      }

      // Mid-lifecycle expiry: expire the already-bound pet in character_inventory -> must reject
      try (PreparedStatement ps =
          conn.prepareStatement(
              "UPDATE character_inventory SET expire_time = '2001-01-01 00:00:00' "
                  + "WHERE character_id = ? AND slot_index = 3")) {
        ps.setInt(1, CHAR_ZOMBIE_TEST);
        ps.executeUpdate();
      }
      expectReject(
          conn,
          CHAR_ZOMBIE_TEST,
          0,
          P12KriPetEventService.RESULT_INVALID_REQUEST,
          "already-bound pet must be rejected after inventory expire_time lapses");

      // Restore future expiry, then test negative slot and zero stack on bound pet
      try (PreparedStatement ps =
          conn.prepareStatement(
              "UPDATE character_inventory SET expire_time = '2099-12-31 23:59:59', slot_index = -1 "
                  + "WHERE character_id = ? AND item_serial_hi = ?")) {
        ps.setInt(1, CHAR_ZOMBIE_TEST);
        ps.setInt(2, (int) (BIG_SERIAL_SIGNED_LO >>> 32));
        ps.executeUpdate();
      }
      expectReject(
          conn,
          CHAR_ZOMBIE_TEST,
          0,
          P12KriPetEventService.RESULT_INVALID_REQUEST,
          "already-bound pet must be rejected when slot_index becomes negative");

      try (PreparedStatement ps =
          conn.prepareStatement(
              "UPDATE character_inventory SET slot_index = 3, stack_count = 0 "
                  + "WHERE character_id = ? AND item_serial_hi = ?")) {
        ps.setInt(1, CHAR_ZOMBIE_TEST);
        ps.setInt(2, (int) (BIG_SERIAL_SIGNED_LO >>> 32));
        ps.executeUpdate();
      }
      expectReject(
          conn,
          CHAR_ZOMBIE_TEST,
          0,
          P12KriPetEventService.RESULT_INVALID_REQUEST,
          "already-bound pet must be rejected when stack_count becomes zero");

      System.out.println(
          "[PASS] Inventory liveness check: expired/negative-slot/zero-stack/dirty-ts zombies rejected & 64-bit hi|lo verified");
    }
  }

  private static void runGrowthSerialPrecedenceChecks(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("growth_serial_col.sqlite");
    try (Database db = openDatabase(dbPath);
        Connection conn = db.open()) {
      PetAndServantLifecycleService.ensureSchema(conn);
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p12_kripet_growth ("
                + "character_id INTEGER NOT NULL,"
                + "pet_index INTEGER NOT NULL,"
                + "pet_serial INTEGER NOT NULL DEFAULT 0,"
                + "stage INTEGER NOT NULL DEFAULT 0,"
                + "exp INTEGER NOT NULL DEFAULT 0,"
                + "max_exp INTEGER NOT NULL DEFAULT 100,"
                + "updated_at INTEGER NOT NULL,"
                + "PRIMARY KEY (character_id, pet_index))");
      }
      insertPet(conn, CHAR_GROWTH_BOUND, BIG_SERIAL_1, "Pet_First");
      insertPet(conn, CHAR_GROWTH_BOUND, BIG_SERIAL_2, "Pet_Second");
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p12_kripet_growth "
                  + "(character_id, pet_index, pet_serial, stage, exp, max_exp, updated_at) "
                  + "VALUES (?, 0, ?, 1, 0, 250, 1)")) {
        ps.setInt(1, CHAR_GROWTH_BOUND);
        ps.setLong(2, BIG_SERIAL_2);
        ps.executeUpdate();
      }
      ResolvedPet pinned =
          L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_GROWTH_BOUND, 0)
              .orElseThrow();
      check(
          pinned.petSerial() == BIG_SERIAL_2,
          "p12_kripet_growth.pet_serial column must pin petIndex=0 to BIG_SERIAL_2");
      System.out.println("[PASS] p12_kripet_growth.pet_serial precedence verified");
    }
  }

  private static void runLegacySchemaChecks(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("legacy_explore.sqlite");
    try (Database db = openDatabase(dbPath);
        Connection conn = db.open()) {
      PetAndServantLifecycleService.ensureSchema(conn);
      insertPet(conn, CHAR_SINGLE_PET, BIG_SERIAL_SINGLE, "Pet_LegacyWolf");
      try (Statement st = conn.createStatement()) {
        // Minimal character_inventory without expire_time or item_serial_hi
        st.execute(
            "CREATE TABLE character_inventory ("
                + "character_id INTEGER NOT NULL,"
                + "item_serial INTEGER NOT NULL,"
                + "slot_index INTEGER NOT NULL,"
                + "stack_count INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, slot_index, stack_count) "
                + "VALUES ("
                + CHAR_SINGLE_PET
                + ", "
                + BIG_SERIAL_SINGLE
                + ", 0, 1)");
        // Legacy p9_explore_pet_binding without state, account_id, or pet_id
        st.execute(
            "CREATE TABLE p9_explore_pet_binding ("
                + "character_id INTEGER NOT NULL,"
                + "slot INTEGER NOT NULL,"
                + "pet_serial INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO p9_explore_pet_binding(character_id, slot, pet_serial) "
                + "VALUES ("
                + CHAR_SINGLE_PET
                + ", 0, "
                + BIG_SERIAL_SINGLE
                + ")");
      }
      ResolvedPet resolved =
          L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_SINGLE_PET, 0)
              .orElseThrow();
      check(
          L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_SINGLE_PET, resolved),
          "legacy character_id schema must detect big pet_serial expedition");
      expectReject(
          conn,
          CHAR_SINGLE_PET,
          0,
          P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
          "legacy character_id schema rejects expedition pet");
      System.out.println("[PASS] Legacy minimal-column schema degradation verified");
    }
  }

  private static void seedCharactersAndPets(Connection conn) throws SQLException {
    insertCharacter(conn, CHAR_UNOWNED, ACCOUNT_PRIMARY);
    insertCharacter(conn, CHAR_SINGLE_PET, ACCOUNT_PRIMARY);
    insertCharacter(conn, CHAR_MULTI_PET, ACCOUNT_PRIMARY);
    insertCharacter(conn, CHAR_SAME_ACCOUNT_ALT, ACCOUNT_PRIMARY);
    insertCharacter(conn, CHAR_OTHER_ACCOUNT, ACCOUNT_SECONDARY);

    insertPet(conn, CHAR_SINGLE_PET, BIG_SERIAL_SINGLE, "Pet_SoloHawk");
    // Insert CHAR_MULTI_PET pets intentionally out of pet_serial order
    insertPet(conn, CHAR_MULTI_PET, BIG_SERIAL_2, "Pet_AzureWolf");
    insertPet(conn, CHAR_MULTI_PET, BIG_SERIAL_3, "Pet_JadeDragon");
    insertPet(conn, CHAR_MULTI_PET, BIG_SERIAL_1, "Pet_CrimsonFox");
    // Same-account alt character owns Pet_CrimsonFox (different serial)
    insertPet(conn, CHAR_SAME_ACCOUNT_ALT, BIG_SERIAL_ALT, "Pet_CrimsonFox");
    // Different-account character owns Pet_CrimsonFox to verify cross-account isolation
    insertPet(conn, CHAR_OTHER_ACCOUNT, BIG_SERIAL_OTHER, "Pet_CrimsonFox");
  }

  private static void verifyUnownedCharacterFullSweepBlocked(Connection conn) throws SQLException {
    int grantedStones = 0;
    for (int idx = 0; idx <= P12KriPetEventService.MAX_PET_INDEX; idx++) {
      Optional<ResolvedPet> resolved =
          L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_UNOWNED, idx);
      check(resolved.isEmpty(), "unowned character blocked for petIndex=" + idx);
      expectReject(
          conn,
          CHAR_UNOWNED,
          idx,
          P12KriPetEventService.RESULT_INVALID_REQUEST,
          "zero-pet character rejected for petIndex=" + idx);
      if (resolved.isPresent()) {
        grantedStones += 6;
      }
    }
    int[] extraInvalid = {Integer.MIN_VALUE, -1, 1025, Integer.MAX_VALUE};
    for (int idx : extraInvalid) {
      expectReject(
          conn,
          CHAR_UNOWNED,
          idx,
          P12KriPetEventService.RESULT_INVALID_REQUEST,
          "zero-pet out-of-range rejected for petIndex=" + idx);
    }
    check(grantedStones == 0, "zero-pet character Event_Bind_EnhanceStone delta must be 0");
    System.out.println(
        "[PASS] Zero-pet full sweep 0..1024 rejected with RESULT_INVALID_REQUEST, Event_Bind_EnhanceStone delta=0");
  }

  private static void verifySinglePetBoundary(Connection conn) throws SQLException {
    Optional<ResolvedPet> slot0 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_SINGLE_PET, 0);
    check(slot0.isPresent(), "single-pet character resolves petIndex=0");
    check(slot0.get().petSerial() == BIG_SERIAL_SINGLE, "slot0 serial matches");
    check("Pet_SoloHawk".equals(slot0.get().petId()), "slot0 petId matches");

    int[] outOfBounds = {-1, 1, 2, 777, 1024, 1025};
    for (int idx : outOfBounds) {
      check(
          L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_SINGLE_PET, idx).isEmpty(),
          "single-pet character blocked at out-of-bounds petIndex=" + idx);
      expectReject(
          conn,
          CHAR_SINGLE_PET,
          idx,
          P12KriPetEventService.RESULT_INVALID_REQUEST,
          "single-pet character guard rejects petIndex=" + idx);
    }
  }

  private static void verifyDeterministicOrderingAndFuzzSweep(Connection conn) throws SQLException {
    ResolvedPet p0 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 0).orElseThrow();
    ResolvedPet p1 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 1).orElseThrow();
    ResolvedPet p2 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 2).orElseThrow();
    check(p0.petSerial() == BIG_SERIAL_1 && "Pet_CrimsonFox".equals(p0.petId()), "index 0 ordered");
    check(p1.petSerial() == BIG_SERIAL_2 && "Pet_AzureWolf".equals(p1.petId()), "index 1 ordered");
    check(p2.petSerial() == BIG_SERIAL_3 && "Pet_JadeDragon".equals(p2.petId()), "index 2 ordered");

    int resolvedCount = 0;
    for (int idx = -10; idx <= 1030; idx++) {
      Optional<ResolvedPet> candidate =
          L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, idx);
      if (idx >= 0 && idx <= 2) {
        check(candidate.isPresent(), "fuzz sweep owned index resolves: " + idx);
        resolvedCount++;
      } else {
        check(candidate.isEmpty(), "fuzz sweep unowned index blocked: " + idx);
      }
    }
    check(resolvedCount == 3, "exact 3 owned slots resolved in [-10..1030] sweep");
  }

  private static void verifyActiveAndInactiveExpeditionMutex(Connection conn) throws SQLException {
    ResolvedPet pet0 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 0).orElseThrow();
    ResolvedPet pet1 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 1).orElseThrow();
    ResolvedPet otherAccPet =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_OTHER_ACCOUNT, 0)
            .orElseThrow();

    // 1) Historical non-ACTIVE expedition rows must NOT falsely block
    insertExploreBinding(
        conn, CHAR_MULTI_PET, ACCOUNT_PRIMARY, 0, "Pet_CrimsonFox", BIG_SERIAL_1, "COMPLETED");
    insertExploreBinding(
        conn, CHAR_MULTI_PET, ACCOUNT_PRIMARY, 1, "Pet_AzureWolf", 0L, "RETURNED");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet0),
        "COMPLETED expedition binding must not falsely block big serial pet");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet1),
        "RETURNED expedition binding must not falsely block collection pet");
    clearExploreBindings(conn);

    // 2) Active 64-bit pet_serial binding must block owner, not sibling or other account
    insertExploreBinding(
        conn, CHAR_MULTI_PET, ACCOUNT_PRIMARY, 0, "Pet_CrimsonFox", BIG_SERIAL_1, "ACTIVE");
    check(
        L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet0),
        "ACTIVE big pet_serial expedition must be detected");
    expectReject(
        conn,
        CHAR_MULTI_PET,
        0,
        P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
        "ACTIVE big pet_serial expedition rejected with RESULT_PET_ON_EXPEDITION");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet1),
        "idle sibling pet must not be blocked");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_OTHER_ACCOUNT, otherAccPet),
        "different-account character with same pet_id must not be blocked");
    clearExploreBindings(conn);

    // 3) Active collection-only pet_serial=0 binding must block owner, not sibling
    insertExploreBinding(
        conn, CHAR_MULTI_PET, ACCOUNT_PRIMARY, 0, "Pet_CrimsonFox", 0L, "active");
    check(
        L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet0),
        "ACTIVE collection-only pet_serial=0 expedition must be detected");
    expectReject(
        conn,
        CHAR_MULTI_PET,
        0,
        P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
        "ACTIVE pet_serial=0 expedition rejected with RESULT_PET_ON_EXPEDITION");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet1),
        "ACTIVE pet_serial=0 binding must not falsely block idle sibling pet");
    clearExploreBindings(conn);

    System.out.println(
        "[PASS] Expedition mutex: ACTIVE 64-bit serial & pet_serial=0 blocked; non-ACTIVE history allowed");
  }

  private static void verifyCrossCharacterSameAccountExpeditionMutex(Connection conn)
      throws SQLException {
    // CHAR_MULTI_PET (account 7001) dispatches Pet_CrimsonFox via collection (pet_serial=0, ACTIVE)
    insertExploreBinding(
        conn, CHAR_MULTI_PET, ACCOUNT_PRIMARY, 0, "Pet_CrimsonFox", 0L, "ACTIVE");

    // CHAR_SAME_ACCOUNT_ALT (account 7001) also owns Pet_CrimsonFox -> MUST be blocked
    ResolvedPet sameAccountAltPet =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_SAME_ACCOUNT_ALT, 0)
            .orElseThrow();
    check(
        L070_KriPetOwnershipGuard.isResolvedPetInExpedition(
            conn, CHAR_SAME_ACCOUNT_ALT, sameAccountAltPet),
        "same-account cross-character ACTIVE expedition must be detected");
    expectReject(
        conn,
        CHAR_SAME_ACCOUNT_ALT,
        0,
        P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
        "same-account cross-character ACTIVE expedition rejected with RESULT_PET_ON_EXPEDITION");

    // CHAR_OTHER_ACCOUNT (account 7002) owns Pet_CrimsonFox -> MUST NOT be blocked
    ResolvedPet otherAccPet =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_OTHER_ACCOUNT, 0)
            .orElseThrow();
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(
            conn, CHAR_OTHER_ACCOUNT, otherAccPet),
        "different-account character must not be blocked by another account's expedition");

    clearExploreBindings(conn);
    System.out.println(
        "[PASS] Cross-character same-account ACTIVE expedition blocked; different-account isolated");
  }

  private static void verifyIdlePetPositiveFlowAndRewardDedup(Connection conn) throws SQLException {
    AtomicInteger rejectCode = new AtomicInteger(P12KriPetEventService.RESULT_OK);
    ResolvedPet idlePet =
        L070_KriPetOwnershipGuard.requireOwnedPetAndNotOnExpedition(
            conn, CHAR_SINGLE_PET, 0, rejectCode);
    check(
        rejectCode.get() == P12KriPetEventService.RESULT_OK,
        "idle owned pet passes guard with RESULT_OK");
    check(idlePet.petSerial() == BIG_SERIAL_SINGLE, "guard returns authoritative petSerial");

    int totalEnhanceStones = 0;
    for (int stage = 1; stage <= P12KriPetEventService.MAX_STAGE; stage++) {
      String key = L070_KriPetOwnershipGuard.buildCanonicalRewardKey(idlePet, stage);
      String expectedKey = "kripet_evolve_reward:serial_" + BIG_SERIAL_SINGLE + ":stage_" + stage;
      check(expectedKey.equals(key), "canonical reward key matches serial format stage=" + stage);
      String keyViaConn =
          L070_KriPetOwnershipGuard.buildCanonicalRewardKey(conn, CHAR_SINGLE_PET, 0, stage);
      check(expectedKey.equals(keyViaConn), "connection overload returns identical canonical key");

      boolean firstClaim = claimProgressOnce(conn, CHAR_SINGLE_PET, key);
      boolean dupClaim = claimProgressOnce(conn, CHAR_SINGLE_PET, key);
      check(firstClaim, "first evolution reward claim succeeds for stage=" + stage);
      check(!dupClaim, "duplicate evolution reward claim blocked for stage=" + stage);
      if (firstClaim) {
        totalEnhanceStones += P12KriPetEventService.evolutionRewardCountForStage(stage);
      }
    }
    check(totalEnhanceStones == 6, "single owned pet strictly capped at 6 Event_Bind_EnhanceStone");

    expectIllegalArgument(() -> L070_KriPetOwnershipGuard.buildCanonicalRewardKey(idlePet, 0));
    expectIllegalArgument(() -> L070_KriPetOwnershipGuard.buildCanonicalRewardKey(idlePet, 4));
    expectIllegalArgument(() -> L070_KriPetOwnershipGuard.buildCanonicalRewardKey(null, 1));
    System.out.println(
        "[PASS] Canonical pet_serial reward deduplication verified (capped at 6 stones)");
  }

  private static void verifyStableBindingNoDriftOnInsertAndDelete(Connection conn)
      throws SQLException {
    // 1) Insert a lower pet_serial for CHAR_SINGLE_PET:
    //    Previously bound petIndex=0 MUST remain pinned to BIG_SERIAL_SINGLE (no OFFSET drift!)
    long smallerSerial = BIG_SERIAL_SINGLE - 100L;
    insertPet(conn, CHAR_SINGLE_PET, smallerSerial, "Pet_NewSmaller");
    ResolvedPet stillSlot0 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_SINGLE_PET, 0).orElseThrow();
    check(
        stillSlot0.petSerial() == BIG_SERIAL_SINGLE,
        "inserting lower pet_serial must NOT drift bound petIndex=0");
    // Unbound petIndex=1 binds to the newly inserted lower-serial pet without stealing index 0
    ResolvedPet newSlot1 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_SINGLE_PET, 1).orElseThrow();
    check(
        newSlot1.petSerial() == smallerSerial,
        "unbound petIndex=1 binds to newly inserted lower-serial pet");
    // Already-claimed milestone on BIG_SERIAL_SINGLE cannot be replayed
    String stableKey = L070_KriPetOwnershipGuard.buildCanonicalRewardKey(stillSlot0, 1);
    check(
        !claimProgressOnce(conn, CHAR_SINGLE_PET, stableKey),
        "lower-serial insert cannot replay already claimed serial milestone");

    // 2) Delete lowest pet_serial (BIG_SERIAL_1) from CHAR_MULTI_PET:
    //    Previously bound petIndex=1 (BIG_SERIAL_2) and petIndex=2 (BIG_SERIAL_3) MUST NOT drift!
    try (PreparedStatement ps =
        conn.prepareStatement(
            "DELETE FROM p19_pet_instance WHERE character_id = ? AND pet_serial = ?")) {
      ps.setInt(1, CHAR_MULTI_PET);
      ps.setLong(2, BIG_SERIAL_1);
      ps.executeUpdate();
    }
    ResolvedPet stillIdx1 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 1).orElseThrow();
    ResolvedPet stillIdx2 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 2).orElseThrow();
    check(
        stillIdx1.petSerial() == BIG_SERIAL_2,
        "deleting lower pet_serial must NOT drift bound petIndex=1");
    check(
        stillIdx2.petSerial() == BIG_SERIAL_3,
        "deleting lower pet_serial must NOT drift bound petIndex=2");
    // Deleted pet's bound slot (petIndex=0) must fail closed rather than hijacking BIG_SERIAL_2
    expectReject(
        conn,
        CHAR_MULTI_PET,
        0,
        P12KriPetEventService.RESULT_INVALID_REQUEST,
        "deleted bound pet at petIndex=0 must fail closed without drifting");

    System.out.println(
        "[PASS] Stable serial binding verified: lower-serial insert/delete causes zero OFFSET drift");
  }

  private static void expectReject(
      Connection conn, int characterId, int petIndex, int expectedCode, String message)
      throws SQLException {
    AtomicInteger rejectCode = new AtomicInteger(P12KriPetEventService.RESULT_OK);
    boolean rejected = false;
    try {
      L070_KriPetOwnershipGuard.requireOwnedPetAndNotOnExpedition(
          conn, characterId, petIndex, rejectCode);
    } catch (BusinessRejectionException ex) {
      rejected = true;
    }
    check(rejected, message + " (must throw BusinessRejectionException)");
    check(
        rejectCode.get() == expectedCode,
        message + " (expected code=" + expectedCode + ", actual=" + rejectCode.get() + ")");
  }

  private static void expectIllegalArgument(Runnable action) {
    boolean thrown = false;
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      thrown = true;
    }
    check(thrown, "invalid reward key argument must throw IllegalArgumentException");
  }

  private static boolean claimProgressOnce(Connection conn, int characterId, String eventKey)
      throws SQLException {
    String sql =
        "INSERT INTO p12_event_progress (character_id, event_key, progress_value, updated_at) "
            + "VALUES (?, ?, 1, ?) ON CONFLICT(character_id, event_key) DO NOTHING";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventKey);
      stmt.setLong(3, System.currentTimeMillis());
      return stmt.executeUpdate() == 1;
    }
  }

  private static void createGameCharacterTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY,"
              + "account_id INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void insertCharacter(Connection conn, int characterId, long accountId)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("INSERT INTO game_character(id, account_id) VALUES (?, ?)")) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      ps.executeUpdate();
    }
  }

  private static void createInventoryTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "expire_time TEXT DEFAULT '')");
    }
  }

  private static void insertInventoryRow(
      Connection conn,
      int characterId,
      long fullSerial,
      int slotIndex,
      int stackCount,
      String expireTime)
      throws SQLException {
    int hi = (int) (fullSerial >>> 32);
    int lo = (int) fullSerial;
    String sql =
        "INSERT INTO character_inventory("
            + "character_id, slot_index, item_serial, item_serial_hi, stack_count, expire_time) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setInt(3, lo);
      ps.setInt(4, hi);
      ps.setInt(5, stackCount);
      ps.setString(6, expireTime);
      ps.executeUpdate();
    }
  }

  private static void createExploreBindingTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding ("
              + "owner INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL,"
              + "pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL,"
              + "repeat_count INTEGER NOT NULL DEFAULT 0,"
              + "account_id INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT NOT NULL DEFAULT 'ACTIVE',"
              + "PRIMARY KEY(owner, slot),"
              + "UNIQUE(owner, pet_id))");
    }
  }

  private static void createEventProgressTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_event_progress ("
              + "character_id INTEGER NOT NULL,"
              + "event_key TEXT NOT NULL,"
              + "progress_value INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id, event_key))");
    }
  }

  private static void insertPet(Connection conn, int characterId, long petSerial, String petId)
      throws SQLException {
    String sql =
        "INSERT INTO p19_pet_instance("
            + "pet_serial, character_id, pet_id, level, exp, satiety, max_satiety, "
            + "evolve_stage, summoned, shape_id, updated_at) "
            + "VALUES (?, ?, ?, 1, 0, 100, 100, 0, 0, '', ?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, petSerial);
      stmt.setInt(2, characterId);
      stmt.setString(3, petId);
      stmt.setLong(4, System.currentTimeMillis());
      stmt.executeUpdate();
    }
  }

  private static void insertExploreBinding(
      Connection conn,
      int owner,
      long accountId,
      int slot,
      String petId,
      long petSerial,
      String state)
      throws SQLException {
    String sql =
        "INSERT INTO p9_explore_pet_binding("
            + "owner, slot, pet_id, pet_serial, repeat_count, account_id, state) "
            + "VALUES (?, ?, ?, ?, 0, ?, ?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, owner);
      stmt.setInt(2, slot);
      stmt.setString(3, petId);
      stmt.setLong(4, petSerial);
      stmt.setLong(5, accountId);
      stmt.setString(6, state);
      stmt.executeUpdate();
    }
  }

  private static void clearExploreBindings(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p9_explore_pet_binding");
    }
  }

  private static Database openDatabase(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.from(new Properties()));
  }

  private static void check(boolean condition, String message) {
    assertions.incrementAndGet();
    if (!condition) {
      throw new AssertionError("L070_KriPetOwnershipFuzzTest failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temp directory
                }
              });
    }
  }
}
