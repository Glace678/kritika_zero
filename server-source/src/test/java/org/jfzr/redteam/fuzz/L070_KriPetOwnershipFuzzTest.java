/* 【模块职责】红队边界压测套件，验证 L070_KriPetOwnershipGuard 的归属校验、远征互斥与奖励防刷去重。
 * 【上游入口与下游输出】创建独立临时 SQLite 库，直接压测 L070_KriPetOwnershipGuard 与 p19/p9/p12 交互契约。
 * 【线程模型与不变量】每次运行使用独占临时目录并在结束时清理；不依赖外部数据库或修改存量生产代码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译 build.py 后，以 java -cp build/server.jar:... 运行本类 main。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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

/** Live boundary and fuzz test suite for {@link L070_KriPetOwnershipGuard}. */
public final class L070_KriPetOwnershipFuzzTest {
  private static final int CHAR_UNOWNED = 1001;
  private static final int CHAR_SINGLE_PET = 1002;
  private static final int CHAR_MULTI_PET = 1003;
  private static final int CHAR_OTHER = 1004;

  private static final long BIG_SERIAL_1 = 9_000_000_000_101L;
  private static final long BIG_SERIAL_2 = 9_000_000_000_202L;
  private static final long BIG_SERIAL_3 = 9_000_000_000_303L;
  private static final long BIG_SERIAL_SINGLE = 9_100_000_000_001L;

  private static final AtomicInteger assertions = new AtomicInteger();

