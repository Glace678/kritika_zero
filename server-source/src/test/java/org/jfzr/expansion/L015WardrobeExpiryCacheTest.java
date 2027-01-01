// 【模块职责】独立回归测试：验证 L015 衣柜到期时间聚合器与缓存失效包装器的全部契约。
// 【上游入口与下游输出】使用独立临时 SQLite 库测试 L015WardrobeExpiryDeadlineProvider 与 L015StatusCacheExpiryGuard。
// 【线程模型与不变量】单进程隔离临时目录，测试后自动清理；覆盖 tab=1/2/3、永久时装、多来源取最小、缺表回退与过期穿透重算。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 org.jfzr.expansion.L015WardrobeExpiryCacheTest，确保所有断言通过且退出码为 0。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l015.L015StatusCacheExpiryGuard;
import org.jfzr.expansion.l015.L015WardrobeExpiryDeadlineProvider;

public final class L015WardrobeExpiryCacheTest {
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
  private static int checks;

  private L015WardrobeExpiryCacheTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l015-wardrobe-expiry-test-");
    try {
      testTimedAvatarTab1AndMerge(work.resolve("tab1-avatar.db"));
      testTimedPetTab3AndVisualTab2Isolation(work.resolve("tab3-pet-tab2-visual.db"));
      testPermanentAndBlankExpireTimes(work.resolve("permanent.db"));
      testMultiSourceMinimumAndCrossCharacterIsolation(work.resolve("multi-source.db"));
      testMissingSchemaFallback(work.resolve("missing-schema.db"));
      testExpiryCacheInvalidationAndRecomputation(work.resolve("cache-invalidation.db"));
      testClockJumpExpiredRecordForcesInvalidation(work.resolve("clock-jump.db"));
      testFutureInjectedClockUnifiedCacheHit(work.resolve("future-clock.db"));
      System.out.println("PASS L015WardrobeExpiryCacheTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testTimedAvatarTab1AndMerge(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      long expectedMs = (System.currentTimeMillis() / 1000L + 60L) * 1000L;
      String expireStr = SQLITE_UTC.format(Instant.ofEpochMilli(expectedMs));

      sql(
          db,
          "INSERT INTO game_character VALUES(101)",
          "INSERT INTO ItemInfo VALUES(1,'TimedAvatar','RARE','','','SET_A','Attack','150.0')",
          "INSERT INTO character_inventory VALUES"
              + "(1001,101,0,-1,1001,0,1,'TimedAvatar',4,1,'RARE',100.0,0,'"
              + expireStr
              + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(101,1,0,1001,1)");

      long earliest = L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, 101L);
      require(earliest < Long.MAX_VALUE, "tab=1 timed avatar expiry must be < Long.MAX_VALUE");
      require(
          Math.abs(earliest - expectedMs) <= 1000L,
          "tab=1 timed avatar expiry within 1000ms of expected: got="
              + earliest
              + " expected="
              + expectedMs);

      long merged = L015StatusCacheExpiryGuard.mergeExpiryEpochMs(db, 101L, Long.MAX_VALUE);
      require(merged == earliest, "mergeExpiryEpochMs with Long.MAX_VALUE returns worn expiry");
    }
  }

  private static void testTimedPetTab3AndVisualTab2Isolation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      long petExpireMs = (System.currentTimeMillis() / 1000L + 90L) * 1000L;
      long visualExpireMs = (System.currentTimeMillis() / 1000L + 30L) * 1000L;
      String petExpireStr = SQLITE_UTC.format(Instant.ofEpochMilli(petExpireMs));
      String visualExpireStr = SQLITE_UTC.format(Instant.ofEpochMilli(visualExpireMs));

      sql(
          db,
          "INSERT INTO game_character VALUES(201),(202)",
          "INSERT INTO ItemInfo VALUES"
              + "(1,'TimedPet','RARE','PET_01','','','CritRate','25.0'),"
              + "(2,'TimedVisual','RARE','','','','Attack','999.0')",
          "INSERT INTO character_inventory VALUES"
              + "(2001,201,0,-1,2001,0,1,'TimedPet',5,1,'RARE',100.0,0,'"
              + petExpireStr
              + "'),"
              + "(2002,202,0,-1,2002,0,2,'TimedVisual',4,1,'RARE',100.0,0,'"
              + visualExpireStr
              + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(201,3,0,2001,1),(202,2,0,2002,1)");

      long petEarliest = L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, 201L);
      require(
          petEarliest < Long.MAX_VALUE && Math.abs(petEarliest - petExpireMs) <= 1000L,
          "tab=3 timed pet returns exact pet expiry ms");

