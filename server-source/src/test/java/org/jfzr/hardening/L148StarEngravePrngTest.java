/* 【模块职责】验证 StarEngraveService 默认随机源已切换为密码学安全的 SecureRandom，且保留测试钩子与概率边界语义。
 * 【上游入口与下游输出】独立单测通过反射与临时 SQLite 驱动 StarEngraveService，输出结构化 JSON 断言结果。
 * 【线程模型与不变量】并发采样验证 SecureRandom 线程安全；finally 必恢复规则覆盖、随机钩子并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 StarEngraveService 随机源或概率判定时同步执行本测试与 StarEngraveServiceRegression。
 */

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L148StarEngravePrngTest {
  private static final int CHAR_ID = 2001;
  private static final long GEAR_ID = 70001L;
  private static final String MAT_PIECE = "TEST_L148_MAT";
  private static final int SAMPLE_COUNT = 20_000;

  private static int assertions;

  private L148StarEngravePrngTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyDefaultSourceIsSecureRandom();
      verifyTestHookOverrideAndResetFallback();
      verifyContinuousDistributionAndNonReplay();
      verifyConcurrentSamplingSafety();
      verifyBoundaryShortCircuitAndEndToEnd();
      System.out.println("{\"l148StarEngravePrngAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      invokeResetSupplier();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148StarEngravePrngTest failed: " + label);
    }
  }

  private static DoubleSupplier readSupplier() throws Exception {
    Field field = StarEngraveService.class.getDeclaredField("randomRollSupplier");
    field.setAccessible(true);
    return (DoubleSupplier) field.get(null);
  }

  private static void invokeSetSupplier(DoubleSupplier supplier) throws Exception {
    Method method =
        StarEngraveService.class.getDeclaredMethod(
            "setRandomRollSupplierForTest", DoubleSupplier.class);
    method.setAccessible(true);
    method.invoke(null, supplier);
  }

  private static void invokeResetSupplier() throws Exception {
    Method method = StarEngraveService.class.getDeclaredMethod("resetRandomRollSupplierForTest");
    method.setAccessible(true);
    method.invoke(null);
  }

  private static void verifyDefaultSourceIsSecureRandom() throws Exception {
    Field rngField = StarEngraveService.class.getDeclaredField("SECURE_RANDOM");
    int mods = rngField.getModifiers();
    check(Modifier.isPrivate(mods) && Modifier.isStatic(mods) && Modifier.isFinal(mods),
        "SECURE_RANDOM is private static final");
    rngField.setAccessible(true);
    Object rngInstance = rngField.get(null);
    check(rngInstance instanceof SecureRandom, "SECURE_RANDOM is java.security.SecureRandom");

    for (Field field : StarEngraveService.class.getDeclaredFields()) {
      check(!ThreadLocalRandom.class.equals(field.getType()),
          "no ThreadLocalRandom field on StarEngraveService: " + field.getName());
    }

    DoubleSupplier supplier = readSupplier();
    check(supplier != null, "default randomRollSupplier is non-null");
    double probe = supplier.getAsDouble();
    check(Double.isFinite(probe) && probe >= 0.0 && probe < 1.0,
        "default supplier sample in [0.0, 1.0)");
  }

  private static void verifyTestHookOverrideAndResetFallback() throws Exception {
    invokeSetSupplier(() -> 0.42);
    DoubleSupplier stub = readSupplier();
    check(stub.getAsDouble() == 0.42 && stub.getAsDouble() == 0.42,
        "custom test supplier override is deterministic");

    invokeSetSupplier(null);
    DoubleSupplier afterNull = readSupplier();
    check(afterNull != null && afterNull != stub, "setRandomRollSupplierForTest(null) restores default");
    assertNonConstantSamples(afterNull, "after setRandomRollSupplierForTest(null)");

    invokeSetSupplier(() -> 0.77);
    invokeResetSupplier();
    DoubleSupplier afterReset = readSupplier();
    check(afterReset != null, "resetRandomRollSupplierForTest restores default");
    assertNonConstantSamples(afterReset, "after resetRandomRollSupplierForTest()");
  }

  private static void assertNonConstantSamples(DoubleSupplier supplier, String label) {
    Set<Double> distinct = new HashSet<>();
    for (int i = 0; i < 32; i++) {
      double value = supplier.getAsDouble();
      check(Double.isFinite(value) && value >= 0.0 && value < 1.0, label + " range");
      distinct.add(value);
    }
    check(distinct.size() >= 28, label + " produces non-constant values");
  }

  private static void verifyContinuousDistributionAndNonReplay() throws Exception {
    invokeResetSupplier();
    DoubleSupplier supplier = readSupplier();
    int[] deciles = new int[10];
    Set<Double> unique = new HashSet<>(SAMPLE_COUNT);
    double sum = 0.0;
    for (int i = 0; i < SAMPLE_COUNT; i++) {
      double v = supplier.getAsDouble();
      if (!Double.isFinite(v) || v < 0.0 || v >= 1.0) {
        throw new AssertionError("Sample out of [0.0, 1.0): " + v);
      }
      sum += v;
      deciles[Math.min(9, (int) (v * 10.0))]++;
      unique.add(v);
    }
    double mean = sum / SAMPLE_COUNT;
    check(mean > 0.45 && mean < 0.55, "sample mean near 0.5: " + mean);
    check(unique.size() > SAMPLE_COUNT - 100, "high uniqueness across 20k samples: " + unique.size());
    for (int i = 0; i < deciles.length; i++) {
      check(deciles[i] > 1500 && deciles[i] < 2500, "decile " + i + " balanced: " + deciles[i]);
    }

    double[] seqA = sampleSequence(supplier, 16);
    double[] seqB = sampleSequence(supplier, 16);
    check(!Arrays.equals(seqA, seqB), "consecutive SecureRandom sequences do not repeat");
  }

  private static double[] sampleSequence(DoubleSupplier supplier, int len) {
    double[] out = new double[len];
    for (int i = 0; i < len; i++) {
      out[i] = supplier.getAsDouble();
    }
    return out;
  }

  private static void verifyConcurrentSamplingSafety() throws Exception {
    invokeResetSupplier();
    DoubleSupplier supplier = readSupplier();
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        tasks.add(() -> sampleBatch(supplier, 1000));
      }
      List<Future<Integer>> futures = pool.invokeAll(tasks);
      int total = 0;
      for (Future<Integer> future : futures) {
        total += future.get();
      }
      check(total == 4000, "concurrent SecureRandom sampling completed all 4000 draws");
    } finally {
      pool.shutdownNow();
    }
  }

  private static int sampleBatch(DoubleSupplier supplier, int count) {
    for (int i = 0; i < count; i++) {
      double v = supplier.getAsDouble();
      if (!Double.isFinite(v) || v < 0.0 || v >= 1.0) {
        throw new AssertionError("Concurrent sample out of [0.0, 1.0): " + v);
      }
    }
    return count;
  }

  private static void verifyBoundaryShortCircuitAndEndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l148-star-prng-");
    Path dbFile = dir.resolve("l148.db");
    try (Database db = new Database(dbFile.toString())) {
      seedTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);

      AtomicInteger rollCalls = new AtomicInteger();
      invokeSetSupplier(() -> {
        rollCalls.incrementAndGet();
        return 0.5;
      });

      // rate == 0.0 -> short-circuits to fail without invoking RNG
      StarEngraveRuleCatalog.setTestOverride(ruleSet(0.0, 0.0, 0));
      Map<String, Object> zeroRateOut = callMakePiece(dao, session, 0);
      check(Integer.valueOf(0).equals(zeroRateOut.get("Result")), "0% rate Result=0");
      check(Boolean.FALSE.equals(zeroRateOut.get("IsMakeSuccess")), "0% rate fails");
      check(rollCalls.get() == 0, "0% rate short-circuits without calling randomRollSupplier");

      // rate == 1.0 (guaranteedAttempt=1) -> short-circuits to success without invoking RNG
      StarEngraveRuleCatalog.setTestOverride(ruleSet(0.2, 0.0, 1));
      Map<String, Object> guaranteedOut = callMakePiece(dao, session, 1);
      check(Integer.valueOf(0).equals(guaranteedOut.get("Result")), "100% guaranteed Result=0");
      check(Boolean.TRUE.equals(guaranteedOut.get("IsMakeSuccess")), "100% guaranteed succeeds");
      check(rollCalls.get() == 0, "100% rate short-circuits without calling randomRollSupplier");

      // Default SecureRandom supplier end-to-end execution
      invokeResetSupplier();
      StarEngraveRuleCatalog.setTestOverride(ruleSet(0.5, 0.25, 3));
      Map<String, Object> liveOut = callMakePiece(dao, session, 2);
      check(Integer.valueOf(0).equals(liveOut.get("Result")), "default SecureRandom makePiece Result=0");
      check(liveOut.get("IsMakeSuccess") instanceof Boolean, "default SecureRandom returns boolean outcome");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      invokeResetSupplier();
      deleteTree(dir);
    }
  }

  private static Map<String, Object> callMakePiece(
      P12WaveStateDao dao, Session session, int pieceSlot) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet pkt =
        new Packet(
            P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
            StarEngraveService.encodeMakePieceRequest(GEAR_ID, pieceSlot));
    StarEngraveService.makePiece(dao, CHAR_ID, session, pkt, overrides);
    return overrides;
  }

  private static StarEngraveRuleCatalog.RuleSet ruleSet(
      double baseRate, double pityInc, int guaranteedAttempt) {
    StarEngraveRuleCatalog.PieceRule piece =
        new StarEngraveRuleCatalog.PieceRule(
            3,
            100L,
            List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 1)),
            baseRate,
            pityInc,
            guaranteedAttempt);
    StarEngraveRuleCatalog.LevelUpRule levelUp =
        new StarEngraveRuleCatalog.LevelUpRule(100L, List.of());
    StarEngraveRuleCatalog.LevelRule level0 =
        new StarEngraveRuleCatalog.LevelRule(0, piece, levelUp);
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, level0));
  }

  private static Session makeSession(int characterId) {
    Session session = new Session("l148-prng-" + characterId, null, null);
    session.characterId(characterId);
    session.account("L148Tester");
    return session;
  }

  private static void seedTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY,"
              + "gold INTEGER NOT NULL DEFAULT 0,"
              + "dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY,"
              + "character_id INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL,"
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO game_character (id, gold, dia, updated_at) VALUES "
              + "(2001, 10000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO character_inventory (id, character_id, slot_index, item_id, stack_count, equipped) VALUES "
              + "(70001, 2001, -1, 'TEST_WEAPON_L148', 1, 1),"
              + "(70002, 2001, 0, 'TEST_L148_MAT', 20, 0)");
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
