// 【职责】L147 专项回归测试：校验 AvatarDyes 对已过期与畸形日期穿戴时装的 fail-closed 染色拦截与原子回滚。
// 【输入输出】独立临时目录与 SQLite 库，验证 AvatarDyes.dye 与 DyePointService.applyChanges 的扣点与 p3_dye 状态。
// 【不变量】含过期或畸形 expire_time 的染色请求必须整批原子回滚、零扣点、零写入；永久、未过期与缺列旧库保持兼容。
// 【修改指南】编译后运行 org.jfzr.hardening.L147AvatarDyeExpiredTest，同步执行 CharacterAppearanceRegression。

package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.DyePointService;
import org.jfzr.feature.SoloGuildProgress;

public final class L147AvatarDyeExpiredTest {
  private static int checks;

  private L147AvatarDyeExpiredTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l147-avatar-dye-expired-");
    try {
      AppearanceCatalog catalog = AppearanceCatalog.load(writeCatalog(work.resolve("res")));
      testExpiredAndMalformedRejected(work.resolve("expired.db"), catalog);
      testMixedBatchAtomicRollback(work.resolve("mixed.db"), catalog);
      testPermanentUnexpiredAndReplay(work.resolve("valid.db"), catalog);
      testLegacySchemaWithoutExpireTime(work.resolve("legacy.db"), catalog);
      System.out.println("PASS L147AvatarDyeExpiredTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testExpiredAndMalformedRejected(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, catalog, true);
      sql(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(501,1,0,-1,501,0,1,'AvHead',4,1,'RARE',100.0,0,'2020-01-01 00:00:00'),"
              + "(502,1,0,-1,502,0,2,'LookHead',4,1,'RARE',100.0,0,'2020-01-01T00:00:00Z'),"
              + "(503,1,0,-1,503,0,3,'AvUpper',4,1,'RARE',100.0,0,'not-a-valid-date')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,501,1),(1,2,1,502,1),(1,1,4,503,1)");

      var expiredTab1 = new AvatarDyes.Change(1, 1, Map.of(0, 1));
      var expiredTab2 = new AvatarDyes.Change(2, 1, Map.of(0, 1));
      var malformedTab1 = new AvatarDyes.Change(1, 4, Map.of(0, 2));

      expectThrows(
          IllegalArgumentException.class,
          () -> AvatarDyes.dye(db, 1L, List.of(expiredTab1)),
          "expired tab=1 rejected by AvatarDyes.dye");
      expectThrows(
          IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(expiredTab1)),
          "expired tab=1 rejected by DyePointService.applyChanges");
      expectThrows(
          IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(expiredTab2)),
          "expired tab=2 rejected by DyePointService.applyChanges");
      expectThrows(
          IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(malformedTab1)),
          "malformed expire_time rejected fail-closed");

      require(DyePointService.balanceForCharacter(db, 1L) == 50, "zero dye points deducted");
      require(AvatarDyes.palette(db, 501L).isEmpty(), "expired tab=1 has no p3_dye rows");
      require(AvatarDyes.palette(db, 502L).isEmpty(), "expired tab=2 has no p3_dye rows");
      require(AvatarDyes.palette(db, 503L).isEmpty(), "malformed item has no p3_dye rows");
    }
  }

  private static void testMixedBatchAtomicRollback(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, catalog, true);
      sql(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(601,1,0,-1,601,0,1,'AvHead',4,1,'RARE',100.0,0,NULL),"
              + "(602,1,0,-1,602,0,2,'LookHead',4,1,'RARE',100.0,0,'2020-06-01 00:00:00'),"
              + "(603,1,0,-1,603,0,3,'AvUpper',4,1,'RARE',100.0,0,'2026-99-99')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,601,1),(1,2,1,602,1),(1,1,4,603,1)");

      var validFirst = new AvatarDyes.Change(1, 1, Map.of(0, 1, 1, 2));
      var expiredSecond = new AvatarDyes.Change(2, 1, Map.of(0, 1));
      var malformedSecond = new AvatarDyes.Change(1, 4, Map.of(0, 1));

      expectThrows(
          IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(validFirst, expiredSecond)),
          "mixed batch with expired second item rejected");
      require(DyePointService.balanceForCharacter(db, 1L) == 50, "mixed expired batch zero charge");
      require(AvatarDyes.palette(db, 601L).isEmpty(), "valid first item rolled back on expired");
      require(AvatarDyes.palette(db, 602L).isEmpty(), "expired second item has no p3_dye");

      expectThrows(
          IllegalArgumentException.class,
          () -> AvatarDyes.dye(db, 1L, List.of(validFirst, malformedSecond)),
          "mixed batch with malformed second item rejected");
      require(DyePointService.balanceForCharacter(db, 1L) == 50, "mixed malformed batch zero charge");
      require(AvatarDyes.palette(db, 601L).isEmpty(), "valid first item rolled back on malformed");
    }
  }

  private static void testPermanentUnexpiredAndReplay(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, catalog, true);
      sql(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(701,1,0,-1,701,0,1,'AvHead',4,1,'RARE',100.0,0,NULL),"
              + "(702,1,0,-1,702,0,2,'LookHead',4,1,'RARE',100.0,0,''),"
              + "(703,1,0,-1,703,0,3,'AvUpper',4,1,'RARE',100.0,0,' \t\r\n '),"
              + "(704,1,0,-1,704,0,4,'AvLower',4,1,'RARE',100.0,0,'2099-12-31 23:59:59'),"
              + "(705,1,0,-1,705,0,5,'LookUpper',4,1,'RARE',100.0,0,'2099-12-31T23:59:59Z')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,701,1),(1,2,1,702,1),(1,1,4,703,1),(1,1,7,704,1),(1,2,4,705,1)");

      var changes =
          List.of(
              new AvatarDyes.Change(1, 1, Map.of(0, 1)),
              new AvatarDyes.Change(2, 1, Map.of(0, 1)),
              new AvatarDyes.Change(1, 4, Map.of(0, 1)),
              new AvatarDyes.Change(1, 7, Map.of(0, 1)),
              new AvatarDyes.Change(2, 4, Map.of(0, 2)));

      var receipt = DyePointService.applyChanges(db, 1L, changes);
      // 4 * 7 + 11 = 39; 50 -> 11
      require(receipt.beforePoints() == 50 && receipt.afterPoints() == 11 && receipt.cost() == 39,
          "permanent and unexpired items dyed with exact cost 39");
      require(AvatarDyes.palette(db, 701L).equals(Map.of(0, 1)), "NULL expire_time dyed");
      require(AvatarDyes.palette(db, 702L).equals(Map.of(0, 1)), "empty expire_time dyed");
      require(AvatarDyes.palette(db, 703L).equals(Map.of(0, 1)), "whitespace expire_time dyed");
      require(AvatarDyes.palette(db, 704L).equals(Map.of(0, 1)), "future SQL timestamp dyed");
      require(AvatarDyes.palette(db, 705L).equals(Map.of(0, 2)), "future ISO timestamp dyed");

      var replay = DyePointService.applyChanges(db, 1L, changes);
      require(replay.cost() == 0 && replay.afterPoints() == 11, "same-color replay costs 0");
    }
  }

  private static void testLegacySchemaWithoutExpireTime(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, catalog, false);
      sql(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(801,1,0,-1,801,0,1,'AvHead',4,1,'RARE',100.0,0)",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,1,1,801,1)");

      var receipt = DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1))));
      require(receipt.beforePoints() == 50 && receipt.afterPoints() == 43 && receipt.cost() == 7,
          "legacy DB without expire_time column remains compatible");
      require(AvatarDyes.palette(db, 801L).equals(Map.of(0, 1)), "legacy item dyed");
    }
  }

  private static void seedBaseSchema(Database db, AppearanceCatalog catalog, boolean withExpireTime)
      throws Exception {
    String expireCol = withExpireTime ? ",expire_time TEXT" : "";
    sql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,name TEXT,delete_at TEXT)",
        "CREATE TABLE account_dye_point(account_id INTEGER PRIMARY KEY,points INTEGER)",
        "CREATE TABLE AvatarDyePaletteInfo(IsNormal TEXT,PaletteColorTable TEXT,RequiredDyePoint INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,Dyeable TEXT,"
            + "EquipInfo_EquipPart TEXT,EquipInfo_PetInfoId TEXT,EquipInfo_EquipmentSetInfoId TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0"
            + expireCol
            + ")",
        "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY)",
        "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,novice INTEGER,level INTEGER)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE character_fatigue(character_id INTEGER,business_day TEXT,base_spent INTEGER,membership_spent INTEGER)",
        "CREATE TABLE p3_worn(character_id INTEGER NOT NULL REFERENCES"
            + " game_character(id) ON DELETE CASCADE,tab INTEGER NOT NULL,slot INTEGER NOT"
            + " NULL,instance INTEGER NOT NULL UNIQUE REFERENCES character_inventory(id) ON"
            + " DELETE CASCADE,visible INTEGER NOT NULL DEFAULT 1 CHECK(visible IN(0,1)),PRIMARY"
            + " KEY(character_id,tab,slot))",
        "CREATE TABLE p3_dye(instance INTEGER NOT NULL REFERENCES"
            + " character_inventory(id) ON DELETE CASCADE,channel INTEGER NOT NULL CHECK(channel"
            + " BETWEEN 0 AND 3),color INTEGER NOT NULL,PRIMARY KEY(instance,channel))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER NOT NULL REFERENCES"
            + " game_character(id) ON DELETE CASCADE,tab INTEGER NOT NULL CHECK(tab IN(1,2)),"
            + " slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 14),visible INTEGER NOT NULL"
            + " CHECK(visible IN(0,1)),PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),fatigue"
            + " INTEGER NOT NULL,sp INTEGER NOT NULL,skill TEXT NOT NULL)",
        "CREATE TABLE p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER"
            + " NOT NULL UNIQUE)",
        "INSERT INTO game_character VALUES(1,1,'HeroOne',NULL)",
        "INSERT INTO account_dye_point VALUES(1,50)",
        "INSERT INTO AvatarDyePaletteInfo VALUES('true','1',7),('true','2',11)",
        "INSERT INTO ItemInfo VALUES"
            + "(1,'AvHead','RARE','true','HEAD','','','',''),"
            + "(2,'LookHead','RARE','true','HEAD','','','',''),"
            + "(3,'AvUpper','RARE','true','UPPER','','','',''),"
            + "(4,'AvLower','RARE','true','LOWER','','','',''),"
            + "(5,'LookUpper','RARE','true','UPPER','','','','')");
    configureCatalog(db, catalog);
  }

  private static void configureCatalog(Database db, AppearanceCatalog catalog) throws Exception {
    Method configure =
        SoloGuildProgress.class.getDeclaredMethod("configure", Database.class, AppearanceCatalog.class);
    configure.setAccessible(true);
    configure.invoke(null, db, catalog);
  }

  private static Path writeCatalog(Path root) throws Exception {
    Path itemDir = root.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("AvatarDyeColorInfo.xml"),
        """
        <Root><AvatarDyeColorInfo>
          <ColorInfoList>
            <item><key value="0"/><value value="(1.0, 1.0, 1.0, 1.0)"/></item>
            <item><key value="1"/><value value="(0.25, 0.75, 0.5, 1.0)"/></item>
            <item><key value="2"/><value value="(0.1, 0.5, 0.9, 1.0)"/></item>
          </ColorInfoList>
          <LimitedEquipPartList><item value="FOOTPRINT"/></LimitedEquipPartList>
          <LimitedGradeList><item value="BANNED_GRADE"/></LimitedGradeList>
          <LimitedItemList><item value="BannedHat"/></LimitedItemList>
        </AvatarDyeColorInfo></Root>
        """);
    Files.writeString(
        root.resolve("Common/Database/GuildInfo.xml"),
        """
        <Root><GuildInfo>
          <MaxLevel value="2"/>
          <XpTable><item value="0"/><item value="100"/></XpTable>
          <ConnectionGainGuildXp value="10"/>
          <SpentFatigueGainGuildXp value="2"/>
          <SpGainPerLevelUp value="1"/>
          <Skills><item><Id value="GUILD_PASSIVE_01"/></item></Skills>
        </GuildInfo></Root>
        """);
    return root;
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      for (String s : statements) {
        st.execute(s);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String label) {
    checks++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError("FAIL " + label + ": unexpected " + caught, caught);
    }
    throw new AssertionError("FAIL " + label + ": expected " + expected.getSimpleName());
  }

  private static void require(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                if (!p.toFile().delete() && Files.exists(p)) {
                  p.toFile().deleteOnExit();
                }
              });
    }
  }
}