  private L070_KriPetOwnershipFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l070-kripet-guard-fuzz-");
    try {
      runMissingTableChecks(tempDir);
      runFullMatrixChecks(tempDir);
      runLegacySchemaChecks(tempDir);
      System.out.println(
          "L070_KriPetOwnershipFuzzTest PASS assertions=" + assertions.get());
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
    }
  }

  private static void runFullMatrixChecks(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("full_matrix.sqlite");
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      P12KriPetEventService.ensureSchema(stateDao);
      try (Connection conn = db.open()) {
        PetAndServantLifecycleService.ensureSchema(conn);
        createExploreBindingTable(conn);
        createEventProgressTable(conn);
        seedPets(conn);

        verifyUnownedCharacterBlocked(conn);
        verifySinglePetBoundary(conn);
        verifyDeterministicOrderingAndFuzzSweep(conn);
        verifyBigSerialExpeditionMutex(conn);
        verifyZeroSerialCollectionExpeditionMutex(conn);
        verifyIdlePetPositiveFlowAndRewardDedup(conn);
      }
    }
  }

  private static void runLegacySchemaChecks(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("legacy_explore.sqlite");
    try (Database db = openDatabase(dbPath);
        Connection conn = db.open()) {
      PetAndServantLifecycleService.ensureSchema(conn);
      insertPet(conn, CHAR_SINGLE_PET, BIG_SERIAL_SINGLE, "Pet_LegacyWolf");
      try (Statement st = conn.createStatement()) {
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
    }
  }

  private static void seedPets(Connection conn) throws SQLException {
    insertPet(conn, CHAR_SINGLE_PET, BIG_SERIAL_SINGLE, "Pet_SoloHawk");
    // Insert CHAR_MULTI_PET pets intentionally out of pet_serial order
    insertPet(conn, CHAR_MULTI_PET, BIG_SERIAL_2, "Pet_AzureWolf");
    insertPet(conn, CHAR_MULTI_PET, BIG_SERIAL_3, "Pet_JadeDragon");
    insertPet(conn, CHAR_MULTI_PET, BIG_SERIAL_1, "Pet_CrimsonFox");
    // Another character owns a pet with identical pet_id to verify owner isolation
    insertPet(conn, CHAR_OTHER, 9_200_000_000_001L, "Pet_CrimsonFox");
  }

  private static void verifyUnownedCharacterBlocked(Connection conn) throws SQLException {
    int[] blockedIndices = {
      Integer.MIN_VALUE, -1, 0, 1, 777, 1024, 1025, Integer.MAX_VALUE
    };
    for (int idx : blockedIndices) {
      Optional<ResolvedPet> resolved =
          L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_UNOWNED, idx);
      check(resolved.isEmpty(), "unowned character blocked for petIndex=" + idx);
      expectReject(
          conn,
          CHAR_UNOWNED,
          idx,
          P12KriPetEventService.RESULT_INVALID_REQUEST,
          "V-B4 unowned character rejected for petIndex=" + idx);
    }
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

  private static void verifyBigSerialExpeditionMutex(Connection conn) throws SQLException {
    insertExploreBinding(conn, CHAR_MULTI_PET, 0, "Pet_CrimsonFox", BIG_SERIAL_1);
    ResolvedPet pet0 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 0).orElseThrow();
    ResolvedPet pet1 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 1).orElseThrow();
    ResolvedPet otherPet =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_OTHER, 0).orElseThrow();

    check(
        L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet0),
        "big pet_serial expedition must be detected");
    expectReject(
        conn,
        CHAR_MULTI_PET,
        0,
        P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
        "big pet_serial expedition rejected with RESULT_PET_ON_EXPEDITION");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet1),
        "idle sibling pet must not be blocked");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_OTHER, otherPet),
        "other character with same pet_id must not be blocked");
    clearExploreBindings(conn);
  }

  private static void verifyZeroSerialCollectionExpeditionMutex(Connection conn)
      throws SQLException {
    insertExploreBinding(conn, CHAR_MULTI_PET, 0, "Pet_CrimsonFox", 0L);
    ResolvedPet pet0 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 0).orElseThrow();
    ResolvedPet pet1 =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_MULTI_PET, 1).orElseThrow();

    check(
        L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet0),
        "collection-only pet_serial=0 expedition must be detected via pet_id");
    expectReject(
        conn,
        CHAR_MULTI_PET,
        0,
        P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
        "collection-only pet_serial=0 expedition rejected with RESULT_PET_ON_EXPEDITION");
    check(
        !L070_KriPetOwnershipGuard.isResolvedPetInExpedition(conn, CHAR_MULTI_PET, pet1),
        "pet_serial=0 binding must not falsely block idle sibling pet");
    clearExploreBindings(conn);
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

    // Insert a smaller serial pet so BIG_SERIAL_SINGLE shifts from index 0 -> index 1:
    // canonical key must remain identical so index shift cannot re-farm rewards.
    insertPet(conn, CHAR_SINGLE_PET, BIG_SERIAL_SINGLE - 100L, "Pet_NewSmaller");
    ResolvedPet shifted =
        L070_KriPetOwnershipGuard.resolveOwnedPetForIndex(conn, CHAR_SINGLE_PET, 1).orElseThrow();
    check(shifted.petSerial() == BIG_SERIAL_SINGLE, "pet shifted to index 1 keeps same serial");
    String shiftedKey = L070_KriPetOwnershipGuard.buildCanonicalRewardKey(shifted, 1);
    check(
        !claimProgressOnce(conn, CHAR_SINGLE_PET, shiftedKey),
        "index shift cannot replay already claimed serial milestone");

    expectIllegalArgument(() -> L070_KriPetOwnershipGuard.buildCanonicalRewardKey(idlePet, 0));
    expectIllegalArgument(() -> L070_KriPetOwnershipGuard.buildCanonicalRewardKey(idlePet, 4));
    expectIllegalArgument(() -> L070_KriPetOwnershipGuard.buildCanonicalRewardKey(null, 1));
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

  private static void createExploreBindingTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding ("
              + "owner INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL,"
              + "pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL,"
              + "repeat_count INTEGER NOT NULL DEFAULT 0,"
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
      Connection conn, int owner, int slot, String petId, long petSerial) throws SQLException {
    String sql =
        "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count) "
            + "VALUES (?, ?, ?, ?, 0)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, owner);
      stmt.setInt(2, slot);
      stmt.setString(3, petId);
      stmt.setLong(4, petSerial);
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
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp directory
        }
      });
    }
  }
}
