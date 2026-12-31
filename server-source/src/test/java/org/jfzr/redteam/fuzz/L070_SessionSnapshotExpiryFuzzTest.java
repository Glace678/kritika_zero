/* 【模块职责】独立实弹测试 L070_SessionSnapshotExpiryGuard 的正向快照复用、时钟快进过期刷新、防二次无限期缓存与边界兼容。
 * 【上游入口与下游输出】独立 main 入口配合临时 SQLite 库验证 L070_SessionSnapshotExpiryGuard、EquipmentDao 与 PlayerStatusCalculator。
 * 【线程模型与不变量】单线程隔离临时库，结束后自动清理全部临时文件，不依赖外部测试框架或真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并执行本类，全部用例 PASS 且退出码 0 方可交付。
 */

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.WornOptionAudit;
import org.jfzr.redteam.guards.L070_SessionSnapshotExpiryGuard;

public final class L070_SessionSnapshotExpiryFuzzTest {
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

  private L070_SessionSnapshotExpiryFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceRoot = resolveResourceRoot(args.length > 0 ? args[0] : null);
    Path tempDir = Files.createTempDirectory("l070-session-snapshot-expiry-");
    try {
      verifyPositiveReuseWithinValidity(tempDir, resourceRoot);
      verifyClockFastForwardAndSecondaryCachePrevention(tempDir, resourceRoot);
      verifyFastScreenResolveIfDue(tempDir, resourceRoot);
      verifyBoundaryAndFallbackCases(tempDir, resourceRoot);
      System.out.println("ALL L070_SessionSnapshotExpiryFuzzTest CASES PASSED");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyPositiveReuseWithinValidity(Path tempDir, Path resourceRoot)
      throws Exception {
    Path dbPath = tempDir.resolve("positive-reuse.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);
      attachDummyCatalog(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

      Map<String, Double> baseline = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L)).values();
      double baseAtk = baseline.getOrDefault("AttackPower", 0.0);
      double baseMaxHp = baseline.getOrDefault("MaxHp", 0.0);
      double baseMaxMp = baseline.getOrDefault("MaxMp", 0.0);

      Instant now = Instant.now();
      Instant futureExpire = now.plusSeconds(120L);
      String futureStr = SQLITE_UTC.format(futureExpire);
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(101,1,4,-1,0,2001,0,'TIMED_SWORD',201,'RARE',100.0,1,1,0,'" + futureStr + "'),"
              + "(102,1,4,-1,0,2002,0,'PERM_HELM',202,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES"
              + "(1,'MAIN_WEAPON',201,101,'test'),"
              + "(1,'HEAD',202,102,'test')",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");

      EquipmentSnapshot snap = eqDao.snapshot(1L);
      check(snap.items().size() == 2, "positive: expected 2 equipped items");
      Clock activeClock = Clock.fixed(now, ZoneOffset.UTC);

      check(
          L070_SessionSnapshotExpiryGuard.expiredInstanceIds(db, snap, activeClock).isEmpty(),
          "positive: active items must not be marked expired");
      check(
          !L070_SessionSnapshotExpiryGuard.isSnapshotStaleForExpiry(db, snap, activeClock),
          "positive: active snapshot must not be stale");
      EquipmentSnapshot resolved =
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshot(db, eqDao, snap, activeClock);
      check(resolved == snap, "positive: valid snapshot must return identical reference");
      check(
          !L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 101L, activeClock),
          "positive: active timed weapon must pass audit target check");
      check(
          !L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 102L, activeClock),
          "positive: permanent armor must pass audit target check");

