/* 【模块职责】Loop G14 专项回归测试：覆盖小号助战、流派构筑教练、社区去重分页、探索解锁、回归许愿幂等与主城气象时钟。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时隔离 SQLite 库与临时测试目录，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】单进程隔离运行，绝不修改线上 jfzr.db 或原版 Resource 文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展 Loop G14 契约时在此补齐正反例与重登持久化断言。
 */

package org.jfzr.feature.zenith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.FormulaTables;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class LoopG14ZenithPillarsRegression {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(Class<? extends Throwable> expected, ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError("FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError("FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("loop_g14_reg_");
    try {
      verifyAltSquadPersistenceCooldownAndBonus(tempDir);
      verifyAltSquadDeleteConcurrencyBoundsAndReadOnly(tempDir);
      verifyBuildcraftAndCoachArchetypes(tempDir);
      verifyCommunityGuideDedupAndPagination(tempDir);
      verifyExplorationUnlockPersistence(tempDir);
      verifyReturneeWishlistIdempotency(tempDir);
      verifyTownWeatherClockCrossDayAndBuffs(tempDir);
      verifyDojoQolPersistenceAndReadOnly(tempDir);
      verifyDojoQolLruAndValidation();
      verifyDojoQolAntiSalvageAndTelemetryBounds();
      ZenithPillarHubStatusLifecycleRegression.verifyAll(tempDir);
      System.out.println("LOOP_G14_ZENITH_PILLARS_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyAltSquadPersistenceCooldownAndBonus(Path dir) throws Exception {
    Path dbFile = dir.resolve("alt_squad.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    var svc = new AltSquadCompanionService();
    try (Connection conn = DriverManager.getConnection(url);
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("INSERT INTO game_character VALUES "
          + "(101, 10, 'MainHero', 70, 1, NULL),"
          + "(102, 10, 'AltBlade', 70, 2, NULL),"
          + "(103, 10, 'AltGuard', 68, 3, NULL),"
          + "(104, 10, 'AltMuse', 65, 4, NULL),"
          + "(105, 10, 'DeletedAlt', 70, 2, '2026-12-30T00:00:00Z'),"
          + "(201, 20, 'ForeignHero', 70, 1, NULL)");

      var eligible = svc.listEligibleCompanions(conn, 10L, 101L);
      check(eligible.size() == 3, "Only 3 active same-account alts should be eligible");
      checkThrows(IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(101L), List.of(AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR)),
          "Self companion must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(201L), List.of(AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR)),
          "Cross-account companion must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 20L, 101L, List.of(201L), List.of(AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR)),
          "Cross-account leader must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(105L), List.of(AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR)),
          "Soft-deleted companion must be rejected");

      var roles = List.of(
          AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR,
          AltSquadCompanionService.TacticalRole.ROLE_DEFENDER_NEAR,
          AltSquadCompanionService.TacticalRole.ROLE_SUPPORTER);
      var saved = svc.saveSquad(conn, 10L, 101L, List.of(102L, 103L, 104L), roles);
      check(saved.size() == 3, "Saved 3 companions");
      var trig = svc.triggerAssist(
          conn, 10L, 101L, 102L, AltSquadCompanionService.ActionDecision.SYNERGY_BURST, 1_000L, 10_000L);
      check(trig.nextReadyAtMs() == 11_000L, "Cooldown readyAtMs must be now + cooldown");
      checkThrows(IllegalStateException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 102L, AltSquadCompanionService.ActionDecision.SYNERGY_BURST, 5_000L, 10_000L),
          "Premature assist trigger must be rejected");
    }

    // Re-login persistence check on a fresh SQLite connection
    try (Connection reopened = DriverManager.getConnection(url)) {
      var loaded = svc.loadSquad(reopened, 10L, 101L);
      check(loaded.size() == 3 && loaded.get(0).characterId() == 102L
          && loaded.get(2).role() == AltSquadCompanionService.TacticalRole.ROLE_SUPPORTER,
          "Squad must persist across relogin");
      check(svc.remainingCooldownMs(reopened, 101L, 102L, 6_000L) == 5_000L,
          "Cooldown must persist across relogin");
      var readyTrig = svc.triggerAssist(
          reopened, 10L, 101L, 102L, AltSquadCompanionService.ActionDecision.SYNERGY_BURST, 11_000L, 10_000L);
      check(readyTrig.nextReadyAtMs() == 21_000L, "Assist must succeed once cooldown expires");

      var bonus = svc.computeSquadBonus(loaded);
      check(bonus.activeCompanions() == 3 && bonus.distinctRoles() == 3
          && bonus.attackBonusRate() > 0.05 && bonus.defenseBonusRate() > 0.05
          && bonus.critRateBonus() > 0.0 && bonus.maxHpBonusRate() > 0.05,
          "Squad bonus should reflect active companions and role diversity");
      var emptyBonus = svc.computeSquadBonus(List.of());
      check(emptyBonus.activeCompanions() == 0 && emptyBonus.attackBonusRate() == 0.0,
          "Empty squad bonus must be zero");
    }
    System.out.println("[PASS] AltSquad ownership, relogin persistence, cooldown & stat bonus");
  }

  private static void verifyAltSquadDeleteConcurrencyBoundsAndReadOnly(Path dir) throws Exception {
    var svc = new AltSquadCompanionService();
    verifyAltSquadDeleteResilience(dir, svc);
    verifyAltSquadConcurrentCooldownWal(dir, svc);
    verifyAltSquadNumericAndParameterBounds(svc);
    verifyAltSquadReadOnlyZeroDdlAndPragma(dir, svc);
    System.out.println("[PASS] AltSquad delete resilience, WAL concurrency, bounds & read-only zero-DDL");
  }

  private static void verifyAltSquadDeleteResilience(Path dir, AltSquadCompanionService svc)
      throws Exception {
    Path dbFile = dir.resolve("alt_squad_delete.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("INSERT INTO game_character VALUES "
          + "(101, 10, 'MainHero', 70, 1, NULL),"
          + "(102, 10, 'AltAlive', 70, 2, NULL),"
          + "(103, 10, 'AltSoftDel', 68, 3, NULL),"
          + "(104, 10, 'AltHardDel', 65, 4, NULL),"
          + "(105, 10, 'AltAlreadyDel', 70, 2, '2026-12-30T00:00:00Z'),"
          + "(106, 10, 'AltBlankDeleteAt', 66, 3, '   '),"
          + "(201, 20, 'ForeignHero', 70, 1, NULL)");

      var eligible = svc.listEligibleCompanions(conn, 10L, 101L);
      List<Long> eligibleIds = eligible.stream().map(AltSquadCompanionService.CompanionMember::characterId).toList();
      check(eligibleIds.equals(List.of(102L, 103L, 104L, 106L)),
          "listEligibleCompanions must include blank delete_at and exclude non-blank delete_at: " + eligibleIds);

      var roles = List.of(
          AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR,
          AltSquadCompanionService.TacticalRole.ROLE_DEFENDER_NEAR,
          AltSquadCompanionService.TacticalRole.ROLE_SUPPORTER);
      svc.saveSquad(conn, 10L, 101L, List.of(102L, 103L, 104L), roles);

      st.execute("UPDATE game_character SET delete_at = '2026-12-30T00:00:00Z' WHERE id = 103");
      st.execute("DELETE FROM game_character WHERE id = 104");

      var loaded = svc.loadSquad(conn, 10L, 101L);
      check(loaded.size() == 1 && loaded.get(0).characterId() == 102L,
          "loadSquad must skip soft-deleted and hard-deleted companions, got " + loaded);

      var aliveTrig = svc.triggerAssist(
          conn, 10L, 101L, 102L, AltSquadCompanionService.ActionDecision.SYNERGY_BURST, 2_000L, 5_000L);
      check(aliveTrig.nextReadyAtMs() == 7_000L, "Alive companion assist must succeed after teammate deletion");
      checkThrows(IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 103L, AltSquadCompanionService.ActionDecision.BASIC_COMBO, 2_000L, 5_000L),
          "Soft-deleted companion assist must fail");
      checkThrows(IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 104L, AltSquadCompanionService.ActionDecision.BASIC_COMBO, 2_000L, 5_000L),
          "Hard-deleted companion assist must fail");

      check(svc.remainingCooldownMs(conn, 10L, 101L, 102L, 4_000L) == 3_000L,
          "5-arg remainingCooldownMs must return remaining cooldown for owner");
      checkThrows(IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 20L, 101L, 102L, 4_000L),
          "5-arg remainingCooldownMs must reject foreign account");
      checkThrows(IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 101L, 101L, 1_000L),
          "4-arg remainingCooldownMs must reject leaderId == companionId");
      checkThrows(IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 10L, 101L, 101L, 1_000L),
          "5-arg remainingCooldownMs must reject leaderId == companionId");
      checkThrows(IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 102L, AltSquadCompanionService.ActionDecision.BASIC_COMBO, 10_000L, 0L),
          "triggerAssist must reject cooldownMs == 0");

      st.execute("INSERT INTO p14_alt_squad_preset VALUES (101, 9, 101, 'ROLE_ATTACKER_NEAR')");
      checkThrows(IllegalStateException.class,
          () -> svc.loadSquad(conn, 10L, 101L),
          "Corrupted self companion row must still throw IllegalStateException");
    }
  }

  private static void verifyAltSquadConcurrentCooldownWal(Path dir, AltSquadCompanionService svc)
      throws Exception {
    Path dbFile = dir.resolve("alt_squad_wal.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection setup = DriverManager.getConnection(url);
        var st = setup.createStatement()) {
      st.execute("PRAGMA journal_mode=WAL");
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("INSERT INTO game_character VALUES "
          + "(101, 10, 'MainHero', 70, 1, NULL),"
          + "(102, 10, 'AltBlade', 70, 2, NULL)");
      svc.saveSquad(setup, 10L, 101L, List.of(102L),
          List.of(AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR));
    }

    ExecutorService pool = Executors.newFixedThreadPool(2);
    int doubleTriggerRounds = 0;
    try (Connection connA = DriverManager.getConnection(url);
        Connection connB = DriverManager.getConnection(url)) {
      for (int round = 0; round < 10; round++) {
        long nowMs = 10_000L + round * 20_000L;
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger cooldownRejects = new AtomicInteger();

        Future<Throwable> fA = pool.submit(() -> {
          ready.countDown();
          go.await();
          try {
            svc.triggerAssist(connA, 10L, 101L, 102L,
                AltSquadCompanionService.ActionDecision.SYNERGY_BURST, nowMs, 10_000L);
            successes.incrementAndGet();
            return null;
          } catch (IllegalStateException expected) {
            if (expected.getMessage() != null && expected.getMessage().contains("remainingMs=")) {
              cooldownRejects.incrementAndGet();
              return null;
            }
            return expected;
          } catch (Throwable t) {
            return t;
          }
        });
        Future<Throwable> fB = pool.submit(() -> {
          ready.countDown();
          go.await();
          try {
            svc.triggerAssist(connB, 10L, 101L, 102L,
                AltSquadCompanionService.ActionDecision.SYNERGY_BURST, nowMs, 10_000L);
            successes.incrementAndGet();
            return null;
          } catch (IllegalStateException expected) {
            if (expected.getMessage() != null && expected.getMessage().contains("remainingMs=")) {
              cooldownRejects.incrementAndGet();
              return null;
            }
            return expected;
          } catch (Throwable t) {
            return t;
          }
        });
        ready.await();
        go.countDown();
        Throwable errA = fA.get();
        Throwable errB = fB.get();
        check(errA == null, "Thread A unexpected error in round " + round + ": " + errA);
        check(errB == null, "Thread B unexpected error in round " + round + ": " + errB);
        if (successes.get() > 1) {
          doubleTriggerRounds++;
        }
        check(successes.get() == 1 && cooldownRejects.get() == 1,
            "Round " + round + " expected 1 success & 1 cooldown reject, got "
                + successes.get() + "/" + cooldownRejects.get());
      }
    } finally {
      pool.shutdownNow();
    }
    check(doubleTriggerRounds == 0, "Expected 0 double-trigger rounds, got " + doubleTriggerRounds);
  }

  private static void verifyAltSquadNumericAndParameterBounds(AltSquadCompanionService svc) {
    List<AltSquadCompanionService.CompanionMember> fiveValid = List.of(
        new AltSquadCompanionService.CompanionMember(1L, "A", 70, 1, AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR),
        new AltSquadCompanionService.CompanionMember(2L, "B", 70, 2, AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_FAR),
        new AltSquadCompanionService.CompanionMember(3L, "C", 70, 3, AltSquadCompanionService.TacticalRole.ROLE_DEFENDER_NEAR),
        new AltSquadCompanionService.CompanionMember(4L, "D", 70, 4, AltSquadCompanionService.TacticalRole.ROLE_SUPPORTER),
        new AltSquadCompanionService.CompanionMember(5L, "E", 70, 1, AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR));
    var capped = svc.computeSquadBonus(fiveValid);
    check(capped.activeCompanions() == 3 && capped.distinctRoles() == 3,
        "computeSquadBonus must cap activeCompanions at 3, got " + capped);

    List<AltSquadCompanionService.CompanionMember> invalidMembers = new ArrayList<>();
    invalidMembers.add(null);
    invalidMembers.add(new AltSquadCompanionService.CompanionMember(10L, "NegLv", -50, 1, AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR));
    invalidMembers.add(new AltSquadCompanionService.CompanionMember(11L, "ZeroLv", 0, 1, AltSquadCompanionService.TacticalRole.ROLE_DEFENDER_NEAR));
    invalidMembers.add(new AltSquadCompanionService.CompanionMember(0L, "ZeroId", 70, 1, AltSquadCompanionService.TacticalRole.ROLE_SUPPORTER));
    invalidMembers.add(new AltSquadCompanionService.CompanionMember(-5L, "NegId", 70, 1, AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_FAR));
    var invalidBonus = svc.computeSquadBonus(invalidMembers);
    check(invalidBonus.activeCompanions() == 0 && invalidBonus.distinctRoles() == 0
        && invalidBonus.attackBonusRate() == 0.0 && invalidBonus.defenseBonusRate() == 0.0
        && invalidBonus.critRateBonus() == 0.0 && invalidBonus.maxHpBonusRate() == 0.0,
        "Invalid members must yield zero bonus with no 0.1 floor, got " + invalidBonus);

    checkThrows(IllegalArgumentException.class,
        () -> svc.collectMagnetLoot(0.0, 0.0, -15.0, List.of()),
        "Negative magnetRadius must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> svc.collectMagnetLoot(0.0, 0.0, Double.NaN, List.of()),
        "NaN magnetRadius must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> svc.collectMagnetLoot(0.0, 0.0, Double.POSITIVE_INFINITY, List.of()),
        "Infinite magnetRadius must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> svc.collectMagnetLoot(Double.NaN, 0.0, 5.0, List.of()),
        "Non-finite petX must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> svc.collectMagnetLoot(0.0, 0.0, 5.0, null),
        "Null drops list must be rejected");

    List<AltSquadCompanionService.LootDrop> mixedDrops = new ArrayList<>();
    mixedDrops.add(null);
    mixedDrops.add(new AltSquadCompanionService.LootDrop(1L, 10.0, 20.0, 2));
    mixedDrops.add(new AltSquadCompanionService.LootDrop(2L, 10.1, 20.0, 5));
    mixedDrops.add(new AltSquadCompanionService.LootDrop(3L, Double.NaN, 20.0, 4));
    var zeroRadius = svc.collectMagnetLoot(10.0, 20.0, 0.0, mixedDrops);
    check(zeroRadius.collectedDropIds().equals(List.of(1L)) && zeroRadius.totalItems() == 2,
        "Zero magnetRadius must collect exact-coordinate drops only and skip invalid drops");
  }

  private static void verifyAltSquadReadOnlyZeroDdlAndPragma(Path dir, AltSquadCompanionService svc)
      throws Exception {
    Path emptyDb = dir.resolve("alt_squad_empty_ro.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + emptyDb.toAbsolutePath())) {
      check(!init.isClosed(), "Empty sqlite file created");
    }
    List<String> executedSql = new ArrayList<>();
    try (Connection raw = DriverManager.getConnection("jdbc:sqlite:file:" + emptyDb.toAbsolutePath() + "?mode=ro")) {
      Connection roConn = spyReadOnlyConnection(raw, executedSql);
      check(svc.loadSquad(roConn, 10L, 101L).isEmpty(), "Read-only empty DB loadSquad must return empty list");
      check(svc.remainingCooldownMs(roConn, 101L, 102L, 1_000L) == 0L,
          "Read-only empty DB remainingCooldownMs(4-arg) must return 0");
      check(svc.remainingCooldownMs(roConn, 10L, 101L, 102L, 1_000L) == 0L,
          "Read-only empty DB remainingCooldownMs(5-arg) must return 0");
    }

    Path charOnlyDb = dir.resolve("alt_squad_char_only_ro.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + charOnlyDb.toAbsolutePath());
        var st = init.createStatement()) {
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("INSERT INTO game_character VALUES "
          + "(101, 10, 'MainHero', 70, 1, NULL),"
          + "(102, 10, 'AltBlade', 70, 2, '   ')");
    }
    try (Connection raw = DriverManager.getConnection("jdbc:sqlite:file:" + charOnlyDb.toAbsolutePath() + "?mode=ro")) {
      Connection roConn = spyReadOnlyConnection(raw, executedSql);
      check(svc.loadSquad(roConn, 10L, 101L).isEmpty(), "Read-only DB without preset table must return empty");
      check(svc.remainingCooldownMs(roConn, 101L, 102L, 1_000L) == 0L,
          "Read-only DB without cooldown table must return 0");
      check(svc.remainingCooldownMs(roConn, 10L, 101L, 102L, 1_000L) == 0L,
          "Read-only DB without cooldown table (5-arg) must return 0");
      var eligible = svc.listEligibleCompanions(roConn, 10L, 101L);
      check(eligible.size() == 1 && eligible.get(0).characterId() == 102L,
          "Read-only listEligibleCompanions must work without DDL or PRAGMA");
    }
    check(!executedSql.isEmpty(), "Expected read-only queries to be observed");
    for (String sql : executedSql) {
      String trimmed = sql.stripLeading().toUpperCase(java.util.Locale.ROOT);
      check(trimmed.startsWith("SELECT "), "Read-only path executed non-SELECT SQL: " + sql);
    }
  }

  private static Connection spyReadOnlyConnection(Connection delegate, List<String> sqlLog) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String s) {
            sqlLog.add(s);
          } else if ("createStatement".equals(method.getName())) {
            throw new AssertionError("Read-only path must not call createStatement() (use PreparedStatement SELECT)");
          }
          return method.invoke(delegate, args);
        });
  }

  private static void verifyBuildcraftAndCoachArchetypes(Path dir) throws Exception {
    var synergy = new BuildcraftSynergyService();
    var rule = new BuildcraftSynergyService.ArchetypeRule(
        "BLADE_STORM",
        "Blade Storm",
        Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"),
        2,
        Set.of("DoubleSlash", "Whirlwind"),
        2,
        new BuildcraftSynergyService.StatDelta(1200.0, 0.08, 0.25, 3000.0));

    var partial = synergy.evaluateArchetypes(
        Set.of("Equip_Sword_Myth"), Set.of("DoubleSlash", "Whirlwind"), List.of(rule));
    check(partial.size() == 1 && !partial.get(0).activated()
        && partial.get(0).appliedBonus().equals(BuildcraftSynergyService.StatDelta.ZERO),
        "Partial equipment must not activate archetype");

    var full = synergy.evaluateArchetypes(
        Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"), Set.of("DoubleSlash", "Whirlwind"), List.of(rule));
    check(full.size() == 1 && full.get(0).activated()
        && full.get(0).appliedBonus().attackPower() == 1200.0,
        "Matching equipment + skills must activate archetype");

    var base = Map.of(
        BuildcraftSynergyService.Dimension.EQUIPMENT, new BuildcraftSynergyService.StatDelta(4000, 0.2, 0.3, 10000),
        BuildcraftSynergyService.Dimension.TRANSMOG_OKLAB_DYE, new BuildcraftSynergyService.StatDelta(99999, 0.9, 5.0, 99999));
    var dyeA = new BuildcraftSynergyService.AppearanceSpec("skin_1",
        new BuildcraftSynergyService.OklabDye(0.6, 0.1, -0.1),
        new BuildcraftSynergyService.OklabDye(0.8, -0.1, 0.1));
    var dyeB = new BuildcraftSynergyService.AppearanceSpec("skin_2",
        new BuildcraftSynergyService.OklabDye(0.4, -0.2, 0.2),
        new BuildcraftSynergyService.OklabDye(0.9, 0.05, -0.05));
    var snapA = synergy.evaluateWithArchetypes(base, dyeA, full);
    var snapB = synergy.evaluateWithArchetypes(base, dyeB, full);
    check(snapA.totalAttackPower() == 5200.0 && snapA.totalAttackPower() == snapB.totalAttackPower()
        && snapA.appearanceDecoupled() && snapA.dyeGamutValid(),
        "Archetype bonus must apply while transmog/dye stays decoupled");

    Path coachRes = Files.createDirectories(dir.resolve("coach_res"));
    Path resourceMinimal = Path.of("resource-minimal/Common/Script/Formula");
    if (Files.isDirectory(resourceMinimal)) {
      Path dstFormula = Files.createDirectories(coachRes.resolve("Common/Script/Formula"));
      try (var stream = Files.list(resourceMinimal)) {
        for (Path lua : stream.toList()) {
          if (Files.isRegularFile(lua)) {
            Files.copy(lua, dstFormula.resolve(lua.getFileName()));
          }
        }
      }
      Path stageDir = Files.createDirectories(coachRes.resolve("Common/Database/Stage"));
      Files.writeString(stageDir.resolve("StageDifficultySettings.xml"),
          "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item></StageDifficultySettings></Root>");
      var coach = new BuildCoachService(FormulaTables.load(coachRes));
      var diag = coach.diagnoseArchetype(Set.of("Equip_Sword_Myth"), Set.of("DoubleSlash"), rule);
      check(!diag.activated()
          && diag.matchedItems().equals(List.of("Equip_Sword_Myth"))
          && diag.missingItems().equals(List.of("Equip_Ring_Tempest"))
          && diag.missingSkills().equals(List.of("Whirlwind")),
          "Coach archetype diagnosis must list matched and missing pieces");
      var fullDiag = coach.diagnoseArchetype(
          Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"), Set.of("DoubleSlash", "Whirlwind"), rule);
      check(fullDiag.activated() && fullDiag.missingItems().isEmpty() && fullDiag.missingSkills().isEmpty(),
          "Coach archetype diagnosis must report activated when complete");

      verifyBuildcraftCoachDedupAndValidation(synergy, coach);
    }
    System.out.println("[PASS] Buildcraft & Coach archetype activation and diagnosis");
  }

  private static void verifyBuildcraftCoachDedupAndValidation(
      BuildcraftSynergyService synergy, BuildCoachService coach) {
    var bonus = new BuildcraftSynergyService.StatDelta(1000.0, 0.05, 0.10, 500.0);

    // Rule validation: whitespace variant dedup makes 2-piece threshold unreachable
    checkThrows(IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "DUP_VARIANT", "Dup Variant",
            Set.of("Equip_Sword_Myth", " Equip_Sword_Myth "), 2,
            Set.of(), 0, bonus),
        "Whitespace-variant 2-piece rule with 1 unique item must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "NEG_ITEM", "Neg Item", Set.of("Equip_Sword_Myth"), -1, Set.of(), 0, bonus),
        "Negative minRequiredItems must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "NEG_SKILL", "Neg Skill", Set.of(), 0, Set.of("DoubleSlash"), -1, bonus),
        "Negative minRequiredSkills must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "OVER_ITEM", "Over Item", Set.of("Equip_Sword_Myth"), 2, Set.of(), 0, bonus),
        "Unreachable minRequiredItems must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "OVER_SKILL", "Over Skill", Set.of(), 0, Set.of("DoubleSlash"), 2, bonus),
        "Unreachable minRequiredSkills must be rejected");
    checkThrows(IllegalArgumentException.class,
        () -> new BuildcraftSynergyService.ArchetypeRule(
            "   ", "Blank Id", Set.of("Equip_Sword_Myth"), 1, Set.of(), 0, bonus),
        "Blank archetypeId must be rejected");

    // Two distinct required items + single equipped item: neither service activates, matched count == 1
    var twoPiece = new BuildcraftSynergyService.ArchetypeRule(
        "TWO_PIECE", "Two Piece",
        Set.of("Equip_Sword_Myth", "Equip_Ring_Tempest"), 2,
        Set.of(), 0, bonus);
    var twoAct = synergy.evaluateArchetypes(Set.of("Equip_Sword_Myth"), Set.of(), List.of(twoPiece));
    var twoDiag = coach.diagnoseArchetype(Set.of("Equip_Sword_Myth"), Set.of(), twoPiece);
    check(!twoAct.get(0).activated() && twoAct.get(0).matchedItems() == 1
        && !twoDiag.activated() && twoDiag.matchedItems().equals(List.of("Equip_Sword_Myth")),
        "Single item against 2-piece rule must report matched=1 and activated=false in both services");

    // Whitespace-padded equipped input must match consistently in both services
    var onePiece = new BuildcraftSynergyService.ArchetypeRule(
        "ONE_PIECE", "One Piece",
        Set.of("Equip_Sword_Myth", " Equip_Sword_Myth "), 1,
        Set.of("DoubleSlash", " DoubleSlash "), 1, bonus);
    var padAct = synergy.evaluateArchetypes(
        Set.of(" Equip_Sword_Myth "), Set.of(" DoubleSlash "), List.of(onePiece));
    var padDiag = coach.diagnoseArchetype(
        Set.of(" Equip_Sword_Myth "), Set.of(" DoubleSlash "), onePiece);
    check(padAct.get(0).activated() && padAct.get(0).matchedItems() == 1 && padAct.get(0).matchedSkills() == 1
        && padDiag.activated()
        && padDiag.matchedItems().equals(List.of("Equip_Sword_Myth"))
        && padDiag.matchedSkills().equals(List.of("DoubleSlash")),
        "Whitespace-padded equipped item/skill must activate consistently without duplicates in both services");

    // Duplicate active ArchetypeActivation must apply bonus only once; inactive entry does not block active one
    var actInactive = new BuildcraftSynergyService.ArchetypeActivation(
        "DUP_ARCH", "Dup Arch", false, 0, 1, 0, 0, bonus);
    var act1 = new BuildcraftSynergyService.ArchetypeActivation(
        "DUP_ARCH", "Dup Arch", true, 1, 1, 0, 0, bonus);
    var act2 = new BuildcraftSynergyService.ArchetypeActivation(
        " DUP_ARCH ", "Dup Arch", true, 1, 1, 0, 0, bonus);
    var dupSnap = synergy.evaluateWithArchetypes(Map.of(), null, List.of(actInactive, act1, act2));
    check(dupSnap.totalAttackPower() == 1000.0 && dupSnap.activeCombatDimensions() == 0,
        "Duplicate archetypeId activations must apply bonus only once");

    // StatDelta.ZERO and negative/NaN deltas must not increment activeCombatDimensions
    var zeroSnap = synergy.evaluateWithArchetypes(
        Map.of(
            BuildcraftSynergyService.Dimension.EQUIPMENT, BuildcraftSynergyService.StatDelta.ZERO,
            BuildcraftSynergyService.Dimension.ENHANCE,
            new BuildcraftSynergyService.StatDelta(-50.0, Double.NaN, Double.POSITIVE_INFINITY, 0.0)),
        null, List.of());
    check(zeroSnap.activeCombatDimensions() == 0 && zeroSnap.totalAttackPower() == 0.0,
        "Zero and sanitized-to-zero deltas must not count as active combat dimensions");

    // Non-zero EQUIPMENT + non-zero TRANSMOG_OKLAB_DYE => activeCombatDimensions == 1, transmog decoupled
    var decoupledSnap = synergy.evaluateWithArchetypes(
        Map.of(
            BuildcraftSynergyService.Dimension.EQUIPMENT, bonus,
            BuildcraftSynergyService.Dimension.TRANSMOG_OKLAB_DYE,
            new BuildcraftSynergyService.StatDelta(99999.0, 0.9, 5.0, 99999.0)),
        null, List.of());
    check(decoupledSnap.activeCombatDimensions() == 1
        && decoupledSnap.totalAttackPower() == 1000.0
        && decoupledSnap.appearanceDecoupled(),
        "Only active combat dimensions count and TRANSMOG_OKLAB_DYE stays decoupled");

    // Null dimension key must throw IllegalArgumentException rather than NullPointerException
    Map<BuildcraftSynergyService.Dimension, BuildcraftSynergyService.StatDelta> nullKeyInputs = new HashMap<>();
    nullKeyInputs.put(null, bonus);
    checkThrows(IllegalArgumentException.class,
        () -> synergy.evaluateWithArchetypes(nullKeyInputs, null, List.of()),
        "Null dimension key must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> coach.diagnoseArchetype(Set.of(), Set.of(), null),
        "Null rule in diagnoseArchetype must throw IllegalArgumentException");
    System.out.println("[PASS] Buildcraft & Coach dedup, normalization, aggregation & rule validation");
  }

  private static void verifyCommunityGuideDedupAndPagination(Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog.sqlite");
    String sha = createMiniBuildCatalog(catalogPath);
    Path shelfPath = dir.resolve("shelf.sqlite");
    String id1;
    String id2;
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      svc.ensureReference("WARRIOR");
      id1 = svc.save("WARRIOR", guideJson("WARRIOR", "Alpha Build"));
      id2 = svc.save("WARRIOR", guideJson("WARRIOR", "Beta Build"));
      svc.save("WARRIOR", guideJson("WARRIOR", "Gamma Build"));
      svc.save("WARRIOR", guideJson("WARRIOR", "Delta Build"));

      // Like & favorite deduplication
      var r1 = svc.toggleLike("WARRIOR", id1, 1001L, true, 100L);
      var r2 = svc.toggleLike("WARRIOR", id1, 1001L, true, 200L);
      check(r1.likeCount() == 1 && r2.likeCount() == 1 && r2.likedByActor(),
          "Duplicate like by same actor must be deduplicated");
      var r3 = svc.toggleLike("WARRIOR", id1, 1002L, true, 300L);
      check(r3.likeCount() == 2, "Distinct actor like should increment count");
      var f1 = svc.toggleFavorite("WARRIOR", id1, 1001L, true, 400L);
      var f2 = svc.toggleFavorite("WARRIOR", id1, 1001L, true, 500L);
      check(f1.favoriteCount() == 1 && f2.favoriteCount() == 1 && f2.favoritedByActor(),
          "Duplicate favorite by same actor must be deduplicated");
      check(svc.listFavorites("WARRIOR", 1001L).size() == 1, "Actor should see 1 favorite");

      // Pagination boundaries (5 guides total: stock + 4 custom)
      var p1 = svc.listPage("WARRIOR", 1, 2);
      var p2 = svc.listPage("WARRIOR", 2, 2);
      var p3 = svc.listPage("WARRIOR", 3, 2);
      var p4 = svc.listPage("WARRIOR", 4, 2);
      check(p1.totalItems() == 5 && p1.totalPages() == 3 && p1.items().size() == 2 && !p1.hasPrev() && p1.hasNext(),
          "Page 1 pagination metadata mismatch");
      check(p2.items().size() == 2 && p2.hasPrev() && p2.hasNext(), "Page 2 pagination mismatch");
      check(p3.items().size() == 1 && p3.hasPrev() && !p3.hasNext(), "Page 3 pagination mismatch");
      check(p4.items().isEmpty() && !p4.hasPrev() && !p4.hasNext(), "Overflow page must return empty list with hasPrev=false");
      checkThrows(IllegalArgumentException.class, () -> svc.listPage("WARRIOR", 0, 2), "page=0 rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.listPage("WARRIOR", 1, 0), "pageSize=0 rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.listPage("WARRIOR", 1, 51), "pageSize>50 rejected");
      check(!id1.equals(id2), "Distinct guides have distinct IDs");

      // Role validation across entry points
      checkThrows(IllegalArgumentException.class, () -> svc.list(null), "list(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.list("  "), "list(blank) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.listPage(null, 1, 10), "listPage(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.listFavorites(null, 1L), "listFavorites(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.listFavoritesPage("  ", 1L, 1, 10), "listFavoritesPage(blank) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.current(null), "current(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.pin(null, id1), "pin(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.like(null, id1, true), "like(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.toggleLike(null, id1, 1L, true, 1L), "toggleLike(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.toggleFavorite(" ", id1, 1L, true, 1L), "toggleFavorite(blank) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.reactionSummary(null, id1, 1L), "reactionSummary(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.export(null, id1), "export(null) rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.read(null, id1), "read(null) rejected");
    }

    // Reopen shelf to verify persistence of reactions
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var reopened = new CommunityBuildGuideService(catalog, shelfPath)) {
      var summary = reopened.reactionSummary("WARRIOR", id1, 1001L);
      check(summary.likeCount() == 2 && summary.favoriteCount() == 1
          && summary.likedByActor() && summary.favoritedByActor(),
          "Deduplicated likes/favorites must persist across reopen");
    }

    verifyCommunityGuideLikeTruthSourceAndFavoritesPage(dir, catalogPath, sha);
    System.out.println("[PASS] CommunityBuildGuide like/favorite dedup & pagination boundaries");
  }

  private static void verifyCommunityGuideLikeTruthSourceAndFavoritesPage(
      Path dir, Path catalogPath, String sha) throws Exception {
    Path shelfPath = dir.resolve("shelf_likes_truth.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      svc.ensureReference("WARRIOR");
      String alphaId = svc.save("WARRIOR", guideJson("WARRIOR", "Alpha Unliked"));
      String zetaId = svc.save("WARRIOR", guideJson("WARRIOR", "Zeta Popular"));

      // totalItems=3, pageSize=2 -> totalPages=2, page=99 must return hasPrev=false, hasNext=false
      var overflow = svc.listPage("WARRIOR", 99, 2);
      check(overflow.totalItems() == 3 && overflow.totalPages() == 2
          && overflow.items().isEmpty() && !overflow.hasPrev() && !overflow.hasNext(),
          "Out-of-range page 99 must return empty items with hasPrev=false and hasNext=false");

      // 3 distinct actors like Zeta Popular
      svc.toggleLike("WARRIOR", zetaId, 2001L, true, 1000L);
      svc.toggleLike("WARRIOR", zetaId, 2002L, true, 1001L);
      svc.toggleLike("WARRIOR", zetaId, 2003L, true, 1002L);

      var listed = svc.list("WARRIOR");
      var paged = svc.listPage("WARRIOR", 1, 10).items();
      int listIdxAlpha = indexOfGuide(listed, alphaId);
      int listIdxZeta = indexOfGuide(listed, zetaId);
      int pageIdxAlpha = indexOfGuide(paged, alphaId);
      int pageIdxZeta = indexOfGuide(paged, zetaId);
      check(listIdxZeta >= 0 && listIdxAlpha >= 0 && listIdxZeta < listIdxAlpha,
          "3-like Zeta Popular must rank before 0-like Alpha Unliked in list()");
      check(pageIdxZeta >= 0 && pageIdxAlpha >= 0 && pageIdxZeta < pageIdxAlpha,
          "3-like Zeta Popular must rank before 0-like Alpha Unliked in listPage()");
      check(((Number) listed.get(listIdxZeta).get("like_count")).intValue() == 3
          && ((Number) listed.get(listIdxZeta).get("liked")).intValue() == 3,
          "Zeta Popular like_count and liked must equal 3 in list()");
      check(((Number) paged.get(pageIdxZeta).get("like_count")).intValue() == 3
          && ((Number) paged.get(pageIdxZeta).get("liked")).intValue() == 3,
          "Zeta Popular like_count and liked must equal 3 in listPage()");

      // Unlike all 3 -> Alpha Unliked returns ahead of Zeta Popular alphabetically
      svc.toggleLike("WARRIOR", zetaId, 2001L, false, 1010L);
      svc.toggleLike("WARRIOR", zetaId, 2002L, false, 1011L);
      svc.toggleLike("WARRIOR", zetaId, 2003L, false, 1012L);
      var afterUnlike = svc.list("WARRIOR");
      int idxA2 = indexOfGuide(afterUnlike, alphaId);
      int idxZ2 = indexOfGuide(afterUnlike, zetaId);
      check(idxA2 < idxZ2 && ((Number) afterUnlike.get(idxZ2).get("like_count")).intValue() == 0
          && ((Number) afterUnlike.get(idxZ2).get("liked")).intValue() == 0,
          "After unliking all 3, Alpha Unliked must return ahead of Zeta Popular with like_count=0");

      // Legacy like() compatibility via actor_id=0
      svc.like("WARRIOR", zetaId, true);
      var afterLegacyLike = svc.list("WARRIOR");
      int idxZLegacy = indexOfGuide(afterLegacyLike, zetaId);
      check(idxZLegacy < indexOfGuide(afterLegacyLike, alphaId)
          && ((Number) afterLegacyLike.get(idxZLegacy).get("like_count")).intValue() == 1
          && ((Number) afterLegacyLike.get(idxZLegacy).get("liked")).intValue() == 1,
          "Legacy like(true) must reflect in unified like_count and ranking");
      svc.like("WARRIOR", zetaId, false);

      // Paginated favorites (5 favorites total)
      String b3 = svc.save("WARRIOR", guideJson("WARRIOR", "Fav Guide 3"));
      String b4 = svc.save("WARRIOR", guideJson("WARRIOR", "Fav Guide 4"));
      String b5 = svc.save("WARRIOR", guideJson("WARRIOR", "Fav Guide 5"));
      svc.toggleFavorite("WARRIOR", alphaId, 1001L, true, 100L);
      svc.toggleFavorite("WARRIOR", zetaId, 1001L, true, 200L);
      svc.toggleFavorite("WARRIOR", b3, 1001L, true, 300L);
      svc.toggleFavorite("WARRIOR", b4, 1001L, true, 400L);
      svc.toggleFavorite("WARRIOR", b5, 1001L, true, 500L);

      var favP1 = svc.listFavoritesPage("WARRIOR", 1001L, 1, 2);
      var favP3 = svc.listFavoritesPage("WARRIOR", 1001L, 3, 2);
      var favP4 = svc.listFavoritesPage("WARRIOR", 1001L, 4, 2);
      check(favP1.totalItems() == 5 && favP1.totalPages() == 3 && favP1.items().size() == 2
          && !favP1.hasPrev() && favP1.hasNext()
          && b5.equals(favP1.items().get(0).get("id"))
          && b4.equals(favP1.items().get(1).get("id"))
          && favP1.items().get(0).containsKey("like_count")
          && favP1.items().get(0).containsKey("liked")
          && favP1.items().get(0).containsKey("pinned")
          && ((Number) favP1.items().get(0).get("favorited_at_ms")).longValue() == 500L,
          "listFavoritesPage page 1 mismatch");
      check(favP3.items().size() == 1 && favP3.hasPrev() && !favP3.hasNext()
          && alphaId.equals(favP3.items().get(0).get("id")),
          "listFavoritesPage page 3 mismatch");
      check(favP4.items().isEmpty() && !favP4.hasPrev() && !favP4.hasNext(),
          "listFavoritesPage overflow page 4 must have hasPrev=false and hasNext=false");
      checkThrows(IllegalArgumentException.class,
          () -> svc.listFavoritesPage("WARRIOR", 1001L, 1, 51),
          "listFavoritesPage pageSize>50 rejected");
    }
  }

  private static int indexOfGuide(List<Map<String, Object>> rows, String id) {
    for (int i = 0; i < rows.size(); i++) {
      if (id.equals(rows.get(i).get("id"))) {
        return i;
      }
    }
    return -1;
  }

  private static void verifyExplorationUnlockPersistence(Path dir) throws Exception {
    Path emptyRoot = Files.createDirectories(dir.resolve("exp_res"));
    var catalog = ExplorationEffectCatalogService.scan(emptyRoot);
    Path dbFile = dir.resolve("exploration.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      var u1 = catalog.recordUnlockProgress(conn, 501L, "zone:harbor:sigil_01", 2, 5, 1000L);
      check(u1.progress() == 2 && !u1.unlocked() && u1.unlockedAtMs() == 0L, "Partial progress persisted");
      var u2 = catalog.recordUnlockProgress(conn, 501L, "zone:harbor:sigil_01", 4, 5, 2000L);
      check(u2.progress() == 5 && u2.unlocked() && u2.unlockedAtMs() == 2000L, "Reached target unlocks with timestamp");
      var u3 = catalog.recordUnlockProgress(conn, 501L, "zone:harbor:sigil_01", 3, 5, 9000L);
      check(u3.progress() == 5 && u3.unlocked() && u3.unlockedAtMs() == 2000L,
          "Unlock timestamp must remain idempotent");
    }
    try (Connection reopened = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(reopened, 501L);
      check(rows.size() == 1 && rows.get(0).unlocked() && rows.get(0).unlockedAtMs() == 2000L
          && catalog.countUnlocked(reopened, 501L) == 1,
          "Exploration unlock progress must persist across reopen");
    }
    verifyExplorationFallbackAndReadOnlySnapshot(dir, catalog);
    verifyExplorationMonotonicUnlockAndExternalTx(dir, catalog);
    verifyExplorationConcurrentWalWrites(dir, catalog);
    System.out.println("[PASS] ExplorationEffectCatalog unlock progress persistence");
  }

  private static void verifyExplorationFallbackAndReadOnlySnapshot(
      Path dir, ExplorationEffectCatalogService catalog) throws Exception {
    String fallback = "Effect/Common/Zenith_SafeFallback_Aura.effectInfo";
    check(fallback.equals(catalog.resolveEffectOrFallback(null)),
        "Null effect ref must safely return fallback effect");
    check(fallback.equals(catalog.resolveEffectOrFallback("   ")),
        "Blank effect ref must safely return fallback effect");
    check(fallback.equals(catalog.resolveEffectOrFallback("")),
        "Empty effect ref must safely return fallback effect");
    check("Effect/Valid/Hero_Slash.effectInfo".equals(
        catalog.resolveEffectOrFallback("Effect/Valid/Hero_Slash.effectInfo")),
        "Valid non-missing effect ref must be returned unchanged");

    Path roDb = dir.resolve("exploration_ro.db");
    Files.createFile(roDb);
    String roUri = "jdbc:sqlite:file:" + roDb.toAbsolutePath().toString().replace('\\', '/') + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUri)) {
      check(catalog.loadUnlockProgress(roConn, 501L).isEmpty(),
          "Read-only snapshot without unlock table must return empty list");
      check(catalog.countUnlocked(roConn, 501L) == 0,
          "Read-only snapshot without unlock table must return count 0");
    }
    try (Connection rwConn = DriverManager.getConnection("jdbc:sqlite:" + roDb.toAbsolutePath())) {
      var u = catalog.recordUnlockProgress(rwConn, 501L, "zone:citadel:beacon_01", 3, 3, 4000L);
      check(u.unlocked() && u.progress() == 3 && u.target() == 3, "Writable unlock succeeded");
    }
    try (Connection roConn = DriverManager.getConnection(roUri)) {
      var rows = catalog.loadUnlockProgress(roConn, 501L);
      check(rows.size() == 1 && rows.get(0).unlocked() && rows.get(0).unlockedAtMs() == 4000L
          && catalog.countUnlocked(roConn, 501L) == 1,
          "Read-only snapshot after write must return unlocked row and count 1");
    }
  }

  private static void verifyExplorationMonotonicUnlockAndExternalTx(
      Path dir, ExplorationEffectCatalogService catalog) throws Exception {
    Path dbFile = dir.resolve("exploration_monotonic.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      var first = catalog.recordUnlockProgress(conn, 502L, "zone:harbor:sigil_mono", 5, 5, 2000L);
      check(first.progress() == 5 && first.target() == 5 && first.unlocked()
          && first.unlockedAtMs() == 2000L && first.updatedAtMs() == 2000L,
          "Initial unlock should lock progress == target and timestamps");
      var reentryZero = catalog.recordUnlockProgress(conn, 502L, "zone:harbor:sigil_mono", 0, 10, 9000L);
      check(reentryZero.progress() == 5 && reentryZero.target() == 5 && reentryZero.unlocked()
          && reentryZero.unlockedAtMs() == 2000L && reentryZero.updatedAtMs() == 2000L,
          "Unlocked entry re-entry with higher target and delta=0 must stay immutable");
      var reentryPos = catalog.recordUnlockProgress(conn, 502L, "zone:harbor:sigil_mono", 3, 10, 9500L);
      check(reentryPos.progress() == 5 && reentryPos.target() == 5 && reentryPos.unlocked()
          && reentryPos.unlockedAtMs() == 2000L && reentryPos.updatedAtMs() == 2000L,
          "Unlocked entry re-entry with higher target and positive delta must stay immutable");

      // External transaction rollback and commit
      conn.setAutoCommit(false);
      catalog.recordUnlockProgress(conn, 502L, "zone:harbor:tx_rollback", 1, 1, 3000L);
      conn.rollback();
      catalog.recordUnlockProgress(conn, 502L, "zone:harbor:tx_commit", 1, 1, 3500L);
      conn.commit();
      conn.setAutoCommit(true);
    }
    try (Connection reopened = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(reopened, 502L);
      check(rows.size() == 2 && catalog.countUnlocked(reopened, 502L) == 2,
          "Committed external tx persists while rolled-back entry is absent");
      var mono = rows.get(0);
      check("zone:harbor:sigil_mono".equals(mono.entryKey())
          && mono.progress() == 5 && mono.target() == 5 && mono.unlocked()
          && mono.unlockedAtMs() == 2000L && mono.updatedAtMs() == 2000L,
          "Persisted monotonic unlock row must preserve target and updatedAtMs");
    }
  }

  private static void verifyExplorationConcurrentWalWrites(
      Path dir, ExplorationEffectCatalogService catalog) throws Exception {
    Path walDb = dir.resolve("exploration_wal.db");
    String url = "jdbc:sqlite:" + walDb.toAbsolutePath();
    try (Connection init = DriverManager.getConnection(url);
        var st = init.createStatement()) {
      st.execute("PRAGMA journal_mode=WAL");
    }
    CountDownLatch start = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Runnable workerA = () -> runConcurrentExplorationBatch(url, catalog, start, failure, "t1", 10);
    Runnable workerB = () -> runConcurrentExplorationBatch(url, catalog, start, failure, "t2", 10);
    Thread t1 = new Thread(workerA, "exp-wal-1");
    Thread t2 = new Thread(workerB, "exp-wal-2");
    t1.start();
    t2.start();
    start.countDown();
    t1.join(15_000L);
    t2.join(15_000L);
    check(!t1.isAlive() && !t2.isAlive(), "Concurrent WAL writers must not deadlock");
    if (failure.get() != null) {
      throw new AssertionError("Concurrent WAL writes failed", failure.get());
    }
    try (Connection verify = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(verify, 503L);
      check(rows.size() == 21 && catalog.countUnlocked(verify, 503L) == 21,
          "Expected 20 distinct + 1 shared unlocked entries under WAL concurrency, got " + rows.size());
      for (var row : rows) {
        check(row.unlocked() && row.progress() == row.target(),
            "Every unlocked WAL row must preserve progress == target: " + row);
      }
    }
  }

  private static void runConcurrentExplorationBatch(
      String url, ExplorationEffectCatalogService catalog, CountDownLatch start,
      AtomicReference<Throwable> failure, String tag, int count) {
    try (Connection conn = DriverManager.getConnection(url)) {
      start.await();
      for (int i = 0; i < count; i++) {
        catalog.recordUnlockProgress(conn, 503L, "zone:wal:" + tag + ":" + i, 2, 2, 5000L + i);
        catalog.recordUnlockProgress(conn, 503L, "zone:wal:shared", 1, 4, 6000L + i);
      }
    } catch (Throwable t) {
      failure.compareAndSet(null, t);
    }
  }

  private static void verifyReturneeWishlistIdempotency(Path dir) throws Exception {
    Path resRoot = Files.createDirectories(dir.resolve("returnee_res"));
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Files.writeString(dbDir.resolve("ReturneeInfo.xml"), """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>
            <item>
              <value>
                <Id value="1"/>
                <ReturneePeriod value="14"/>
                <ReturneePreferentialDate value="30"/>
                <ReturneeGift value="Gift_Returnee_Box"/>
                <ReturneeGiftValue value="1"/>
              </value>
            </item>
          </ReturneeGradeInfos>
        </ReturneeInfo>
        """);
    check(ReturneeStockXml.forParser(null) == null, "Null XML input must safely return null");
    var svc = ReturneeWishlistService.loadFromResourceRoot(resRoot);
    Path dbFile = dir.resolve("returnee.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();

    try (Connection conn = DriverManager.getConnection(url)) {
      svc.setWishlist(conn, 701L, "Equip_Myth_Edge", 4, 100L);
      var s1 = svc.recordStageClear(conn, 701L, true, 200L);
      check(s1.clears() == 2 && !s1.guaranteedReady(), "Returnee clear adds +2");
      checkThrows(IllegalStateException.class,
          () -> svc.claimGuaranteedItemIdempotent(conn, 701L, "tok-early", 250L),
          "Premature claim must fail");
      var s2 = svc.recordStageClear(conn, 701L, true, 300L);
      check(s2.clears() == 4 && s2.guaranteedReady(), "Pity ready at 4");
    }

    // Reopen to verify pity count persistence & idempotent single-claim
    try (Connection reopened = DriverManager.getConnection(url)) {
      check(svc.readStatus(reopened, 701L).clears() == 4, "Pity count persists across reopen");
      var c1 = svc.claimGuaranteedItemIdempotent(reopened, 701L, "tok-claim-001", 400L);
      check(c1.freshlyGranted() && "Equip_Myth_Edge".equals(c1.itemId()), "First claim grants target item");
      check(svc.readStatus(reopened, 701L).clears() == 0, "Pity count resets to 0 after claim");

      var replay = svc.claimGuaranteedItemIdempotent(reopened, 701L, "tok-claim-001", 450L);
      check(!replay.freshlyGranted() && "Equip_Myth_Edge".equals(replay.itemId()) && replay.claimedAtMs() == 400L,
          "Replayed claim token must be idempotent and not double-grant");
      checkThrows(IllegalArgumentException.class,
          () -> svc.claimGuaranteedItemIdempotent(reopened, 702L, "tok-claim-001", 500L),
          "Cross-character claim token reuse must fail");
      checkThrows(IllegalStateException.class,
          () -> svc.claimGuaranteedItemIdempotent(reopened, 701L, "tok-claim-002", 550L),
          "New token with 0 pity must fail");
      check(svc.listClaimReceipts(reopened, 701L).size() == 1, "Exactly one claim receipt persisted");
    }
    ReturneeWishlistRegression.verifyAll(dir.resolve("returnee_contract"));
    System.out.println("[PASS] ReturneeWishlist pity persistence & idempotent claim");
  }

  private static void verifyTownWeatherClockCrossDayAndBuffs(Path dir) throws Exception {
    Instant instant = Instant.parse("2026-12-31T23:59:59Z");
    var utcClock = new TownWeatherClockService(Clock.fixed(instant, ZoneOffset.UTC));
    var shanghaiClock = new TownWeatherClockService(Clock.fixed(instant, ZoneId.of("Asia/Shanghai")));
    check(utcClock.sampleNow().equals(shanghaiClock.sampleNow()),
        "Clock timezone offset must normalize to unified UTC");

    var beforeMidnight = utcClock.sampleAtUtcDateTime(LocalDate.of(2026, 12, 31), 23, 59, 59);
    var atMidnight = utcClock.sampleAtUtcDateTime(LocalDate.of(2027, 1, 1), 0, 0, 0);
    var atMidnightPlus1s = utcClock.sampleAtUtcDateTime(LocalDate.of(2027, 1, 1), 0, 0, 1);
    var atMidnightRepeat = utcClock.sampleAtInstant(Instant.parse("2027-01-01T00:00:00Z"));
    check(atMidnight.equals(atMidnightRepeat), "UTC midnight sampling must be deterministic");
    check(beforeMidnight.gameHour() > 23.9 && atMidnight.gameHour() == 0.0,
        "UTC day boundary must wrap gameHour cleanly to 0.0");
    check(atMidnight.weather() == atMidnightPlus1s.weather(),
        "Samples within the same 15-min UTC weather window must match");
    check(utcClock.dayPhaseAt(6.0) == TownWeatherClockService.DayPhase.DAWN
        && utcClock.dayPhaseAt(12.0) == TownWeatherClockService.DayPhase.DAY
        && utcClock.dayPhaseAt(19.0) == TownWeatherClockService.DayPhase.DUSK
        && utcClock.dayPhaseAt(23.0) == TownWeatherClockService.DayPhase.NIGHT,
        "DayPhase buckets must match game hour");

    long sampleMs = instant.toEpochMilli();
    var townBuff = utcClock.queryZoneBuff("town_square", sampleMs);
    var harborBuff = utcClock.queryZoneBuff("harbor_port", sampleMs);
    var citadelBuff = utcClock.queryZoneBuff("sky_citadel", sampleMs);
    check(citadelBuff.expBonusRate() > harborBuff.expBonusRate()
        && harborBuff.expBonusRate() > townBuff.expBonusRate(),
        "Zone buff multipliers must apply deterministically");
    checkThrows(IllegalArgumentException.class,
        () -> utcClock.queryZoneBuff("   ", sampleMs), "Blank zoneId must be rejected");
    verifyTownWeatherEdgeContracts(utcClock, sampleMs, townBuff, harborBuff, citadelBuff);

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    TownSkyAlmanac.writeUtcDate(LocalDate.of(2027, 1, 1), 1, new PrintStream(baos, true, StandardCharsets.UTF_8));
    String[] lines = baos.toString(StandardCharsets.UTF_8).strip().split("\\R");
    check(lines.length == 97 && "P18_TOWN_ALMANAC_V1".equals(lines[0]),
        "Almanac UTC export must produce header + 96 rows");
    try {
      TownSkyAlmanac.writeUtcDate(LocalDate.of(2027, 1, 1), 1, null);
      throw new AssertionError("FAIL (Null out must throw NPE): succeeded unexpectedly");
    } catch (NullPointerException expected) {
      check("out required".equals(expected.getMessage()),
          "Almanac null out must report 'out required'");
    }

    var hub = ZenithPillarHub.create(dir);
    try {
      check(hub.townZoneBuff("sky_citadel", sampleMs).equals(citadelBuff),
          "ZenithPillarHub zone buff must delegate deterministically");
    } finally {
      hub.detachIfActive();
    }

    var dojo = new DojoAndQolService();
    check(!dojo.evaluateAntiSalvage(new DojoAndQolService.GearItemDescriptor(1L, 1, 0, null, false)).blocked(),
        "Dojo anti-salvage handles null rareAffixes safely");
    System.out.println("[PASS] TownWeatherClock UTC cross-day consistency, zone buffs & almanac");
  }

  private static void verifyDojoQolPersistenceAndReadOnly(Path dir) throws Exception {
    Path roDb = dir.resolve("dojo_empty_ro.db");
    Files.createFile(roDb);
    var roService = new DojoAndQolService();
    String roUrl = "jdbc:sqlite:file:" + roDb.toAbsolutePath() + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUrl)) {
      check(roService.listPresets(roConn, 9001L).isEmpty(),
          "Read-only empty DB listPresets must return empty without DDL");
      checkThrows(IllegalArgumentException.class,
          () -> roService.swapPreset(roConn, 9001L, 0),
          "Read-only empty DB swapPreset must throw IllegalArgumentException, not SQLITE_READONLY");
    }

    Path dbFile = dir.resolve("dojo_presets.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    var writer = new DojoAndQolService();
    try (Connection conn = DriverManager.getConnection(url)) {
      var saved0 = writer.savePreset(conn, 9001L, 0, "  RaidBurst ", List.of(101L, 102L), List.of(1, 2, 3), 1000L);
      check("RaidBurst".equals(saved0.name())
          && saved0.equippedItemUids().equals(List.of(101L, 102L))
          && saved0.skillIds().equals(List.of(1, 2, 3)),
          "Saved SQLite preset must match input");
      writer.savePreset(conn, 9001L, 2, "EmptyBuild", List.of(), List.of(), 1500L);
      writer.savePreset(conn, 9001L, 0, "RaidBurst", List.of(101L, 102L), List.of(1, 2, 3), 2000L);

      var nullItems = new ArrayList<Long>();
      nullItems.add(101L);
      nullItems.add(null);
      checkThrows(IllegalArgumentException.class,
          () -> writer.savePreset(conn, 9001L, 1, "Bad", nullItems, List.of(1), 1000L),
          "Null element in items must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> writer.savePreset(conn, 9001L, 1, "Bad", List.of(101L), List.of(1), -1L),
          "Negative nowMs must be rejected");
    }

    var freshReader = new DojoAndQolService();
    try (Connection reopened = DriverManager.getConnection(url)) {
      var loaded = freshReader.swapPreset(reopened, 9001L, 0);
      check("RaidBurst".equals(loaded.name())
          && loaded.equippedItemUids().equals(List.of(101L, 102L))
          && loaded.skillIds().equals(List.of(1, 2, 3)),
          "Preset must survive fresh service instance and reopened SQLite connection");
      var all = freshReader.listPresets(reopened, 9001L);
      check(all.size() == 2 && all.get(0).slotIndex() == 0 && all.get(1).slotIndex() == 2
          && all.get(1).equippedItemUids().isEmpty() && all.get(1).skillIds().isEmpty(),
          "listPresets must return ordered presets including empty-list slots");
    }
    System.out.println("[PASS] DojoAndQol SQLite persistence & read-only zero-DDL");
  }

  private static void verifyDojoQolLruAndValidation() {
    var dojo = new DojoAndQolService();
    int limit = DojoAndQolService.MAX_CACHED_CHARACTERS;
    dojo.savePreset(1L, 0, "Char1", List.of(1L), List.of(1));
    dojo.savePreset(2L, 0, "Char2", List.of(2L), List.of(2));
    // Touch character 1 so character 2 becomes the eldest unaccessed entry
    check("Char1".equals(dojo.swapPreset(1L, 0).name()), "Char1 swap before eviction");
    for (long cid = 3L; cid <= limit + 1L; cid++) {
      dojo.savePreset(cid, 0, "Char" + cid, List.of(cid), List.of((int) cid));
    }
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(2L, 0),
        "Eldest unaccessed character must be evicted past MAX_CACHED_CHARACTERS");
    check("Char1".equals(dojo.swapPreset(1L, 0).name()),
        "Recently accessed character must remain in LRU cache");
    dojo.evictCharacter(1L);
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(1L, 0),
        "Explicitly evicted character must no longer be cached");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(0L, 0), "Non-positive characterId rejected in swapPreset");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(3L, -1), "Negative slotIndex rejected in swapPreset");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(3L, 8), "Out-of-range slotIndex rejected in swapPreset");
    System.out.println("[PASS] DojoAndQol bounded LRU eviction & swapPreset validation");
  }

  private static void verifyDojoQolAntiSalvageAndTelemetryBounds() {
    var dojo = new DojoAndQolService();
    var lower = dojo.evaluateAntiSalvage(
        new DojoAndQolService.GearItemDescriptor(10L, 1, 0, Set.of("boss_damage"), false));
    check(lower.blocked() && "RARE_AFFIX_BOSS_DAMAGE".equals(lower.reason()),
        "Lowercase protected affix must be blocked and normalized");
    var spaced = dojo.evaluateAntiSalvage(
        new DojoAndQolService.GearItemDescriptor(11L, 1, 0, Set.of(" BOSS_DAMAGE "), false));
    check(spaced.blocked() && "RARE_AFFIX_BOSS_DAMAGE".equals(spaced.reason()),
        "Whitespace-padded protected affix must be blocked and normalized");
    var withNull = new HashSet<String>();
    withNull.add(null);
    withNull.add("ordinary_affix");
    check(!dojo.evaluateAntiSalvage(
        new DojoAndQolService.GearItemDescriptor(12L, 1, 0, withNull, false)).blocked(),
        "Set containing null affix must not throw NPE");

    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(100L), 0, Double.NaN), "NaN durationSec rejected");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(100L), 0, Double.POSITIVE_INFINITY), "Infinity durationSec rejected");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(100L), 0, -1.0), "Negative durationSec rejected");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(null, 0, 1.0), "Null hitDamages rejected");

    var sat = dojo.aggregateDojo(List.of(Long.MAX_VALUE - 10L, 100L), 1, 1.0);
    check(sat.totalDamage() == Long.MAX_VALUE && sat.hitCount() == 2 && sat.dps() > 0.0,
        "Saturating damage addition must clamp to Long.MAX_VALUE with positive DPS");
    var neg = dojo.aggregateDojo(List.of(-50L, -10L), 0, 1.0);
    check(neg.totalDamage() == 0L && neg.hitCount() == 0,
        "Negative damages must not increment hitCount");
    var withNullHit = new ArrayList<Long>();
    withNullHit.add(null);
    withNullHit.add(500L);
    var mixed = dojo.aggregateDojo(withNullHit, 0, 1.0);
    check(mixed.totalDamage() == 500L && mixed.hitCount() == 1,
        "Null hit entry must be skipped safely");

    checkThrows(IllegalArgumentException.class,
        () -> dojo.issueZeroReloadRestart("   ", System.nanoTime()), "Blank stageId rejected");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.issueZeroReloadRestart(null, System.nanoTime()), "Null stageId rejected");
    var tok = dojo.issueZeroReloadRestart("  Stage_01  ", System.nanoTime() - 10_000L);
    check("Stage_01".equals(tok.stageId()) && tok.resetLatencyMicros() >= 1L,
        "Restart token must strip stageId and compute positive latency");
    System.out.println("[PASS] DojoAndQol anti-salvage normalization, DPS bounds & restart validation");
  }

  private static void verifyTownWeatherEdgeContracts(
      TownWeatherClockService clock,
      long sampleMs,
      TownWeatherClockService.ZoneWeatherBuff townBuff,
      TownWeatherClockService.ZoneWeatherBuff harborBuff,
      TownWeatherClockService.ZoneWeatherBuff citadelBuff) {
    EnumSet<TownWeatherClockService.Weather> negWeathers = EnumSet.noneOf(TownWeatherClockService.Weather.class);
    for (long w = -1L; w >= -100L; w--) {
      var first = clock.weatherForWindow(w);
      var repeat = clock.weatherForWindow(w);
      check(first == repeat, "Negative window weather must be deterministic for window " + w);
      negWeathers.add(first);
    }
    check(negWeathers.size() > 1, "Negative windows must produce varied weather instead of constant SUNNY");
    verifyTownWeatherWindowBounds(clock);

    var portalBuff = clock.queryZoneBuff("portal_room", sampleMs);
    var supportBuff = clock.queryZoneBuff("support_camp", sampleMs);
    var sepOnlyBuff = clock.queryZoneBuff("---", sampleMs);
    var harborCitadelBuff = clock.queryZoneBuff("harbor_citadel", sampleMs);
    check(Double.compare(portalBuff.expBonusRate(), townBuff.expBonusRate()) == 0
        && Double.compare(supportBuff.expBonusRate(), townBuff.expBonusRate()) == 0
        && Double.compare(sepOnlyBuff.expBonusRate(), townBuff.expBonusRate()) == 0,
        "Substrings like portal_room/support_camp and separator-only zones must use 1.00x multiplier");
    check(Double.compare(harborCitadelBuff.expBonusRate(), citadelBuff.expBonusRate()) == 0
        && harborBuff.expBonusRate() > townBuff.expBonusRate(),
        "Token priority must keep citadel (1.20x) over harbor (1.10x)");

    checkThrows(IllegalArgumentException.class,
        () -> clock.dayPhaseAt(Double.NaN), "dayPhaseAt(NaN) must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> clock.dayPhaseAt(Double.POSITIVE_INFINITY), "dayPhaseAt(+Inf) must throw IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> clock.dayPhaseAt(Double.NEGATIVE_INFINITY), "dayPhaseAt(-Inf) must throw IllegalArgumentException");
  }

  private static void verifyTownWeatherWindowBounds(TownWeatherClockService clock) {
    long[] boundaryWindows = {
      Long.MIN_VALUE,
      Long.MIN_VALUE + 5L,
      Long.MIN_VALUE + 16L,
      -1L,
      0L,
      15L,
      16L,
      100_000L,
      Long.MAX_VALUE - 1L,
      Long.MAX_VALUE
    };
    long startNanos = System.nanoTime();
    for (long windowIndex : boundaryWindows) {
      var first = clock.weatherForWindow(windowIndex);
      var repeat = clock.weatherForWindow(windowIndex);
      check(first != null && first == repeat,
          "weatherForWindow(" + windowIndex + ") must return deterministic non-null Weather");
    }
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    check(elapsedMs < 200L,
        "weatherForWindow extreme boundary sweep must complete in milliseconds, took " + elapsedMs + "ms");
  }

  private static String createMiniBuildCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + 0x50313842);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR')");
      st.execute("CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,learn_interval INTEGER,hits INTEGER,power_rate REAL,cooldown REAL)");
      st.execute("INSERT INTO skill VALUES('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute("INSERT INTO usable VALUES('DoubleSlash','s1','WARRIOR')");
      st.execute("CREATE TABLE prerequisite(id TEXT,src TEXT,prior TEXT,rank INTEGER)");
      st.execute("CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute("INSERT INTO item VALUES('Default_Equip_SWORD','WEAPON','SWORD',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','SWORD')");
      st.execute("CREATE TABLE imprint(id TEXT,target_class TEXT,target_skill TEXT)");
      st.execute("CREATE TABLE native_set(id TEXT,src TEXT)");
      st.execute("CREATE TABLE set_member(set_id TEXT,src TEXT,item_id TEXT)");
      st.execute("CREATE TABLE set_threshold(set_id TEXT,src TEXT,pieces INTEGER)");
      st.execute("CREATE TABLE preset(role TEXT,card TEXT)");
      st.execute("INSERT INTO preset VALUES('WARRIOR','" + guideJson("WARRIOR", "Stock Reference") + "')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static String guideJson(String role, String title) {
    return "[1,\"" + role + "\",\"" + title + "\",["
        + "[15,[[\"DoubleSlash\",1]],[\"Default_Equip_SWORD\"],[],[]],"
        + "[50,[[\"DoubleSlash\",2]],[\"Default_Equip_SWORD\"],[],[]],"
        + "[70,[[\"DoubleSlash\",3]],[\"Default_Equip_SWORD\"],[],[]]"
        + "]]";
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
