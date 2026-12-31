/* 【模块职责】验证无尽裂隙按层 O(1) 种子派生、断线恢复直跳与 RiftPreview 脱敏输出一致性契约。
 * 【上游入口与下游输出】独立 main() 回归测试，覆盖 1..1000 层拓扑/词缀/倍率一致性与非法层号拦截。
 * 【线程模型与不变量】使用临时隔离 SQLite 库运行，不触碰线上数据或原版资源，结束后自动清理。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持 1..1000 层全量一致性、越界异常与明文种子脱敏断言。
 */

package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.stage.RiftPreview;

public final class L026PreviewConsistencyTest {
  private static final long TEST_SEED = 20261230L;
  private static final long TEST_WEEK_ID = 4096L;
  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};

  private L026PreviewConsistencyTest() {}

  public static void main(String[] args) throws Exception {
    verifyInvalidFloorsThrow();
    verifyScalingMonotonicityAndBounds();
    verifyPreviewOutputRedactionAndParity();
    verifyAllThousandFloorsAndDirectResume();
    System.out.println(
        "PASS L026PreviewConsistencyTest: floors=1..1000 invalidFloor=OK redaction=OK resumeO1=OK");
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void checkThrowsIae(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL: " + message);
  }

  private static void checkThrowsIse(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("FAIL: " + message);
  }

  private static void verifyInvalidFloorsThrow() {
    int[] invalidFloors = {Integer.MIN_VALUE, -100, -1, 0, 1001, 2048, Integer.MAX_VALUE};
    for (int floor : invalidFloors) {
      checkThrowsIae(
          () -> RiftPreview.deriveFloorSeed(TEST_SEED, floor),
          "deriveFloorSeed must reject invalid floor " + floor);
      checkThrowsIae(
          () -> RiftPreview.floorScaling(floor),
          "floorScaling must reject invalid floor " + floor);
      checkThrowsIae(
          () -> EndlessRiftSessionService.floorScaling(floor),
          "EndlessRiftSessionService.floorScaling must reject invalid floor " + floor);
    }
  }

  private static void verifyScalingMonotonicityAndBounds() {
    RiftPreview.FloorScaling prev = null;
    for (int floor = RiftPreview.MIN_FLOOR; floor <= RiftPreview.MAX_FLOOR; floor++) {
      RiftPreview.FloorScaling cur = RiftPreview.floorScaling(floor);
      check(cur.floor() == floor, "FloorScaling.floor mismatch at " + floor);
      check(cur.equals(EndlessRiftSessionService.floorScaling(floor)),
          "Service floorScaling must match RiftPreview at floor " + floor);
      check(Double.isFinite(cur.hpMultiplier()) && cur.hpMultiplier() >= 1.0,
          "Invalid hpMultiplier at floor " + floor);
      check(Double.isFinite(cur.attackMultiplier()) && cur.attackMultiplier() >= 1.0,
          "Invalid attackMultiplier at floor " + floor);
      if (prev != null) {
        check(cur.hpMultiplier() > prev.hpMultiplier(),
            "hpMultiplier must strictly increase at floor " + floor);
        check(cur.attackMultiplier() > prev.attackMultiplier(),
            "attackMultiplier must strictly increase at floor " + floor);
      }
      prev = cur;
    }
  }

  private static void verifyPreviewOutputRedactionAndParity() {
    int layers = 12;
    var buffer = new ByteArrayOutputStream();
    try (var ps = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
      RiftPreview.run(
          new String[] {"--plan-rift", String.valueOf(TEST_SEED), String.valueOf(layers)}, ps);
    }
    String output = buffer.toString(StandardCharsets.UTF_8);
    String[] lines = output.strip().split("\\R");
    check(lines.length == layers + 1, "Expected header + " + layers + " floor lines");
    check(lines[0].equals("rift-topology-v2 6 " + TEST_SEED),
        "Header must be rift-topology-v2 6 <seed>, got: " + lines[0]);

    HexFormat hex = HexFormat.of();
    for (int floor = 1; floor <= layers; floor++) {
      long floorSeed = RiftPreview.deriveFloorSeed(TEST_SEED, floor);
      String decimalSeed = Long.toString(floorSeed);
      String hexSeed = Long.toHexString(floorSeed);
      check(!output.contains(decimalSeed),
          "RiftPreview.run must not leak decimal floorSeed for floor " + floor);
      check(!output.contains(hexSeed),
          "RiftPreview.run must not leak hex floorSeed for floor " + floor);

      byte[] expectedDoors = RiftPreview.generateTopology(floorSeed);
      RiftPreview.FloorScaling expectedScaling = RiftPreview.floorScaling(floor);
      String expectedLine = String.format(
          Locale.ROOT,
          "%d %s %s hp=%.3f atk=%.3f",
          floor,
          RiftPreview.redactedSeedDigest(floorSeed),
          hex.formatHex(expectedDoors),
          expectedScaling.hpMultiplier(),
          expectedScaling.attackMultiplier());
      check(lines[floor].equals(expectedLine),
          "Preview line mismatch at floor " + floor + ": " + lines[floor]);
    }
  }

  private static void verifyAllThousandFloorsAndDirectResume() throws Exception {
    Path tmpDir = Files.createTempDirectory("l026-rift-consistency-");
    try {
      String dbPath = tmpDir.resolve("l026_test.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        EndlessRiftSessionService.ensureSchema(db);
        verifySequentialAndResumedParity(db);
        verifyDatabaseOutOfRangeFloorRejected(db);
      }
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void verifySequentialAndResumedParity(Database db) throws Exception {
    EndlessRiftSessionService service = new EndlessRiftSessionService();
    long characterId = 9001L;
    var state = service.startRun(characterId, TEST_SEED, TEST_WEEK_ID);
    int[] resumeCheckpoints = {1, 2, 10, 100, 500, 999, 1000};
    int checkpointIdx = 0;

    for (int floor = RiftPreview.MIN_FLOOR; floor <= RiftPreview.MAX_FLOOR; floor++) {
      long derivedSeed = RiftPreview.deriveFloorSeed(TEST_SEED, floor);
      byte[] expectedDoors = RiftPreview.generateTopology(derivedSeed);
      List<EndlessRiftSessionService.RiftAffix> expectedAffixes =
          EndlessRiftSessionService.resolveAffixes(TEST_WEEK_ID, TEST_SEED, floor);
      RiftPreview.FloorScaling expectedScaling = RiftPreview.floorScaling(floor);

      check(state.floor() == floor, "Session floor mismatch at " + floor);
      check(Arrays.equals(state.doorMasks(), expectedDoors),
          "Online doorMasks must match deriveFloorSeed topology at floor " + floor);
      check(service.currentAffixes(characterId).equals(expectedAffixes),
          "Online affixes mismatch at floor " + floor);
      check(service.currentFloorScaling(characterId).equals(expectedScaling),
          "Online floorScaling mismatch at floor " + floor);

      if (checkpointIdx < resumeCheckpoints.length && resumeCheckpoints[checkpointIdx] == floor) {
        verifyResumedFloorRow(
            db, characterId, floor, expectedDoors, expectedAffixes, expectedScaling);
        checkpointIdx++;
      }
      if (floor < RiftPreview.MAX_FLOOR) {
        moveToBossCell(service, characterId, state);
        state = service.observePlayerDodgeAndAdvance(characterId, floor % 3, true);
      }
    }
  }

  private static void verifyResumedFloorRow(
      Database db,
      long characterId,
      int floor,
      byte[] expectedDoors,
      List<EndlessRiftSessionService.RiftAffix> expectedAffixes,
      RiftPreview.FloorScaling expectedScaling)
      throws Exception {
    upsertSessionRow(db, characterId, TEST_SEED, TEST_WEEK_ID, floor);
    EndlessRiftSessionService resumedService = new EndlessRiftSessionService();
    var resumed = resumedService.resumeRun(db, characterId).orElseThrow();
    check(resumed.floor() == floor, "Resumed floor mismatch at " + floor);
    check(Arrays.equals(resumed.doorMasks(), expectedDoors),
        "Resumed doorMasks mismatch at floor " + floor);
    check(resumedService.currentAffixes(characterId).equals(expectedAffixes),
        "Resumed affixes mismatch at floor " + floor);
    check(resumedService.currentFloorScaling(characterId).equals(expectedScaling),
        "Resumed floorScaling mismatch at floor " + floor);
  }

  private static void verifyDatabaseOutOfRangeFloorRejected(Database db) throws Exception {
    long lowChar = 9002L;
    upsertSessionRow(db, lowChar, TEST_SEED, TEST_WEEK_ID, 0);
    EndlessRiftSessionService lowSvc = new EndlessRiftSessionService();
    checkThrowsIse(
        () -> lowSvc.resumeRun(db, lowChar),
        "DB floor 0 must be rejected with IllegalStateException on resumeRun");

    long highChar = 9003L;
    upsertSessionRow(db, highChar, TEST_SEED, TEST_WEEK_ID, 5000);
    EndlessRiftSessionService highSvc = new EndlessRiftSessionService();
    checkThrowsIse(
        () -> highSvc.resumeRun(db, highChar),
        "DB floor 5000 must be rejected with IllegalStateException on resumeRun");

    long inconsistentChar = 9004L;
    upsertRawSessionRow(db, inconsistentChar, TEST_SEED, TEST_WEEK_ID, 1, 0, 500, "EXPLORING");
    EndlessRiftSessionService inconsistentSvc = new EndlessRiftSessionService();
    checkThrowsIse(
        () -> inconsistentSvc.resumeRun(db, inconsistentChar),
        "Inconsistent row (current_floor=1, max_cleared_floor=500) must throw IllegalStateException");

    long badCellChar = 9005L;
    upsertRawSessionRow(db, badCellChar, TEST_SEED, TEST_WEEK_ID, 1, 36, 0, "EXPLORING");
    EndlessRiftSessionService badCellSvc = new EndlessRiftSessionService();
    checkThrowsIse(
        () -> badCellSvc.resumeRun(db, badCellChar),
        "Out-of-range current_cell=36 must throw IllegalStateException");

    long badBossPhaseChar = 9006L;
    upsertRawSessionRow(db, badBossPhaseChar, TEST_SEED, TEST_WEEK_ID, 1, 0, 0, "BOSS_READY");
    EndlessRiftSessionService badBossPhaseSvc = new EndlessRiftSessionService();
    checkThrowsIse(
        () -> badBossPhaseSvc.resumeRun(db, badBossPhaseChar),
        "BOSS_READY with current_cell!=bossCell must throw IllegalStateException");

    long badClearedPhaseChar = 9007L;
    upsertRawSessionRow(db, badClearedPhaseChar, TEST_SEED, TEST_WEEK_ID, 5, 35, 4, "FLOOR_CLEARED");
    EndlessRiftSessionService badClearedPhaseSvc = new EndlessRiftSessionService();
    checkThrowsIse(
        () -> badClearedPhaseSvc.resumeRun(db, badClearedPhaseChar),
        "FLOOR_CLEARED below MAX_FLOOR must throw IllegalStateException");

    long validMaxClearedChar = 9008L;
    upsertRawSessionRow(
        db, validMaxClearedChar, TEST_SEED, TEST_WEEK_ID,
        RiftPreview.MAX_FLOOR, GRID * GRID - 1, RiftPreview.MAX_FLOOR, "FLOOR_CLEARED");
    EndlessRiftSessionService validMaxClearedSvc = new EndlessRiftSessionService();
    var resumedMax = validMaxClearedSvc.resumeRun(db, validMaxClearedChar).orElseThrow();
    check(resumedMax.floor() == RiftPreview.MAX_FLOOR && resumedMax.floorCleared(),
        "Legitimate MAX_FLOOR cleared terminal state must resume cleanly");
  }

  private static void moveToBossCell(
      EndlessRiftSessionService service,
      long characterId,
      EndlessRiftSessionService.RiftFloorState state) {
    List<Integer> path = findShortestDoorPath(state.doorMasks(), state.currentCell(), state.bossCell());
    check(!path.isEmpty(), "BFS must find a valid path to bossCell on floor " + state.floor());
    for (int dir : path) {
      service.moveDirection(characterId, dir);
    }
  }

  private static List<Integer> findShortestDoorPath(byte[] doorMasks, int start, int target) {
    int total = GRID * GRID;
    int[] prevCell = new int[total];
    int[] prevDir = new int[total];
    Arrays.fill(prevCell, -1);
    Arrays.fill(prevDir, -1);

    ArrayDeque<Integer> queue = new ArrayDeque<>();
    queue.add(start);
    prevCell[start] = start;

    while (!queue.isEmpty()) {
      int cur = queue.removeFirst();
      if (cur == target) {
        break;
      }
      int r = cur / GRID;
      int c = cur % GRID;
      for (int dir = 0; dir < 4; dir++) {
        if ((doorMasks[cur] & (1 << dir)) == 0) {
          continue;
        }
        int next = (r + DIR_DR[dir]) * GRID + (c + DIR_DC[dir]);
        if (prevCell[next] == -1) {
          prevCell[next] = cur;
          prevDir[next] = dir;
          queue.add(next);
        }
      }
    }

    if (prevCell[target] == -1) {
      return List.of();
    }
    List<Integer> dirs = new ArrayList<>();
    for (int cur = target; cur != start; cur = prevCell[cur]) {
      dirs.add(prevDir[cur]);
    }
    Collections.reverse(dirs);
    return dirs;
  }

  private static void upsertSessionRow(
      Database db, long characterId, long seed, long weekId, int floor) throws Exception {
    upsertRawSessionRow(db, characterId, seed, weekId, floor, 0, Math.max(0, floor - 1), "EXPLORING");
  }

  private static void upsertRawSessionRow(
      Database db,
      long characterId,
      long seed,
      long weekId,
      int floor,
      int cell,
      int maxCleared,
      String phase)
      throws Exception {
    String sql = "INSERT INTO rift_sessions"
        + "(character_id,seed,week_id,current_floor,current_cell,max_cleared_floor,"
        + "floor_phase,pending_blessings,active,updated_at) VALUES(?,?,?,?,?,?,?,'',1,?)"
        + " ON CONFLICT(character_id) DO UPDATE SET"
        + " seed=excluded.seed,week_id=excluded.week_id,current_floor=excluded.current_floor,"
        + " current_cell=excluded.current_cell,max_cleared_floor=excluded.max_cleared_floor,"
        + " floor_phase=excluded.floor_phase,pending_blessings='',active=1,updated_at=excluded.updated_at";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, seed);
      ps.setLong(3, weekId);
      ps.setInt(4, floor);
      ps.setInt(5, cell);
      ps.setInt(6, maxCleared);
      ps.setString(7, phase);
      ps.setLong(8, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }
}
