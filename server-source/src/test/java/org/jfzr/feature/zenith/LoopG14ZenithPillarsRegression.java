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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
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
    }
    System.out.println("[PASS] Buildcraft & Coach archetype activation and diagnosis");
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
      check(p4.items().isEmpty() && !p4.hasNext(), "Overflow page must return empty list");
      checkThrows(IllegalArgumentException.class, () -> svc.listPage("WARRIOR", 0, 2), "page=0 rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.listPage("WARRIOR", 1, 0), "pageSize=0 rejected");
      checkThrows(IllegalArgumentException.class, () -> svc.listPage("WARRIOR", 1, 51), "pageSize>50 rejected");
      check(!id1.equals(id2), "Distinct guides have distinct IDs");
    }

    // Reopen shelf to verify persistence of reactions
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var reopened = new CommunityBuildGuideService(catalog, shelfPath)) {
      var summary = reopened.reactionSummary("WARRIOR", id1, 1001L);
      check(summary.likeCount() == 2 && summary.favoriteCount() == 1
          && summary.likedByActor() && summary.favoritedByActor(),
          "Deduplicated likes/favorites must persist across reopen");
    }
    System.out.println("[PASS] CommunityBuildGuide like/favorite dedup & pagination boundaries");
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
    System.out.println("[PASS] ExplorationEffectCatalog unlock progress persistence");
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

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    TownSkyAlmanac.writeUtcDate(LocalDate.of(2027, 1, 1), 1, new PrintStream(baos, true, StandardCharsets.UTF_8));
    String[] lines = baos.toString(StandardCharsets.UTF_8).strip().split("\\R");
    check(lines.length == 97 && "P18_TOWN_ALMANAC_V1".equals(lines[0]),
        "Almanac UTC export must produce header + 96 rows");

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