      long visualEarliest = L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, 202L);
      require(
          visualEarliest == Long.MAX_VALUE,
          "tab=2 visual avatar must be isolated and return Long.MAX_VALUE");

      long mergedVisual = L015StatusCacheExpiryGuard.mergeExpiryEpochMs(db, 202L, Long.MAX_VALUE);
      require(
          mergedVisual == Long.MAX_VALUE,
          "mergeExpiryEpochMs for tab=2 only does not shorten cache TTL");
    }
  }

  private static void testPermanentAndBlankExpireTimes(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      sql(
          db,
          "INSERT INTO game_character VALUES(301)",
          "INSERT INTO ItemInfo VALUES"
              + "(1,'PermNull','RARE','','','','Attack','10.0'),"
              + "(2,'PermEmpty','RARE','','','','Attack','20.0'),"
              + "(3,'PermBlank','RARE','','','','Attack','30.0')",
          "INSERT INTO character_inventory VALUES"
              + "(3001,301,0,-1,3001,0,1,'PermNull',4,1,'RARE',100.0,0,NULL),"
              + "(3002,301,0,-1,3002,0,2,'PermEmpty',4,1,'RARE',100.0,0,''),"
              + "(3003,301,0,-1,3003,0,3,'PermBlank',4,1,'RARE',100.0,0,' \t\r\n ')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(301,1,0,3001,1),(301,1,1,3002,1),(301,1,2,3003,1)");

      long earliest = L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, 301L);
      require(earliest == Long.MAX_VALUE, "permanent/blank expire_time yields Long.MAX_VALUE");
    }
  }

  private static void testMultiSourceMinimumAndCrossCharacterIsolation(Path dbPath)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      long nowSec = System.currentTimeMillis() / 1000L;
      long avatarMs = (nowSec + 120L) * 1000L;
      long petMs = (nowSec + 45L) * 1000L;
      long otherCharMs = (nowSec + 10L) * 1000L;
      long unequippedMs = (nowSec + 15L) * 1000L;
      long legacyEarlierMs = (nowSec + 30L) * 1000L;
      long legacyLaterMs = (nowSec + 200L) * 1000L;

      sql(
          db,
          "INSERT INTO game_character VALUES(401),(402)",
          "INSERT INTO character_inventory VALUES"
              + "(4001,401,0,-1,4001,0,1,'Av1',4,1,'RARE',100.0,0,'"
              + SQLITE_UTC.format(Instant.ofEpochMilli(avatarMs))
              + "'),"
              + "(4002,401,0,-1,4002,0,2,'Pet1',5,1,'RARE',100.0,0,'"
              + SQLITE_UTC.format(Instant.ofEpochMilli(petMs))
              + "'),"
              + "(4003,401,0,-1,4003,0,3,'UnequippedAv',4,0,'RARE',100.0,0,'"
              + SQLITE_UTC.format(Instant.ofEpochMilli(unequippedMs))
              + "'),"
              + "(4004,402,0,-1,4004,0,1,'OtherCharAv',4,1,'RARE',100.0,0,'"
              + SQLITE_UTC.format(Instant.ofEpochMilli(otherCharMs))
              + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(401,1,0,4001,1),(401,3,0,4002,1),(401,1,1,4003,1),(402,1,0,4004,1)");

      long wornMin = L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, 401L);
      require(
          Math.abs(wornMin - petMs) <= 1000L,
          "picks earliest across tab=1 and tab=3 while ignoring unequipped and other characters");

      long mergedWithLaterLegacy =
          L015StatusCacheExpiryGuard.mergeExpiryEpochMs(db, 401L, legacyLaterMs);
      require(mergedWithLaterLegacy == wornMin, "worn expiry wins when earlier than legacy");

      long mergedWithEarlierLegacy =
          L015StatusCacheExpiryGuard.mergeExpiryEpochMs(db, 401L, legacyEarlierMs);
      require(
          mergedWithEarlierLegacy == legacyEarlierMs,
          "legacy expiry wins when earlier than worn expiry");
    }
  }

  private static void testMissingSchemaFallback(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      require(
          L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, 501L) == Long.MAX_VALUE,
          "missing tables safely fall back to Long.MAX_VALUE");

      sql(
          db,
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)");
      require(
          L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, 501L) == Long.MAX_VALUE,
          "missing expire_time column safely falls back to Long.MAX_VALUE");
    }
  }

  private static void testExpiryCacheInvalidationAndRecomputation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      long nowMs = System.currentTimeMillis();
      long expireMs = (nowMs / 1000L + 60L) * 1000L;
      String expireStr = SQLITE_UTC.format(Instant.ofEpochMilli(expireMs));

      sql(
          db,
          "INSERT INTO game_character VALUES(601)",
          "INSERT INTO ItemInfo VALUES"
              + "(1,'TimedHead','RARE','','','','Attack','300.0'),"
              + "(2,'PermUpper','RARE','','','','Attack','50.0')",
          "INSERT INTO character_inventory VALUES"
              + "(6001,601,0,-1,6001,0,1,'TimedHead',4,1,'RARE',100.0,0,'"
              + expireStr
              + "'),"
              + "(6002,601,0,-1,6002,0,2,'PermUpper',4,1,'RARE',100.0,0,NULL)",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(601,1,1,6001,1),(601,1,4,6002,1)");

      AtomicLong clock = new AtomicLong(nowMs);
      var guard = new L015StatusCacheExpiryGuard(db, clock::get);

      var first = guard.computeWardrobeBreakdown(601L, "rev-1", Long.MAX_VALUE);
      require(
          Double.compare(first.totalBonuses().get("Attack"), 350.0) == 0,
          "before expiry: timed + permanent Attack = 350.0");
      require(guard.recomputations() == 1 && guard.cacheHits() == 0, "initial load recomputes");
      require(
          Math.abs(guard.cachedExpiresAtEpochMs(601L) - expireMs) <= 1000L,
          "cached expiry anchored to timed avatar expire_time");

      // Still before expiry => cache hit
      clock.set(expireMs - 5000L);
      var second = guard.computeWardrobeBreakdown(601L, "rev-1", Long.MAX_VALUE);
      require(
          Double.compare(second.totalBonuses().get("Attack"), 350.0) == 0,
          "before expiry: cache hit preserves 350.0");
      require(guard.recomputations() == 1 && guard.cacheHits() == 1, "cache hit before expiry");

      // Advance time past expiry and expire the row in SQLite (simulating wall-clock expiry)
      sql(db, "UPDATE character_inventory SET expire_time='2020-01-01 00:00:00' WHERE id=6001");
      clock.set(expireMs + 1000L);
      var third = guard.computeWardrobeBreakdown(601L, "rev-1", Long.MAX_VALUE);
      require(
          Double.compare(third.totalBonuses().get("Attack"), 50.0) == 0,
          "after expiry: cache invalidates and recomputed panel excludes expired avatar (50.0)");
      require(guard.recomputations() == 2, "recomputation triggered after expiry");
      require(
          guard.cachedExpiresAtEpochMs(601L) == Long.MAX_VALUE,
          "after expired item excluded, remaining permanent item caches with Long.MAX_VALUE");

      // Subsequent call hits cache cleanly (no thrashing)
      var fourth = guard.computeWardrobeBreakdown(601L, "rev-1", Long.MAX_VALUE);
      require(
          Double.compare(fourth.totalBonuses().get("Attack"), 50.0) == 0
              && guard.recomputations() == 2
              && guard.cacheHits() == 2,
          "post-expiry steady state hits cache without thrashing");
    }
  }

  private static void testClockJumpExpiredRecordForcesInvalidation(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      long nowMs = System.currentTimeMillis();
      long futureMs = (nowMs / 1000L + 300L) * 1000L;
      String futureStr = SQLITE_UTC.format(Instant.ofEpochMilli(futureMs));

      sql(
          db,
          "INSERT INTO game_character VALUES(701)",
          "INSERT INTO ItemInfo VALUES(1,'ClockJumpPet','RARE','PET_01','','','CritRate','40.0')",
          "INSERT INTO character_inventory VALUES"
              + "(7001,701,0,-1,7001,0,1,'ClockJumpPet',5,1,'RARE',100.0,0,'"
              + futureStr
              + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(701,3,0,7001,1)");

      AtomicLong clock = new AtomicLong(nowMs);
      var guard = new L015StatusCacheExpiryGuard(db, clock::get);

      var before = guard.computeWardrobeBreakdown(701L, "rev-1", Long.MAX_VALUE);
      require(
          Double.compare(before.totalBonuses().get("CritRate"), 40.0) == 0,
          "before clock jump: pet CritRate = 40.0");

      // Simulate DB expiry (e.g. clock jump / boundary) while Java clock has not reached futureMs
      sql(db, "UPDATE character_inventory SET expire_time='2020-01-01 00:00:00' WHERE id=7001");
      long clamped =
          L015StatusCacheExpiryGuard.mergeExpiryEpochMs(
              db, 701L, Long.MAX_VALUE, Set.of(7001L), nowMs);
      require(
          clamped <= nowMs,
          "mergeExpiryEpochMs clamps to <= nowMs when cached timed instance is already expired");

      var after = guard.computeWardrobeBreakdown(701L, "rev-2", Long.MAX_VALUE);
      require(
          after.totalBonuses().isEmpty() && guard.recomputations() == 2,
          "guard recomputes empty bonuses when cacheKey revision changes after DB mutation");
    }
  }

  private static void testFutureInjectedClockUnifiedCacheHit(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      long wallNowMs = System.currentTimeMillis();
      long pastRelativeToInjectedMs = (wallNowMs / 1000L + 60L) * 1000L;
      long futureClockMs = (wallNowMs / 1000L + 3600L) * 1000L;
      long futureItemExpireMs = futureClockMs + 120_000L;

      sql(
          db,
          "INSERT INTO game_character VALUES(801),(802)",
          "INSERT INTO character_inventory VALUES"
              + "(8001,801,0,-1,8001,0,1,'SoonExpiredAv',4,1,'RARE',100.0,0,'"
              + SQLITE_UTC.format(Instant.ofEpochMilli(pastRelativeToInjectedMs))
              + "'),"
              + "(8002,802,0,-1,8002,0,2,'FutureClockAv',4,1,'RARE',100.0,0,'"
              + SQLITE_UTC.format(Instant.ofEpochMilli(futureItemExpireMs))
              + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(801,1,0,8001,1),(802,1,0,8002,1)");

      AtomicLong clock = new AtomicLong(futureClockMs);
      var guard = new L015StatusCacheExpiryGuard(db, clock::get);

      // Item 8001 is unexpired in SQLite wall-clock, but already expired under injected futureClockMs.
      String first801 = guard.computeGuarded(801L, "rev-1", Long.MAX_VALUE, () -> "panel-801");
      String second801 = guard.computeGuarded(801L, "rev-1", Long.MAX_VALUE, () -> "panel-801-new");
      require("panel-801".equals(first801) && "panel-801".equals(second801), "cached value reused");
      require(
          guard.cacheHits() == 1 && guard.recomputations() == 1,
          "injected future clock hits cache once and recomputes once for identical cacheKey");

      // Item 8002 expires at futureClockMs + 120s: hits before expiry and recomputes after expiry.
      String first802 = guard.computeGuarded(802L, "rev-1", Long.MAX_VALUE, () -> "panel-802-v1");
      String second802 = guard.computeGuarded(802L, "rev-1", Long.MAX_VALUE, () -> "panel-802-v2");
      require("panel-802-v1".equals(first802) && "panel-802-v1".equals(second802), "802 cache hit");
      require(
          guard.cacheHits() == 2 && guard.recomputations() == 2,
          "future item hits cache once under injected future clock");
      require(
          Math.abs(guard.cachedExpiresAtEpochMs(802L) - futureItemExpireMs) <= 1000L,
          "cached expiry matches futureItemExpireMs");

      clock.set(futureItemExpireMs + 1000L);
      String third802 = guard.computeGuarded(802L, "rev-1", Long.MAX_VALUE, () -> "panel-802-v3");
      require("panel-802-v3".equals(third802), "recomputes once injected clock passes expiry");
      require(
          guard.cacheHits() == 2 && guard.recomputations() == 3,
          "post-expiry call increments recomputations without false hit");
    }
  }

  private static void seedSchema(Database db) throws Exception {
    sql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,"
            + "EquipInfo_PetInfoId TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipmentSetInfoId TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0,expire_time TEXT)",
        "CREATE TABLE p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "instance INTEGER NOT NULL UNIQUE,visible INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL,visible INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot))");
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open();
        var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.executeUpdate(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }
}
