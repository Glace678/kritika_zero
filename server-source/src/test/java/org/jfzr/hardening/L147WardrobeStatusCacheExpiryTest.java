// 【职责】L147 专项回归测试：校验 WardrobeStatusBonuses.earliestActiveExpiryMs 对限时时装/宠物的权威到期查询与边界防护。
// 【上下游】独立临时 SQLite 库验证 Connection 与 Database 重载输出，供 Phase B 在 StatusItemProjection 单行接入复用。
// 【不变量】仅统计角色本人已穿戴（equipped=1）且 tab IN (1,3) 的有效未来限时项；tab=2、永久、过期、畸形日期、未穿戴及缺表缺列均返回 Long.MAX_VALUE。
// 【验证入口】编译后运行 org.jfzr.hardening.L147WardrobeStatusCacheExpiryTest，并复跑 WardrobeExpiredBonusRegression 与 CharacterAppearanceRegression。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.WardrobeStatusBonuses;

public final class L147WardrobeStatusCacheExpiryTest {
  private static int checks;

  private L147WardrobeStatusCacheExpiryTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l147-wardrobe-expiry-");
    try {
      testTimedAvatarPetAndEarliestSelection(work.resolve("timed-avatar-pet.db"));
      testLookTabExcluded(work.resolve("look-tab.db"));
      testPermanentExpiredMalformedAndUnequipped(work.resolve("non-expiring.db"));
      testMissingTablesAndColumnAndInvalidArgs(work.resolve("missing-schema"));
      // Phase B 协同接入待补端到端断言（待 StatusItemProjection.java 写锁任务接入
      // WardrobeStatusBonuses.earliestActiveExpiryMs(conn, characterId) 后补充）：
      // 1. 构造仅穿戴 expire_time = now + 2s 的限时时装（tab=1）或限时宠物（tab=3）角色；
      // 2. 首次调用 PlayerStatusCalculator.calculate() 获得衣橱单件与套装加成且命中缓存；
      // 3. 等待超过到期时间点且不修改 p3_status_revision，再次调用同一 PlayerStatusCalculator 实例；
      // 4. 断言缓存失效并触发重算，过期衣橱单件与套装属性归零。
      System.out.println("PASS L147WardrobeStatusCacheExpiryTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testTimedAvatarPetAndEarliestSelection(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      String petExpiry = "2099-06-15 12:30:00";
      String avatarExpiry = "2099-06-15T10:15:30Z";
      String otherCharEarlier = "2099-01-01 00:00:00";
      sql(db,
          "INSERT INTO game_character VALUES(2)",
          "INSERT INTO character_inventory VALUES"
              + "(101,1,0,-1,101,0,1,'TimedPet',5,1,'RARE',100.0,0,'" + petExpiry + "'),"
              + "(102,1,0,-1,102,0,2,'TimedAvatar',4,1,'RARE',100.0,0,'" + avatarExpiry + "'),"
              + "(201,2,0,-1,201,0,3,'OtherCharAvatar',4,1,'RARE',100.0,0,'" + otherCharEarlier + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,3,0,101,1)");

      long expectedPetMs = Instant.parse("2099-06-15T12:30:00Z").toEpochMilli();
      long expectedAvatarMs = Instant.parse("2099-06-15T10:15:30Z").toEpochMilli();

      try (var conn = db.open()) {
        long petOnly = WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L);
        require(Math.abs(petOnly - expectedPetMs) <= 1L,
            "tab=3 timed pet returns expected UTC epoch ms, got=" + petOnly);
      }
      require(Math.abs(WardrobeStatusBonuses.earliestActiveExpiryMs(db, 1L) - expectedPetMs) <= 1L,
          "Database overload matches Connection overload for tab=3 pet");

      sql(db,
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,102,1),(2,1,1,201,1)");

      try (var conn = db.open()) {
        long earliest = WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L);
        require(Math.abs(earliest - expectedAvatarMs) <= 1L,
            "multiple timed items across tab=1 and tab=3 return earliest for character 1, got=" + earliest);
      }
    }
  }

  private static void testLookTabExcluded(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      String lookEarlier = "2099-02-01 00:00:00";
      String statLater = "2099-08-01 00:00:00";
      sql(db,
          "INSERT INTO character_inventory VALUES"
              + "(301,1,0,-1,301,0,1,'TimedLook',4,1,'RARE',100.0,0,'" + lookEarlier + "'),"
              + "(302,1,0,-1,302,0,2,'TimedStatAvatar',4,1,'RARE',100.0,0,'" + statLater + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,2,1,301,1)");

      try (var conn = db.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "tab=2 look-only timed avatar returns Long.MAX_VALUE");
      }

      sql(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,1,1,302,1)");
      long expectedStatMs = Instant.parse("2099-08-01T00:00:00Z").toEpochMilli();
      try (var conn = db.open()) {
        long earliest = WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L);
        require(Math.abs(earliest - expectedStatMs) <= 1L,
            "earlier tab=2 look item does not override later tab=1 stat item");
      }
    }
  }

  private static void testPermanentExpiredMalformedAndUnequipped(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      sql(db,
          "INSERT INTO character_inventory VALUES"
              + "(401,1,0,-1,401,0,1,'PermNull',4,1,'RARE',100.0,0,NULL),"
              + "(402,1,0,-1,402,0,2,'PermEmpty',4,1,'RARE',100.0,0,''),"
              + "(403,1,0,-1,403,0,3,'PermBlank',4,1,'RARE',100.0,0,' \t\r\n '),"
              + "(404,1,0,-1,404,0,4,'ExpiredSpace',4,1,'RARE',100.0,0,'2020-01-01 00:00:00'),"
              + "(405,1,0,-1,405,0,5,'ExpiredIso',5,1,'RARE',100.0,0,'2020-01-01T00:00:00Z'),"
              + "(406,1,0,-1,406,0,6,'MalformedDate',4,1,'RARE',100.0,0,'not-a-valid-date'),"
              + "(407,1,0,-1,407,0,7,'UnequippedFuture',4,0,'RARE',100.0,0,'2099-03-01 00:00:00')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,401,1),(1,1,2,402,1),(1,1,3,403,1),(1,1,4,404,1),"
              + "(1,3,0,405,1),(1,1,5,406,1),(1,1,6,407,1)");

      try (var conn = db.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "permanent, expired, malformed, and equipped=0 rows all yield Long.MAX_VALUE");
      }
    }
  }

  private static void testMissingTablesAndColumnAndInvalidArgs(Path dir) throws Exception {
    Files.createDirectories(dir);
    require(WardrobeStatusBonuses.earliestActiveExpiryMs((Connection) null, 1L) == Long.MAX_VALUE,
        "null Connection returns Long.MAX_VALUE");
    require(WardrobeStatusBonuses.earliestActiveExpiryMs((Database) null, 1L) == Long.MAX_VALUE,
        "null Database returns Long.MAX_VALUE");

    try (var noWornDb = new Database(dir.resolve("no-worn.db").toString(), SoloBalance.VANILLA)) {
      sql(noWornDb,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,"
              + "equipped INTEGER,expire_time TEXT)");
      try (var conn = noWornDb.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "missing p3_worn table returns Long.MAX_VALUE");
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 0L) == Long.MAX_VALUE,
            "non-positive characterId returns Long.MAX_VALUE");
      }
    }

    try (var noInvDb = new Database(dir.resolve("no-inv.db").toString(), SoloBalance.VANILLA)) {
      sql(noInvDb,
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)");
      try (var conn = noInvDb.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "missing character_inventory table returns Long.MAX_VALUE");
      }
    }

    try (var noColDb = new Database(dir.resolve("no-col.db").toString(), SoloBalance.VANILLA)) {
      sql(noColDb,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)",
          "INSERT INTO character_inventory VALUES(1,1,1)",
          "INSERT INTO p3_worn VALUES(1,1,1,1,1)");
      try (var conn = noColDb.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "missing expire_time column returns Long.MAX_VALUE");
      }
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
        "INSERT INTO game_character VALUES(1)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0,expire_time TEXT)",
        "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL REFERENCES"
            + " game_character(id) ON DELETE CASCADE,tab INTEGER NOT NULL,slot INTEGER NOT"
            + " NULL,instance INTEGER NOT NULL UNIQUE REFERENCES character_inventory(id) ON"
            + " DELETE CASCADE,visible INTEGER NOT NULL DEFAULT 1 CHECK(visible IN(0,1)),PRIMARY"
            + " KEY(character_id,tab,slot))");
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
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
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
