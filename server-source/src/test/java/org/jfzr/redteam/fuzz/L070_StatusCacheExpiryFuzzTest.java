// 【职责】实弹红队渗透与正向回归测试：校验 L070_StatusCacheExpiryGuard 的 TTL 收紧、时钟快进失效与边界回退。
// 【上下游】调用 L070_StatusCacheExpiryGuard 与 WardrobeStatusBonuses，基于独立临时 SQLite 库验证，无外部测试框架依赖。
// 【线程/不变量】单线程隔离临时库运行，退出时清理全部临时文件；所有时间比较统一使用 UTC 可控时钟。
// 【验证入口】javac 编译后运行 java ... org.jfzr.redteam.fuzz.L070_StatusCacheExpiryFuzzTest。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.WardrobeStatusBonuses;
import org.jfzr.redteam.guards.L070_StatusCacheExpiryGuard;

public final class L070_StatusCacheExpiryFuzzTest {
  private static final DateTimeFormatter SQLITE_UTC_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
  private static int checks;

  private L070_StatusCacheExpiryFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l070-cache-expiry-fuzz-");
    try {
      testPositiveActiveTimedAvatarAndPet(work.resolve("positive.db"));
      testRedTeamClockFastForwardAndZeroing(work.resolve("redteam-clock.db"));
      testLookTab2IsolationAndProdParity(work.resolve("tab2-isolation-parity.db"));
      testPermanentMixedAndBaseExpiryPrecedence(work.resolve("mixed-bounds.db"));
      testEmptyAndMissingSchemaFallback(work.resolve("schema-fallback.db"));
      System.out.println("PASS L070_StatusCacheExpiryFuzzTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testPositiveActiveTimedAvatarAndPet(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedWardrobeSchema(db);
      Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
      Instant avatarExpire = now.plusSeconds(3600);
      Instant petExpire = now.plusSeconds(7200);
      var clock = new MutableClock(now);

      sql(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'TimedAvatarHead','RARE','','','SET_4','Attack','120.0'),"
              + "(2,'TimedAvatarUpper','RARE','','','SET_4','Attack','80.0'),"
              + "(3,'TimedPet','RARE','PET_01','','','CritRate','25.0')",
          "INSERT INTO character_inventory VALUES"
              + "(101,1,0,-1,101,0,1,'TimedAvatarHead',4,1,'RARE',100.0,0,'"
              + SQLITE_UTC_FMT.format(avatarExpire)
              + "'),"
              + "(102,1,0,-1,102,0,2,'TimedAvatarUpper',4,1,'RARE',100.0,0,'"
              + petExpire
              + "'),"
              + "(103,1,0,-1,103,0,3,'TimedPet',5,1,'RARE',100.0,0,'"
              + petExpire
              + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,101,1),(1,1,4,102,1),(1,3,0,103,1)");

      long tightened =
          L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(db, 1L, Long.MAX_VALUE, clock);
      require(
          tightened == avatarExpire.toEpochMilli(),
          "有效期内 tightenNextExpiryEpochMs 应精确对齐最早到期毫秒而非 Long.MAX_VALUE");
      require(
          !L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(db, 1L, clock),
          "有效期内 hasExpiredActiveP3Worn 应返回 false");

      var breakdown = WardrobeStatusBonuses.breakdown(db, 1L);
      require(
          Double.compare(breakdown.itemBonuses().getOrDefault("Attack", 0.0), 200.0) == 0,
          "有效期内限时时装单件 Attack 应为 200.0");
      require(
          Double.compare(breakdown.itemBonuses().getOrDefault("CritRate", 0.0), 25.0) == 0,
          "有效期内限时宠物 CritRate 应为 25.0");
      require(
          Double.compare(breakdown.setBonuses().getOrDefault("Attack", 0.0), 100.0) == 0,
          "有效期内两件限时时装应触发 2 件套 Attack +100.0");
    }
  }

  private static void testRedTeamClockFastForwardAndZeroing(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedWardrobeSchema(db);
      Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
      Instant shortExpire = now.plusSeconds(120);
      var clock = new MutableClock(now);
      seedFastExpireItems(db, shortExpire);

      long cachedExpiresAt =
          L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(db, 1L, Long.MAX_VALUE, clock);
      require(
          cachedExpiresAt == shortExpire.toEpochMilli(),
          "缓存 TTL 应被收紧至限时道具到期毫秒");
      require(clock.millis() < cachedExpiresAt, "过期前缓存应正常命中");

      clock.setInstant(shortExpire.plusMillis(1000L));
      require(
          clock.millis() >= cachedExpiresAt,
          "时钟快进至 expire_time + 1000ms 后缓存 TTL 边界判定应失效");
      require(
          L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(db, 1L, clock),
          "时钟越过过期点后 hasExpiredActiveP3Worn 应返回 true");
      require(
          L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(db, 1L, clock) == Long.MAX_VALUE,
          "全部条目已过期且无更晚未来条目时 earliestP3WornExpiryMs 应返回 Long.MAX_VALUE");

      verifyExpiredZeroingAndCorruptFailClosed(db, now, clock);
    }
  }

  private static void seedFastExpireItems(Database db, Instant shortExpire) throws Exception {
    sql(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'FastExpireHead','RARE','','','SET_4','Attack','150.0'),"
            + "(2,'FastExpireUpper','RARE','','','SET_4','Attack','150.0'),"
            + "(3,'FastExpirePet','RARE','PET_01','','','CritRate','40.0')",
        "INSERT INTO character_inventory VALUES"
            + "(201,1,0,-1,201,0,1,'FastExpireHead',4,1,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(shortExpire)
            + "'),"
            + "(202,1,0,-1,202,0,2,'FastExpireUpper',4,1,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(shortExpire)
            + "'),"
            + "(203,1,0,-1,203,0,3,'FastExpirePet',5,1,'RARE',100.0,0,'"
            + shortExpire
            + "')",
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
            + "(1,1,1,201,1),(1,1,4,202,1),(1,3,0,203,1)");
  }

  private static void verifyExpiredZeroingAndCorruptFailClosed(
      Database db, Instant now, MutableClock clock) throws Exception {
    String pastUtc = SQLITE_UTC_FMT.format(now.minusSeconds(10));
    sql(db, "UPDATE character_inventory SET expire_time='" + pastUtc + "' WHERE id IN (201,202,203)");
    var afterRecompute = WardrobeStatusBonuses.breakdown(db, 1L);
    require(afterRecompute.itemBonuses().isEmpty(), "过期重算后单件属性应归零");
    require(afterRecompute.setBonuses().isEmpty(), "过期重算后套装属性应归零");
    require(afterRecompute.totalBonuses().isEmpty(), "过期重算后总属性应归零");

    sql(db, "UPDATE character_inventory SET expire_time='corrupt-date-value' WHERE id=201");
    long corruptExpiry = L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(db, 1L, clock);
    require(
        corruptExpiry == clock.millis(),
        "无法解析的 expire_time 应 fail-closed 触发保守即时失效而非返回 Long.MAX_VALUE");
    require(
        L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(db, 1L, clock),
        "无法解析的 expire_time 应被 hasExpiredActiveP3Worn 判定为异常驻留");

    sql(
        db,
        "UPDATE character_inventory SET expire_time='" + pastUtc + "' WHERE id=201",
        "UPDATE character_inventory SET expire_time='corrupt-pet-date' WHERE id=203");
    require(
        L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(db, 1L, clock) == clock.millis(),
        "tab=3 限时宠物写入非法 expire_time 时也应 fail-closed 返回 nowMs");
  }

  private static void testLookTab2IsolationAndProdParity(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedWardrobeSchema(db);
      Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
      var clock = new MutableClock(now);
      long baseFinite = now.plusSeconds(1800).toEpochMilli();

      sql(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(401,1,0,-1,401,0,1,'PermAvatar',4,1,'RARE',100.0,0,NULL),"
              + "(402,1,0,-1,402,0,2,'CorruptLookAvatar',4,1,'RARE',100.0,0,'corrupt-date-value')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,401,1),(1,2,1,402,1)");

      require(
          L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(db, 1L, clock) == Long.MAX_VALUE,
          "tab=2 外观栏含损坏 expire_time 时 earliestP3WornExpiryMs 应返回 Long.MAX_VALUE");
      require(
          L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(db, 1L, Long.MAX_VALUE, clock)
              == Long.MAX_VALUE,
          "tab=2 损坏时间戳不应压低 Long.MAX_VALUE 基线");
      require(
          L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(db, 1L, baseFinite, clock)
              == baseFinite,
          "tab=2 损坏时间戳不应覆盖既有更早基线");
      require(
          !L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(db, 1L, clock),
          "tab=2 损坏时间戳时 hasExpiredActiveP3Worn 应返回 false");
      require(
          WardrobeStatusBonuses.earliestActiveExpiryMs(db, 1L) == Long.MAX_VALUE,
          "生产方法 earliestActiveExpiryMs 在仅 tab=2 脏数据时应返回 Long.MAX_VALUE");

      verifyProdParityWithTab2Noise(db, now, clock);
    }
  }

  private static void verifyProdParityWithTab2Noise(Database db, Instant now, MutableClock clock)
      throws Exception {
    Instant lookSoonExpire = now.plusSeconds(300);
    Instant petExpire = now.plusSeconds(3600);
    Instant avatarExpire = now.plusSeconds(7200);
    sql(
        db,
        "INSERT INTO character_inventory VALUES"
            + "(403,1,0,-1,403,0,3,'LookSoonExpire',4,1,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(lookSoonExpire)
            + "'),"
            + "(404,1,0,-1,404,0,4,'TimedAvatarLater',4,1,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(avatarExpire)
            + "'),"
            + "(405,1,0,-1,405,0,5,'TimedPetEarlier',5,1,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(petExpire)
            + "')",
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
            + "(1,2,4,403,1),(1,1,4,404,1),(1,3,0,405,1)");

    long guardExpiry = L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(db, 1L, clock);
    long prodExpiry = WardrobeStatusBonuses.earliestActiveExpiryMs(db, 1L);
    require(
        guardExpiry == petExpire.toEpochMilli(),
        "tab=1 与 tab=3 共存且 tab=2 含更早/损坏到期时，守卫应精确取 tab=3 宠物最早到期毫秒");
    require(
        Math.abs(prodExpiry - guardExpiry) <= 1L,
        "常规未来时间戳下 WardrobeStatusBonuses.earliestActiveExpiryMs 应与守卫输出一致: prod="
            + prodExpiry
            + " guard="
            + guardExpiry);
  }

  private static void testPermanentMixedAndBaseExpiryPrecedence(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedWardrobeSchema(db);
      Instant baseNow = Instant.parse("2026-12-30T10:00:00Z");
      var clock = new MutableClock(baseNow);
      seedPermanentAndOtherCharRows(db);

      require(
          L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(db, 1L, clock) == Long.MAX_VALUE,
          "纯永久时装不应压低缓存 TTL");
      require(
          !L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(db, 1L, clock),
          "纯永久时装且其他角色限时条目隔离时不应误报过期");

      Instant earlierFuture = baseNow.plusSeconds(180);
      seedMixedTimedRows(db, baseNow, earlierFuture);
      long earliestMixed = L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(db, 1L, clock);
      require(
          earliestMixed == earlierFuture.toEpochMilli(),
          "多件混穿应忽略永久、已过期和未装备条目，准确取最早未过期毫秒");

      long earlierBase = baseNow.plusSeconds(45).toEpochMilli();
      long laterBase = baseNow.plusSeconds(600).toEpochMilli();
      require(
          L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(db, 1L, earlierBase, clock)
              == earlierBase,
          "普通装备/称号更早到期时 tightenNextExpiryEpochMs 应保留更早基线");
      require(
          L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(db, 1L, laterBase, clock)
              == earlierFuture.toEpochMilli(),
          "p3_worn 更早到期时 tightenNextExpiryEpochMs 应取 p3_worn 到期时间");
    }
  }

  private static void seedPermanentAndOtherCharRows(Database db) throws Exception {
    sql(
        db,
        "INSERT INTO game_character VALUES(2)",
        "INSERT INTO character_inventory VALUES"
            + "(301,1,0,-1,301,0,1,'PermNull',4,1,'RARE',100.0,0,NULL),"
            + "(302,1,0,-1,302,0,2,'PermEmpty',4,1,'RARE',100.0,0,''),"
            + "(303,1,0,-1,303,0,3,'PermBlank',4,1,'RARE',100.0,0,'  \t '),"
            + "(399,2,0,-1,399,0,4,'OtherCharTimed',4,1,'RARE',100.0,0,'2026-12-30 10:00:30')",
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
            + "(1,1,1,301,1),(1,1,4,302,1),(1,1,7,303,1),(2,1,1,399,1)");
  }

  private static void seedMixedTimedRows(Database db, Instant baseNow, Instant earlierFuture)
      throws Exception {
    Instant laterFuture = baseNow.plusSeconds(1800);
    Instant alreadyExpired = baseNow.minusSeconds(60);
    sql(
        db,
        "INSERT INTO character_inventory VALUES"
            + "(304,1,0,-1,304,0,5,'LaterTimed',4,1,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(laterFuture)
            + "'),"
            + "(305,1,0,-1,305,0,6,'EarlierTimed',4,1,'RARE',100.0,0,'"
            + earlierFuture
            + "'),"
            + "(306,1,0,-1,306,0,7,'AlreadyExpired',4,1,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(alreadyExpired)
            + "'),"
            + "(307,1,0,-1,307,0,8,'UnequippedSooner',4,0,'RARE',100.0,0,'"
            + SQLITE_UTC_FMT.format(baseNow.plusSeconds(15))
            + "')",
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
            + "(1,1,2,304,1),(1,3,0,305,1),(1,1,8,306,1),(1,1,9,307,1)");
  }

  private static void testEmptyAndMissingSchemaFallback(Path dbPath) throws Exception {
    Instant now = Instant.parse("2026-12-30T10:00:00Z");
    var clock = new MutableClock(now);
    long baseExpiry = now.plusSeconds(900).toEpochMilli();

    require(
        L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(null, 1L, baseExpiry, clock)
            == baseExpiry,
        "null Database 应安全回退 baseExpiryMs");
    require(
        !L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(null, 1L, clock),
        "null Database 检测过期应安全返回 false");

    try (var emptyDb = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      require(
          L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(emptyDb, 1L, clock) == Long.MAX_VALUE,
          "缺少 p3_worn 与 character_inventory 表时应返回 Long.MAX_VALUE");
      require(
          L070_StatusCacheExpiryGuard.tightenNextExpiryEpochMs(emptyDb, 1L, baseExpiry, clock)
              == baseExpiry,
          "缺表时 tightenNextExpiryEpochMs 应回退 baseExpiryMs");
      require(
          !L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(emptyDb, 1L, clock),
          "缺表时 hasExpiredActiveP3Worn 应安全返回 false");

      sql(
          emptyDb,
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)");
      require(
          L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(emptyDb, 1L, clock) == Long.MAX_VALUE,
          "缺少 expire_time 列时应安全返回 Long.MAX_VALUE");
      require(
          !L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(emptyDb, 1L, clock),
          "缺少 expire_time 列时 hasExpiredActiveP3Worn 应返回 false");

      sql(emptyDb, "ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
      require(
          L070_StatusCacheExpiryGuard.earliestP3WornExpiryMs(emptyDb, 1L, clock) == Long.MAX_VALUE,
          "空 p3_worn 表应返回 Long.MAX_VALUE");
      require(
          !L070_StatusCacheExpiryGuard.hasExpiredActiveP3Worn(emptyDb, 1L, clock),
          "空 p3_worn 表应返回 false");
    }
  }

  private static void seedWardrobeSchema(Database db) throws Exception {
    sql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
        "INSERT INTO game_character VALUES(1)",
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
            + "instance INTEGER NOT NULL UNIQUE,visible INTEGER NOT NULL DEFAULT 1,"
            + "PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL,visible INTEGER NOT NULL DEFAULT 1,"
            + "PRIMARY KEY(character_id,tab,slot))",
        "INSERT INTO EquipmentSetInfo VALUES(1,'SET_4','HEAD|UPPER|LOWER|SHOES','Item/EquipmentSetAvatarInfo_CN.xml')",
        "INSERT INTO EquipEffectInfo VALUES(10,'EquipmentSetInfo','1',2)",
        "INSERT INTO IncreaseStatus VALUES(100,'EquipEffectInfo','10','Attack','ADD',100.0)");
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open();
        var stmt = conn.createStatement()) {
      for (String statement : statements) {
        stmt.executeUpdate(statement);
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
                } catch (Exception cleanupFailure) {
                  System.err.println("Warn: temp cleanup failed for " + path + ": " + cleanupFailure);
                }
              });
    }
  }

  private static final class MutableClock extends Clock {
    private Instant instant;

    private MutableClock(Instant initial) {
      this.instant = initial;
    }

    private void setInstant(Instant next) {
      this.instant = next;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant, zone);
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }
}