      Map<String, Double> activeStats = calc.calculate("DEFAULT", 30, resolved).values();
      check(
          activeStats.getOrDefault("AttackPower", 0.0) > baseAtk + 50.0,
          "positive: timed weapon AttackPower bonus must be preserved");
      check(
          activeStats.getOrDefault("MaxHp", 0.0) > baseMaxHp + 100.0,
          "positive: MaxHp bonus must be preserved");
      check(
          activeStats.getOrDefault("MaxMp", 0.0) > baseMaxMp + 50.0,
          "positive: MaxMp bonus must be preserved");
    }
    System.out.println("PASS: positive reuse within validity preserves reference and stats");
  }

  private static void verifyClockFastForwardAndSecondaryCachePrevention(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("redteam-clock-fastforward.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);
      attachDummyCatalog(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

      Instant weaponExpire = Instant.now().plusSeconds(2L);
      String expireStr = SQLITE_UTC.format(weaponExpire);
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(201,1,4,-1,0,3001,0,'TIMED_SWORD',201,'RARE',100.0,1,1,0,'" + expireStr + "'),"
              + "(202,1,4,-1,0,3002,0,'PERM_HELM',202,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES"
              + "(1,'MAIN_WEAPON',201,201,'test'),"
              + "(1,'HEAD',202,202,'test')",
          "INSERT INTO equipment_instance_status VALUES"
              + "(201,'STATUS','AttackPower',180.0,'test')",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");

      EquipmentSnapshot staleSessionSnapshot = eqDao.snapshot(1L);
      check(staleSessionSnapshot.items().size() == 2, "redteam: initial snapshot must have 2 items");
      PlayerStatusCalculator.Result beforeResult =
          calc.calculate("DEFAULT", 30, staleSessionSnapshot);
      Map<String, Double> beforeStats = beforeResult.values();
      double atkBefore = beforeStats.getOrDefault("AttackPower", 0.0);
      double hpBefore = beforeStats.getOrDefault("MaxHp", 0.0);

      // Advance wall clock past weapon expiry with zero DB writes to simulate online session drift.
      Thread.sleep(2500L);

      // Confirm vulnerability without guard: stale snapshot re-enters cache with Long.MAX_VALUE
      // and WornOptionAudit silently accepts expired weapon 201 without anomalies.
      PlayerStatusCalculator.Result unguardedResult =
          calc.calculate("DEFAULT", 30, staleSessionSnapshot);
      Map<String, Double> unguardedStats = unguardedResult.values();
      check(
          Math.abs(unguardedStats.getOrDefault("AttackPower", 0.0) - atkBefore) < 1e-6,
          "redteam baseline: unguarded stale snapshot still retains expired weapon AttackPower");
      long unguardedCacheExpiry = readCachedExpiryEpochMs(calc, 1L);
      check(
          unguardedCacheExpiry == Long.MAX_VALUE,
          "redteam baseline: unguarded stale recalculation triggers Long.MAX_VALUE secondary cache");
      WornOptionAudit.AuditReport unguardedAudit =
          WornOptionAudit.audit(db, staleSessionSnapshot, unguardedResult);
      check(
          !unguardedAudit.hasAnomalies()
              && unguardedAudit.entries().stream().anyMatch(e -> e.instanceId() == 201L),
          "redteam baseline: unguarded WornOptionAudit must reproduce silent OK on expired weapon 201");

      // Apply L070 guard with injected clock fast-forwarded to expire_time + 1000ms.
      Clock fastForwardClock = Clock.fixed(weaponExpire.plusMillis(1000L), ZoneOffset.UTC);
      Set<Long> expiredIds =
          L070_SessionSnapshotExpiryGuard.expiredInstanceIds(
              db, staleSessionSnapshot, fastForwardClock);
      check(
          expiredIds.equals(Set.of(201L)),
          "redteam guard: only expired weapon 201 must be flagged, got " + expiredIds);
      check(
          L070_SessionSnapshotExpiryGuard.isSnapshotStaleForExpiry(
              db, staleSessionSnapshot, fastForwardClock),
          "redteam guard: stale snapshot must be detected after expire_time + 1000ms");
      check(
          L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 201L, fastForwardClock),
          "redteam guard: WornOptionAudit target 201 must be flagged expired");
      check(
          !L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 202L, fastForwardClock),
          "redteam guard: permanent armor 202 must remain valid in audit");

      EquipmentSnapshot freshSnapshot =
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshot(
              db, eqDao, staleSessionSnapshot, fastForwardClock);
      check(freshSnapshot != staleSessionSnapshot, "redteam guard: must return refreshed snapshot");
      check(
          freshSnapshot.items().size() == 1 && freshSnapshot.items().get(0).inventoryId() == 202L,
          "redteam guard: refreshed snapshot must strip 201 and retain permanent armor 202");

      Map<String, Double> guardedStats = calc.calculate("DEFAULT", 30, freshSnapshot).values();
      double atkAfter = guardedStats.getOrDefault("AttackPower", 0.0);
      double hpAfter = guardedStats.getOrDefault("MaxHp", 0.0);
      check(
          atkAfter < atkBefore - 50.0,
          "redteam guard: expired weapon AttackPower must drop after refresh");
      check(
          Math.abs(hpAfter - hpBefore) < 1e-6,
          "redteam guard: permanent armor MaxHp must remain intact after refresh");

      // Confirm cached calculator entry no longer holds the stale weapon AttackPower.
      double cachedAtk = readCachedAttackPower(calc, 1L);
      check(
          Math.abs(cachedAtk - atkAfter) < 1e-6,
          "redteam guard: calculator cache must store clean post-expiry stats, not stale weapon");
    }
    System.out.println(
        "PASS: clock fast-forward refresh strips expired weapon, blocks Long.MAX_VALUE stale cache, and flags audit");
  }

  private static void verifyFastScreenResolveIfDue(Path tempDir, Path resourceRoot)
      throws Exception {
    Path dbPath = tempDir.resolve("fast-screen-resolve.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);
      attachDummyCatalog(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());

      // 1. All-permanent snapshot returns Long.MAX_VALUE and skips DB on resolveFreshSnapshotIfDue.
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(601,1,4,-1,0,6001,0,'PERM_HELM',202,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES(1,'HEAD',202,601,'test')");
      EquipmentSnapshot permSnap = eqDao.snapshot(1L);
      Clock baseClock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
      long permEarliest =
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(db, permSnap, baseClock);
      check(
          permEarliest == Long.MAX_VALUE,
          "fast-screen: all-permanent snapshot must yield Long.MAX_VALUE, got " + permEarliest);
      // Passing null db and null dao proves zero DB/DAO access before expiry.
      EquipmentSnapshot permResolved =
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshotIfDue(
              null, null, permSnap, permEarliest, baseClock);
      check(
          permResolved == permSnap,
          "fast-screen: all-permanent resolveFreshSnapshotIfDue must reuse reference without DB");

      // 2. Mixed timed + permanent snapshot: zero DB access before expiry, immediate refresh at expiry.
      Instant timedExpire = Instant.now().plusSeconds(2L).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
      if (!timedExpire.isAfter(Instant.now().plusMillis(500L))) {
        timedExpire = timedExpire.plusSeconds(2L);
      }
      String timedExpireStr = SQLITE_UTC.format(timedExpire);
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(602,1,4,-1,0,6002,0,'TIMED_SWORD',201,'RARE',100.0,1,1,0,'" + timedExpireStr + "')",
          "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',201,602,'test')",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");
      EquipmentSnapshot mixedSnap = eqDao.snapshot(1L);
      check(mixedSnap.items().size() == 2, "fast-screen: mixed snapshot must contain 2 items");

      Clock beforeExpiryClock = Clock.fixed(timedExpire.minusMillis(1L), ZoneOffset.UTC);
      long earliestMs =
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(
              db, mixedSnap, beforeExpiryClock);
      check(
          earliestMs == timedExpire.toEpochMilli(),
          "fast-screen: earliestSnapshotExpiryMs must equal timed weapon expiry "
              + timedExpire.toEpochMilli()
              + ", got "
              + earliestMs);

      // 1ms before expiry: fast-screen must skip DB and preserve exact reference.
      EquipmentSnapshot fastHit =
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshotIfDue(
              null, null, mixedSnap, earliestMs, beforeExpiryClock);
      check(
          fastHit == mixedSnap,
          "fast-screen: 1ms before expiry must skip DB and return identical reference");

      // Wait until real SQLite 'now' passes timedExpire so EquipmentDao.snapshot strips 602.
      long sleepMs = Math.max(0L, timedExpire.toEpochMilli() - System.currentTimeMillis() + 1200L);
      if (sleepMs > 0L) {
        Thread.sleep(sleepMs);
      }

      // Exact boundary (nowMs == earliestMs): must fall through fast-screen and refresh from DB.
      Clock exactExpiryClock = Clock.fixed(timedExpire, ZoneOffset.UTC);
      EquipmentSnapshot refreshedAtBoundary =
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshotIfDue(
              db, eqDao, mixedSnap, earliestMs, exactExpiryClock);
      check(
          refreshedAtBoundary != mixedSnap,
          "fast-screen: at exact expiry boundary must trigger DB refresh");
      check(
          refreshedAtBoundary.items().size() == 1
              && refreshedAtBoundary.items().get(0).inventoryId() == 601L,
          "fast-screen: refreshed snapshot must strip expired 602 and keep permanent 601");
    }
    System.out.println(
        "PASS: earliestSnapshotExpiryMs and resolveFreshSnapshotIfDue fast-screen hit/miss verified");
  }

  private static void verifyBoundaryAndFallbackCases(Path tempDir, Path resourceRoot)
      throws Exception {
    Path dbPath = tempDir.resolve("boundary-cases.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);
      attachDummyCatalog(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      Instant baseTime = Instant.parse("2026-12-30T12:00:00Z");
      Clock exactClock = Clock.fixed(baseTime, ZoneOffset.UTC);

      // 1. Null and empty snapshots.
      check(
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshot(db, eqDao, null, exactClock) == null,
          "boundary: null snapshot must return null");
      check(
          !L070_SessionSnapshotExpiryGuard.isSnapshotStaleForExpiry(db, null, exactClock),
          "boundary: null snapshot must not be stale");
      EquipmentSnapshot emptySnap = eqDao.snapshot(1L);
      check(emptySnap.items().isEmpty(), "boundary: character 1 starts with empty snapshot");
      check(
          !L070_SessionSnapshotExpiryGuard.isSnapshotStaleForExpiry(db, emptySnap, exactClock),
          "boundary: empty snapshot must not be stale");
      check(
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshot(db, eqDao, emptySnap, exactClock)
              == emptySnap,
          "boundary: empty snapshot must return same reference");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(db, null, exactClock)
              == Long.MAX_VALUE,
          "boundary: null snapshot earliest expiry must be Long.MAX_VALUE");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(db, emptySnap, exactClock)
              == Long.MAX_VALUE,
          "boundary: empty snapshot earliest expiry must be Long.MAX_VALUE");
      check(
          L070_SessionSnapshotExpiryGuard.resolveFreshSnapshotIfDue(
                  db, eqDao, null, 0L, exactClock)
              == null,
          "boundary: resolveFreshSnapshotIfDue on null snapshot must return null");

      // 2. Mixed valid, exact-boundary expired, unequipped (equipped=0), and malformed expire_time.
      String exactStr = SQLITE_UTC.format(baseTime);
      String futureStr = SQLITE_UTC.format(baseTime.plusSeconds(300L));
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(301,1,4,-1,0,4001,0,'TIMED_SWORD',201,'RARE',100.0,1,1,0,'" + exactStr + "'),"
              + "(302,1,4,-1,0,4002,0,'PERM_HELM',202,'RARE',100.0,1,1,0,''),"
              + "(303,1,4,-1,0,4003,0,'TIMED_RING',203,'RARE',100.0,1,0,0,'" + futureStr + "'),"
              + "(304,1,4,-1,0,4004,0,'BAD_EAR',204,'RARE',100.0,1,1,0,'MALFORMED_DATE_VALUE')");

      EquipmentSnapshot mixedSnap =
          new EquipmentSnapshot(
              1L,
              List.of(
                  syntheticItem("MAIN_WEAPON", 201L, 301L, "TIMED_SWORD"),
                  syntheticItem("HEAD", 202L, 302L, "PERM_HELM"),
                  syntheticItem("FINGER", 203L, 303L, "TIMED_RING"),
                  syntheticItem("EAR", 204L, 304L, "BAD_EAR")),
              "mixed-rev");

      Set<Long> expiredAtExact =
          L070_SessionSnapshotExpiryGuard.expiredInstanceIds(db, mixedSnap, exactClock);
      check(
          expiredAtExact.equals(Set.of(301L, 303L, 304L)),
          "boundary: exact-time 301, unequipped 303, malformed 304 must be flagged; empty '' 302 valid, got "
              + expiredAtExact);

      Clock beforeExactClock = Clock.fixed(baseTime.minusMillis(1L), ZoneOffset.UTC);
      Set<Long> expiredBeforeExact =
          L070_SessionSnapshotExpiryGuard.expiredInstanceIds(db, mixedSnap, beforeExactClock);
      check(
          expiredBeforeExact.equals(Set.of(303L, 304L)),
          "boundary: 1ms before expire_time, 301 must still be valid, got " + expiredBeforeExact);
      check(
          L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 303L, beforeExactClock),
          "boundary: unequipped equipped=0 instance must fail audit target check");
      check(
          L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 304L, beforeExactClock),
          "boundary: malformed expire_time must fail-closed in audit without throwing");
      check(
          !L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 302L, exactClock),
          "boundary: empty string expire_time must be treated as permanent");
      check(
          L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 301L, exactClock),
          "boundary: exact expire_time == now must fail audit target check");
      check(
          !L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 301L, beforeExactClock),
          "boundary: future expire_time (now < expire) must pass audit target check");
      check(
          L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(db, 1L, 999999L, exactClock),
          "boundary: deleted/non-existent instance must fail audit target check");

      // Malformed expire_time, unequipped, and deleted instances must fail-closed to nowMs.
      long nowMs = baseTime.toEpochMilli();
      EquipmentSnapshot malformedOnly =
          new EquipmentSnapshot(
              1L, List.of(syntheticItem("EAR", 204L, 304L, "BAD_EAR")), "malformed-only");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(db, malformedOnly, exactClock)
              == nowMs,
          "boundary: malformed expire_time must fail-closed earliestSnapshotExpiryMs to nowMs");
      EquipmentSnapshot unequippedOnly =
          new EquipmentSnapshot(
              1L, List.of(syntheticItem("FINGER", 203L, 303L, "TIMED_RING")), "unequipped-only");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(db, unequippedOnly, exactClock)
              == nowMs,
          "boundary: equipped=0 must fail-closed earliestSnapshotExpiryMs to nowMs");
      EquipmentSnapshot deletedOnly =
          new EquipmentSnapshot(
              1L, List.of(syntheticItem("MAIN_WEAPON", 201L, 999999L, "DELETED")), "deleted-only");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(db, deletedOnly, exactClock)
              == nowMs,
          "boundary: deleted instance must fail-closed earliestSnapshotExpiryMs to nowMs");
      check(
          L070_SessionSnapshotExpiryGuard.expiredInstanceIds(db, deletedOnly, exactClock)
              .equals(Set.of(999999L)),
          "boundary: deleted instance must be reported in expiredInstanceIds");
    }

    // 3. Minimal DB missing expire_time column (compatibility fallback).
    Path minimalDbPath = tempDir.resolve("minimal-no-expire-col.db");
    try (Database minDb = openSoloDb(minimalDbPath)) {
      exec(
          minDb,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER)",
          "INSERT INTO character_inventory VALUES(501,1,1),(502,1,0)");
      EquipmentSnapshot validMinSnap =
          new EquipmentSnapshot(
              1L, List.of(syntheticItem("MAIN_WEAPON", 201L, 501L, "TIMED_SWORD")), "min-ok");
      EquipmentSnapshot unequippedMinSnap =
          new EquipmentSnapshot(
              1L, List.of(syntheticItem("HEAD", 202L, 502L, "PERM_HELM")), "min-unequipped");
      Clock clock = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC);
      check(
          !L070_SessionSnapshotExpiryGuard.isSnapshotStaleForExpiry(minDb, validMinSnap, clock),
          "boundary: missing expire_time column must safely treat equipped=1 as non-expired");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(minDb, validMinSnap, clock)
              == Long.MAX_VALUE,
          "boundary: missing expire_time column must return Long.MAX_VALUE for equipped=1");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(minDb, unequippedMinSnap, clock)
              == clock.millis(),
          "boundary: missing expire_time column must still return nowMs for equipped=0");
      check(
          !L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(minDb, 1L, 501L, clock),
          "boundary: missing expire_time column must safely pass audit for equipped=1");
      check(
          L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(minDb, 1L, 502L, clock),
          "boundary: missing expire_time column must still catch equipped=0");
    }

    // 4. Empty DB missing character_inventory table entirely (compatibility fallback).
    Path emptyDbPath = tempDir.resolve("missing-inventory-table.db");
    try (Database emptyDb = openSoloDb(emptyDbPath)) {
      EquipmentSnapshot anySnap =
          new EquipmentSnapshot(
              1L, List.of(syntheticItem("MAIN_WEAPON", 201L, 701L, "TIMED_SWORD")), "no-table");
      Clock clock = Clock.systemUTC();
      check(
          !L070_SessionSnapshotExpiryGuard.isSnapshotStaleForExpiry(emptyDb, anySnap, clock),
          "boundary: missing character_inventory table must safely return non-stale");
      check(
          L070_SessionSnapshotExpiryGuard.earliestSnapshotExpiryMs(emptyDb, anySnap, clock)
              == Long.MAX_VALUE,
          "boundary: missing character_inventory table must safely return Long.MAX_VALUE");
      check(
          !L070_SessionSnapshotExpiryGuard.hasExpiredAuditTarget(emptyDb, 1L, 701L, clock),
          "boundary: missing character_inventory table must safely return false in audit");
    }
    System.out.println(
        "PASS: boundary, unequipped, deleted, malformed timestamp, and missing-column/table cases");
  }

  private static EquipmentSnapshot.Item syntheticItem(
      String slot, long equipId, long inventoryId, String defId) {
    return new EquipmentSnapshot.Item(
        slot,
        equipId,
        inventoryId,
        defId,
        null,
        defId.hashCode(),
        inventoryId,
        30,
        "RARE",
        100.0F,
        1,
        Map.of(),
        Map.of(),
        100.0F,
        0,
        Map.of());
  }

  @SuppressWarnings("unchecked")
  private static long readCachedExpiryEpochMs(PlayerStatusCalculator calc, long characterId)
      throws Exception {
    Field cachedField = PlayerStatusCalculator.class.getDeclaredField("cached");
    cachedField.setAccessible(true);
    Map<Long, Object> map = (Map<Long, Object>) cachedField.get(calc);
    Object entry = map.get(characterId);
    check(entry != null, "expected cached PlayerStatusCalculator entry for character " + characterId);
    var accessor = entry.getClass().getDeclaredMethod("expiresAtEpochMs");
    accessor.setAccessible(true);
    return (Long) accessor.invoke(entry);
  }

  @SuppressWarnings("unchecked")
  private static double readCachedAttackPower(PlayerStatusCalculator calc, long characterId)
      throws Exception {
    Field cachedField = PlayerStatusCalculator.class.getDeclaredField("cached");
    cachedField.setAccessible(true);
    Map<Long, Object> map = (Map<Long, Object>) cachedField.get(calc);
    Object entry = map.get(characterId);
    check(entry != null, "expected cached PlayerStatusCalculator entry for character " + characterId);
    var accessor = entry.getClass().getDeclaredMethod("result");
    accessor.setAccessible(true);
    PlayerStatusCalculator.Result result = (PlayerStatusCalculator.Result) accessor.invoke(entry);
    return result.values().getOrDefault("AttackPower", 0.0);
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  @SuppressWarnings("unchecked")
  private static void attachDummyCatalog(Database db) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Class<?> catalogClass = Class.forName("org.jfzr.feature.AppearanceCatalog");
    var ctor = catalogClass.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    Object[] args = new Object[ctor.getParameterCount()];
    Class<?>[] types = ctor.getParameterTypes();
    for (int i = 0; i < types.length; i++) {
      args[i] = defaultArgForType(types[i]);
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static Object defaultArgForType(Class<?> type) {
    if (type == int.class) {
      return 0;
    }
    if (type == String.class) {
      return "";
    }
    if (type == List.class) {
      return List.of();
    }
    if (type == Set.class) {
      return Set.of();
    }
    if (type == Map.class) {
      return Map.of();
    }
    return null;
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
            + "level INTEGER,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
        "CREATE TABLE vip_effect_status(vip_step TEXT,step_level INTEGER,status_key TEXT,status_value REAL)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER,membership_expire TEXT)",
        "CREATE TABLE vip_level_rule(level INTEGER PRIMARY KEY,min_point INTEGER,tier TEXT,sub INTEGER)",
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL)",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,"
            + "visible INTEGER DEFAULT 1,pet TEXT DEFAULT '')",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,"
            + "visible INTEGER,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT,tab_index INTEGER,"
            + "slot_index INTEGER,inventory_tab TEXT,enabled INTEGER,required_unlock TEXT)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,"
            + "PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,"
            + "grade TEXT,attack_power REAL,src_file TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,"
            + "EquipInfo_PetInfoId TEXT DEFAULT '',EquipInfo_EquipmentSetInfoId TEXT DEFAULT '')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,tab INTEGER,"
            + "slot_index INTEGER,slot_key INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,"
            + "equipped INTEGER,enhance_level INTEGER,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL)",
        "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id,title_id))",
        "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value REAL)",
        "INSERT INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Float',''),"
            + "(2,'MaxHp','Float',''),"
            + "(3,'MaxMp','Float',''),"
            + "(4,'CriticalRating','Float',''),"
            + "(5,'Defense','Float','')",
        "INSERT INTO ClassInfo VALUES(1,1,'SWORD|HELM|RING_CAT')",
        "INSERT INTO equipment_slot_map VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL),"
            + "('HEAD','BASIC',0,1,'EQUIPMENT_TAB',1,NULL),"
            + "('FINGER','BASIC',0,8,'EQUIPMENT_TAB',1,NULL),"
            + "('EAR','BASIC',0,7,'EQUIPMENT_TAB',1,NULL)",
        "INSERT INTO game_character VALUES(1,100,1,30,NULL)",
        "INSERT INTO p3_status_revision VALUES(1,1)");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void seedCatalogItems(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO item_detail VALUES"
            + "(201,'TIMED_SWORD',30,'RARE',180.0,NULL),"
            + "(202,'PERM_HELM',30,'RARE',NULL,NULL),"
            + "(203,'TIMED_RING',30,'RARE',NULL,NULL),"
            + "(204,'BAD_EAR',30,'RARE',NULL,NULL)",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,"
            + "EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipCategory,"
            + "EquipInfo_LimitLevel) VALUES"
            + "(201,'TIMED_SWORD',NULL,'AttackPower','180.0',NULL,100.0,'SWORD','(1,70)'),"
            + "(202,'PERM_HELM',NULL,'MaxHp|MaxMp','320.0|140.0',NULL,100.0,'HELM','(1,70)'),"
            + "(203,'TIMED_RING',NULL,'CriticalRating','35.0',NULL,100.0,'RING_CAT','(1,70)'),"
            + "(204,'BAD_EAR',NULL,'CriticalRating','25.0',NULL,100.0,'RING_CAT','(1,70)')");
  }

  private static Path resolveResourceRoot(String cliRoot) {
    List<Path> candidates =
        List.of(
            cliRoot == null ? Path.of("") : Path.of(cliRoot),
            Path.of(System.getenv().getOrDefault("JFZR_RESOURCE_ROOT", "")),
            Path.of("resource-minimal"),
            Path.of("../resource-minimal"));
    for (Path candidate : candidates) {
      if (!candidate.toString().isEmpty()
          && Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    throw new IllegalStateException("Cannot locate resource-minimal/Common/Script/Formula");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
