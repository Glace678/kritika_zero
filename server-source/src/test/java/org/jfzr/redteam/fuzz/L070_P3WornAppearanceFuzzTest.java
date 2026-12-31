package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.redteam.guards.L070_P3WornAppearanceGuard;

/** 实弹红队渗透与正向回归测试：验证 L070 p3_worn 双入口契约（只读过期外观过滤 vs 写事务原始槽位卸下/覆盖回归）。 */
public final class L070_P3WornAppearanceFuzzTest {
  private static final long CHARACTER_ID = 1001L;
  private static final Instant BASE_TIME = Instant.parse("2026-12-30T12:00:00Z");

  private L070_P3WornAppearanceFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l070-p3-worn-fuzz-");
    try {
      verifyBaselineVA3AndGuardBlock(tempDir.resolve("va3-baseline.db"));
      verifyActiveValidAndPermanentPreserved(tempDir.resolve("positive-regression.db"));
      verifyClockAdvanceShrinksAndProtectsDownstream(tempDir.resolve("clock-advance.db"));
      verifyBoundaryMalformedAndAllExpired(tempDir.resolve("boundary-expired.db"));
      verifyMissingExpireColumnFallback(tempDir.resolve("missing-expire-col.db"));
      verifyExpiredAvatarUnequipAndBlindFilterTrap(tempDir.resolve("expired-unequip.db"));
      verifyExpiredAvatarOverwriteEquipAndPkTrap(tempDir.resolve("expired-overwrite.db"));
      System.out.println("PASS: L070_P3WornAppearanceFuzzTest all 7 scenarios verified.");
    } finally {
      deleteDirectoryRecursively(tempDir);
    }
  }

  private static void verifyBaselineVA3AndGuardBlock(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db, true);
      insertItemInfo(db, 101L, "Avatar_Timed_Hat", "", "");
      long expiredInstance =
          insertInventoryItem(
              db, CHARACTER_ID, 101L, "Avatar_Timed_Hat", 1, 0x11223344L, 0x00000005L, 2,
              "2026-12-30 11:00:00");
      insertP3Worn(db, CHARACTER_ID, 1, 1, expiredInstance, 1);

      Clock now = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
      List<Phase3Gear.Worn> baseline = Phase3Gear.worn(db, CHARACTER_ID);
      assertEquals(1, baseline.size(), "基线 V-A3 应复现 Phase3Gear.worn 返回已过期 Avatar_Timed_Hat");
      assertEquals("Avatar_Timed_Hat", baseline.get(0).id(), "基线 V-A3 首项应为 Avatar_Timed_Hat");
      System.out.println(
          "[V-A3 BASELINE] worn.size=" + baseline.size() + " firstItem=" + baseline.get(0).id());

      List<Phase3Gear.Worn> guarded = L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, now);
      int expiredCount = L070_P3WornAppearanceGuard.countExpiredWorn(db, CHARACTER_ID, now);
      assertEquals(0, guarded.size(), "守卫 activeWorn 必须彻底剔除已过期 Avatar_Timed_Hat");
      assertEquals(1, expiredCount, "countExpiredWorn 应统计到 1 条滞留过期记录");

      // 验证守卫只读无副作用：不删除 p3_worn，不修改 character_inventory.equipped
      assertEquals(1, countRows(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=" + CHARACTER_ID),
          "守卫严禁隐式删除 p3_worn 行");
      assertEquals(
          1,
          countRows(
              db,
              "SELECT COUNT(*) FROM character_inventory WHERE id="
                  + expiredInstance
                  + " AND equipped=1"),
          "守卫严禁隐式改写 character_inventory.equipped");
      System.out.println("[PASS] Scenario 1: V-A3 基线复现、守卫拦截与只读契约校验通过");
    }
  }

  private static void verifyActiveValidAndPermanentPreserved(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db, true);
      insertItemInfo(db, 101L, "Avatar_Timed_Hat", "", "");
      insertItemInfo(db, 102L, "Avatar_Perm_Coat", "", "");
      insertItemInfo(db, 103L, "Pet_Timed_Fox", "PET_FOX_01", "");

      long timedHat =
          insertInventoryItem(
              db, CHARACTER_ID, 101L, "Avatar_Timed_Hat", 1, 0x0000A001L, 0x00000010L, 3,
              "2026-12-30 15:00:00");
      long permCoat =
          insertInventoryItem(
              db, CHARACTER_ID, 102L, "Avatar_Perm_Coat", 1, 0x0000B002L, 0x00000020L, 0, null);
      long timedPet =
          insertInventoryItem(
              db, CHARACTER_ID, 103L, "Pet_Timed_Fox", 1, 0x0000C003L, 0x00000030L, 1,
              "2026-12-31 00:00:00");

      insertP3Worn(db, CHARACTER_ID, 1, 1, timedHat, 0);
      insertP3Worn(db, CHARACTER_ID, 1, 4, permCoat, 1);
      insertP3Worn(db, CHARACTER_ID, 3, 0, timedPet, 1);
      insertVisibilityOverride(db, CHARACTER_ID, 1, 1, 0);

      Clock now = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
      List<Phase3Gear.Worn> active = L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, now);
      assertEquals(3, active.size(), "有效限时时装、永久时装与有效宠物应全部保留");
      assertEquals(0, L070_P3WornAppearanceGuard.countExpiredWorn(db, CHARACTER_ID, now),
          "全部有效时 countExpiredWorn 应为 0");

      assertWornEntry(active.get(0), 1, 1, timedHat, "Avatar_Timed_Hat",
          (0x0000A001L & 0xffffffffL) | (0x00000010L << 32), false);
      assertWornEntry(active.get(1), 1, 4, permCoat, "Avatar_Perm_Coat",
          (0x0000B002L & 0xffffffffL) | (0x00000020L << 32), true);
      assertWornEntry(active.get(2), 3, 0, timedPet, "Pet_Timed_Fox",
          (0x0000C003L & 0xffffffffL) | (0x00000030L << 32), true);
      System.out.println("[PASS] Scenario 2: 正向回归（槽位顺序、64位序列号、可见性与宠物）通过");
    }
  }

  private static void verifyClockAdvanceShrinksAndProtectsDownstream(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db, true);
      insertItemInfo(db, 101L, "Avatar_Timed_Hat", "", "");
      insertItemInfo(db, 102L, "Avatar_Perm_Coat", "", "");

      long timedHat =
          insertInventoryItem(
              db, CHARACTER_ID, 101L, "Avatar_Timed_Hat", 1, 0x00010001L, 0L, 4,
              "2026-12-30 13:00:00");
      long permCoat =
          insertInventoryItem(
              db, CHARACTER_ID, 102L, "Avatar_Perm_Coat", 1, 0x00010002L, 0L, 0, "");

      insertP3Worn(db, CHARACTER_ID, 1, 1, timedHat, 1);
      insertP3Worn(db, CHARACTER_ID, 1, 4, permCoat, 1);

      Clock beforeExpiry = Clock.fixed(Instant.parse("2026-12-30T12:59:59Z"), ZoneOffset.UTC);
      List<Phase3Gear.Worn> activeBefore =
          L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, beforeExpiry);
      assertEquals(2, activeBefore.size(), "到期前 1 秒两件时装均应有效");

      // 到期精确边界（now == expire_time）即应 fail-closed 剔除
      Clock atExactExpiry = Clock.fixed(Instant.parse("2026-12-30T13:00:00Z"), ZoneOffset.UTC);
      List<Phase3Gear.Worn> activeAtBoundary =
          L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, atExactExpiry);
      assertEquals(1, activeAtBoundary.size(), "到期精确边界应收缩为仅剩永久时装");
      assertEquals("Avatar_Perm_Coat", activeAtBoundary.get(0).id(), "到期边界保留项应为 Avatar_Perm_Coat");

      // 时钟快进越过到期时间
      Clock afterExpiry = Clock.fixed(Instant.parse("2026-12-30T13:05:00Z"), ZoneOffset.UTC);
      List<Phase3Gear.Worn> activeAfter =
          L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, afterExpiry);
      assertEquals(1, activeAfter.size(), "时钟快进后 activeWorn 应立即收缩为 1 件");
      assertEquals("Avatar_Perm_Coat", activeAfter.get(0).id(), "时钟快进后仅保留 Avatar_Perm_Coat");
      assertEquals(1, L070_P3WornAppearanceGuard.countExpiredWorn(db, CHARACTER_ID, afterExpiry),
          "时钟快进后过期计数应为 1");

      // 模拟下游 P12TownOtherPlayerDetailService.buildFallbackStats 叠加件数与攻击力增量
      double fallbackAttackBefore = simulateFallbackAttackDelta(activeBefore);
      double fallbackAttackAfter = simulateFallbackAttackDelta(activeAfter);
      assertEquals(25.0 + 4 * 18.0 + 25.0, fallbackAttackBefore, "到期前降级攻击力应包含 2 件");
      assertEquals(25.0, fallbackAttackAfter, "到期后降级攻击力不得再叠加已过期 Avatar_Timed_Hat");

      // 模拟下游 DyePointService.resolveAffectedInstances 目标实例集合
      Set<String> dyeTargets = Set.of("1:1", "1:4");
      List<Long> affectedAfter = resolveDyeInstances(activeAfter, dyeTargets);
      assertEquals(List.of(permCoat), affectedAfter, "染色受影响实例集合不得包含已过期 Avatar_Timed_Hat");
      System.out.println("[PASS] Scenario 3: 时钟快进清零与下游降级战力/染色目标拦截通过");
    }
  }

  private static void verifyBoundaryMalformedAndAllExpired(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db, true);
      insertItemInfo(db, 201L, "Avatar_Expired_A", "", "");
      insertItemInfo(db, 202L, "Avatar_Malformed_B", "", "");
      insertItemInfo(db, 203L, "Avatar_BlankSpace_Perm", "", "");

      long expiredA =
          insertInventoryItem(
              db, CHARACTER_ID, 201L, "Avatar_Expired_A", 1, 201L, 0L, 0, "2020-01-01 00:00:00");
      long malformedB =
          insertInventoryItem(
              db, CHARACTER_ID, 202L, "Avatar_Malformed_B", 1, 202L, 0L, 0, "not-a-valid-date");
      long whitespacePerm =
          insertInventoryItem(
              db, CHARACTER_ID, 203L, "Avatar_BlankSpace_Perm", 1, 203L, 0L, 0, "  \t\n ");

      insertP3Worn(db, CHARACTER_ID, 1, 0, expiredA, 1);
      insertP3Worn(db, CHARACTER_ID, 1, 1, malformedB, 1);
      insertP3Worn(db, CHARACTER_ID, 1, 2, whitespacePerm, 1);

      Clock now = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
      List<Phase3Gear.Worn> filtered = L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, now);
      assertEquals(1, filtered.size(), "非法时间戳应 fail-closed 剔除，纯空白 expire_time 视为永久保留");
      assertEquals("Avatar_BlankSpace_Perm", filtered.get(0).id(), "应仅保留空白 expire_time 永久件");
      assertEquals(2, L070_P3WornAppearanceGuard.countExpiredWorn(db, CHARACTER_ID, now),
          "已过期与不可解析时间戳合计应计为 2 条过期记录");

      // 空输入快速返回
      assertEquals(
          0,
          L070_P3WornAppearanceGuard.filterActiveWorn(db, CHARACTER_ID, List.of(), now).size(),
          "空列表输入应直接返回空不可变列表");
      System.out.println("[PASS] Scenario 4: 非法时间戳 fail-closed 与全过期/空白永久边界通过");
    }
  }

  private static void verifyMissingExpireColumnFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db, false);
      insertItemInfo(db, 301L, "Avatar_Legacy_Hat", "", "");
      long legacyHat =
          insertInventoryItemWithoutExpire(db, CHARACTER_ID, 301L, "Avatar_Legacy_Hat", 1, 301L, 0L);
      insertP3Worn(db, CHARACTER_ID, 1, 1, legacyHat, 1);

      Clock now = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
      List<Phase3Gear.Worn> active = L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, now);
      assertEquals(1, active.size(), "缺失 expire_time 列时应兼容放行已穿戴记录且不抛异常");
      assertEquals("Avatar_Legacy_Hat", active.get(0).id(), "缺失列兼容返回项应为 Avatar_Legacy_Hat");
      assertEquals(0, L070_P3WornAppearanceGuard.countExpiredWorn(db, CHARACTER_ID, now),
          "缺失 expire_time 列时 countExpiredWorn 应安全返回 0");
      System.out.println("[PASS] Scenario 5: 缺失 expire_time 列兼容放行通过");
    }
  }

  private static void verifyExpiredAvatarUnequipAndBlindFilterTrap(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db, true);
      insertItemInfo(db, 401L, "Avatar_Expired_Hat", "", "");
      long expiredInstance =
          insertInventoryItem(
              db, CHARACTER_ID, 401L, "Avatar_Expired_Hat", 1, 0x40100001L, 0L, 0,
              "2020-01-01 00:00:00");
      insertP3Worn(db, CHARACTER_ID, 1, 1, expiredInstance, 1);

      Clock now = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
      List<Phase3Gear.Worn> activeView = L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, now);
      assertEquals(0, activeView.size(), "只读视图 activeWorn 必须过滤已过期时装，不向外泄漏外观");

      List<Phase3Gear.Worn> rawView = L070_P3WornAppearanceGuard.rawWornForMutation(db, CHARACTER_ID);
      Phase3Gear.Worn rawOld = L070_P3WornAppearanceGuard.findRawSlotForMutation(rawView, 1, 1);
      assertEquals(expiredInstance, rawOld == null ? -1L : rawOld.instance(),
          "写事务原始槽位视图必须定位到已过期时装旧记录");

      // 负向对照：若写事务误将过滤后的 activeView 传入槽位查找，old==null 会直接触发 IllegalArgumentException 焊死槽位
      Phase3Gear.Worn blindOld = L070_P3WornAppearanceGuard.findRawSlotForMutation(activeView, 1, 1);
      assertEquals(null, blindOld, "错误传入过滤视图时旧槽位会丢失为 null");
      assertThrowsIllegalArgument(
          () -> simulateUnequipGuardCheck(blindOld),
          "盲目过滤私有 worn() 在卸下已过期时装时必须复现 IllegalArgumentException 陷阱");

      // 实弹写事务回归：通过真实 Phase3Gear.change 执行卸下（equip=false）
      var req = new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 0);
      Phase3Gear.Change result = Phase3Gear.change(db, CHARACTER_ID, req, false);
      assertEquals(4, result.tab(), "卸下目标背包页签应为 AVATAR_TAB(4)");
      assertEquals(0, result.bagSlot(), "卸下目标背包槽位应为 0");
      assertEquals(expiredInstance, result.oldItem() == null ? -1L : result.oldItem().id(),
          "卸下回执应返回已归还背包的旧过期时装实例");
      assertEquals(0, countRows(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=" + CHARACTER_ID),
          "卸下后 p3_worn 槽位必须清空");
      assertEquals(
          1,
          countRows(
              db,
              "SELECT COUNT(*) FROM character_inventory WHERE id="
                  + expiredInstance
                  + " AND equipped=0 AND tab=4 AND slot_index=0"),
          "旧过期时装必须置 equipped=0 并归还至背包 (tab=4, slot_index=0)");
      System.out.println("[PASS] Scenario 6: 过期时装卸下回归与盲目过滤 IllegalArgumentException 负向对照通过");
    }
  }

  private static void verifyExpiredAvatarOverwriteEquipAndPkTrap(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db, true);
      insertItemInfo(db, 501L, "Avatar_Expired_Hat", "", "");
      insertItemInfo(db, 502L, "Avatar_Fresh_Hat", "", "");
      long expiredInstance =
          insertInventoryItem(
              db, CHARACTER_ID, 501L, "Avatar_Expired_Hat", 1, 0x50100001L, 0L, 0,
              "2020-01-01 00:00:00");
      insertP3Worn(db, CHARACTER_ID, 1, 1, expiredInstance, 1);
      long freshInstance =
          insertBagInventoryItem(
              db, CHARACTER_ID, 502L, "Avatar_Fresh_Hat", 4, 0, 0x50200002L, 0L, null);

      Clock now = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
      List<Phase3Gear.Worn> activeBefore =
          L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, now);
      assertEquals(0, activeBefore.size(), "覆盖穿戴前只读视图 activeWorn 应返回空列表");
      try (Connection conn = db.open()) {
        Phase3Gear.Worn rawOld =
            L070_P3WornAppearanceGuard.findRawSlotForMutation(conn, CHARACTER_ID, 1, 1);
        assertEquals(expiredInstance, rawOld == null ? -1L : rawOld.instance(),
            "Connection 级 findRawSlotForMutation 必须命中过期旧记录");
      }

      // 负向对照：盲目过滤导致 old==null 跳过 returnWornItem，直接 saveWornSlot 触发主键冲突
      verifyBlindOverwriteHitsPrimaryKeyConflict(db, freshInstance);

      // 实弹写事务回归：通过真实 Phase3Gear.change 执行覆盖穿戴（equip=true）
      var req = new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 0);
      Phase3Gear.Change result = Phase3Gear.change(db, CHARACTER_ID, req, true);
      assertEquals(expiredInstance, result.oldItem() == null ? -1L : result.oldItem().id(),
          "覆盖穿戴后旧过期时装应退回原背包槽位 0");
      assertEquals(
          1,
          countRows(
              db,
              "SELECT COUNT(*) FROM p3_worn WHERE character_id="
                  + CHARACTER_ID
                  + " AND tab=1 AND slot=1 AND instance="
                  + freshInstance),
          "覆盖穿戴后 p3_worn(1,1) 必须指向新时装实例");
      assertEquals(
          1,
          countRows(
              db,
              "SELECT COUNT(*) FROM character_inventory WHERE id="
                  + expiredInstance
                  + " AND equipped=0 AND tab=4 AND slot_index=0"),
          "旧过期时装应已置 equipped=0 并退回背包");
      assertEquals(
          1,
          countRows(
              db,
              "SELECT COUNT(*) FROM character_inventory WHERE id="
                  + freshInstance
                  + " AND equipped=1"),
          "新时装应已置 equipped=1");

      List<Phase3Gear.Worn> activeAfter =
          L070_P3WornAppearanceGuard.activeWorn(db, CHARACTER_ID, now);
      assertEquals(1, activeAfter.size(), "覆盖穿戴后 activeWorn 应仅返回 1 件新时装");
      assertEquals("Avatar_Fresh_Hat", activeAfter.get(0).id(), "覆盖穿戴后生效外观应为 Avatar_Fresh_Hat");
      assertEquals(0, L070_P3WornAppearanceGuard.countExpiredWorn(db, CHARACTER_ID, now),
          "覆盖穿戴后过期滞留计数应清零为 0");
      System.out.println("[PASS] Scenario 7: 过期时装覆盖穿戴回归与盲目过滤主键冲突负向对照通过");
    }
  }

  private static void simulateUnequipGuardCheck(Phase3Gear.Worn resolvedOld) {
    if (resolvedOld == null) {
      throw new IllegalArgumentException("Unequip requires empty owned destination");
    }
  }

  private static void assertThrowsIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void verifyBlindOverwriteHitsPrimaryKeyConflict(Database db, long freshInstance)
      throws SQLException {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement insert =
          conn.prepareStatement(
              "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES (?,?,?,?)")) {
        insert.setLong(1, CHARACTER_ID);
        insert.setInt(2, 1);
        insert.setInt(3, 1);
        insert.setLong(4, freshInstance);
        insert.executeUpdate();
        throw new AssertionError("跳过 returnWornItem 直接覆盖写入必须触发 PRIMARY KEY 冲突");
      } catch (SQLException expected) {
        String msg = expected.getMessage() == null ? "" : expected.getMessage();
        if (!msg.contains("UNIQUE") && !msg.contains("PRIMARY KEY")) {
          throw new AssertionError("预期主键冲突异常，实际为: " + msg, expected);
        }
      } finally {
        conn.rollback();
      }
    }
  }

  private static double simulateFallbackAttackDelta(List<Phase3Gear.Worn> activeWorn) {
    double attackDelta = 0.0;
    for (Phase3Gear.Worn worn : activeWorn) {
      attackDelta += 25.0 + worn.enhance() * 18.0;
    }
    return attackDelta;
  }

  private static List<Long> resolveDyeInstances(
      List<Phase3Gear.Worn> activeWorn, Set<String> targets) {
    return activeWorn.stream()
        .filter(worn -> targets.contains(worn.tab() + ":" + worn.slot()))
        .map(Phase3Gear.Worn::instance)
        .toList();
  }

  private static void initSchema(Database db, boolean includeExpireTime) throws SQLException {
    String expireCol = includeExpireTime ? ", expire_time TEXT" : "";
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY,"
              + "name TEXT,"
              + "level INTEGER NOT NULL DEFAULT 30,"
              + "class_id INTEGER NOT NULL DEFAULT 1)");
      stmt.execute("INSERT INTO game_character(id, name) VALUES (" + CHARACTER_ID + ", 'HeroL070')");
      stmt.execute(
          "CREATE TABLE ClassInfo("
              + "row_id INTEGER PRIMARY KEY,"
              + "ClassType TEXT NOT NULL,"
              + "EquipCategories TEXT NOT NULL)");
      stmt.execute(
          "INSERT INTO ClassInfo(row_id, ClassType, EquipCategories)"
              + " VALUES (1, '1', 'AVATAR_HEAD|AVATAR_COAT|PET_COMMON')");
      stmt.execute(
          "CREATE TABLE inventory_tab_map("
              + "tab_value INTEGER NOT NULL,"
              + "scope TEXT NOT NULL,"
              + "code TEXT NOT NULL)");
      stmt.execute(
          "INSERT INTO inventory_tab_map(tab_value, scope, code)"
              + " VALUES (4, 'AVATAR', 'AVATAR_TAB'), (5, 'PET', 'PET_TAB')");
      stmt.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "tab INTEGER NOT NULL DEFAULT 4,"
              + "slot_index INTEGER NOT NULL DEFAULT -1,"
              + "slot_key INTEGER NOT NULL DEFAULT 0,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER DEFAULT 0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "option_choice TEXT,"
              + "grade TEXT DEFAULT 'HIGH',"
              + "durability REAL DEFAULT 100.0,"
              + "equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0"
              + expireCol
              + ")");
      stmt.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY,"
              + "Id TEXT NOT NULL,"
              + "EquipInfo_EquipPart TEXT NOT NULL DEFAULT 'HEAD',"
              + "EquipInfo_EquipCategory TEXT NOT NULL DEFAULT 'AVATAR_HEAD',"
              + "EquipInfo_LimitLevel TEXT NOT NULL DEFAULT '(1,70)',"
              + "StatusCondition_key TEXT NOT NULL DEFAULT '',"
              + "InventoryTab TEXT NOT NULL DEFAULT 'AVATAR_TAB',"
              + "EquipInfo_PetInfoId TEXT,"
              + "EquipInfo_EquipmentSetInfoId TEXT,"
              + "EquipInfo_Status_key TEXT,"
              + "EquipInfo_Status_value TEXT)");
      stmt.execute(
          "CREATE TABLE p3_worn("
              + "character_id INTEGER NOT NULL,"
              + "tab INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL,"
              + "instance INTEGER NOT NULL UNIQUE,"
              + "visible INTEGER NOT NULL DEFAULT 1,"
              + "PRIMARY KEY(character_id,tab,slot))");
      stmt.execute(
          "CREATE TABLE p4_avatar_visibility("
              + "character_id INTEGER NOT NULL,"
              + "tab INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL,"
              + "visible INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id,tab,slot))");
    }
  }

  private static void insertItemInfo(
      Database db, long rowId, String itemId, String petInfoId, String setInfoId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO ItemInfo(row_id,Id,EquipInfo_PetInfoId,EquipInfo_EquipmentSetInfoId,"
                    + "EquipInfo_Status_key,EquipInfo_Status_value) VALUES (?,?,?,?,?,?)")) {
      ps.setLong(1, rowId);
      ps.setString(2, itemId);
      ps.setString(3, petInfoId);
      ps.setString(4, setInfoId);
      ps.setString(5, "AttackPower");
      ps.setString(6, "10");
      ps.executeUpdate();
    }
  }

  private static long insertInventoryItem(
      Database db,
      long characterId,
      long itemRowId,
      String itemId,
      int equipped,
      long serialLo,
      long serialHi,
      int enhanceLevel,
      String expireTime)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,item_serial,item_serial_hi,item_id,"
                    + "item_row_id,equipped,enhance_level,expire_time) VALUES (?,?,?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, characterId);
      ps.setLong(2, serialLo);
      ps.setLong(3, serialHi);
      ps.setString(4, itemId);
      ps.setLong(5, itemRowId);
      ps.setInt(6, equipped);
      ps.setInt(7, enhanceLevel);
      ps.setString(8, expireTime);
      ps.executeUpdate();
      try (var keys = ps.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new IllegalStateException("Missing generated key");
        }
        return keys.getLong(1);
      }
    }
  }

  private static long insertInventoryItemWithoutExpire(
      Database db,
      long characterId,
      long itemRowId,
      String itemId,
      int equipped,
      long serialLo,
      long serialHi)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,item_serial,item_serial_hi,item_id,"
                    + "item_row_id,equipped) VALUES (?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, characterId);
      ps.setLong(2, serialLo);
      ps.setLong(3, serialHi);
      ps.setString(4, itemId);
      ps.setLong(5, itemRowId);
      ps.setInt(6, equipped);
      ps.executeUpdate();
      try (var keys = ps.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new IllegalStateException("Missing generated key");
        }
        return keys.getLong(1);
      }
    }
  }

  private static long insertBagInventoryItem(
      Database db,
      long characterId,
      long itemRowId,
      String itemId,
      int bagTab,
      int bagSlot,
      long serialLo,
      long serialHi,
      String expireTime)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,tab,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,stack_count,equipped,expire_time)"
                    + " VALUES (?,?,?,?,?,?,?,1,0,?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, characterId);
      ps.setInt(2, bagTab);
      ps.setInt(3, bagSlot);
      ps.setLong(4, serialLo);
      ps.setLong(5, serialHi);
      ps.setString(6, itemId);
      ps.setLong(7, itemRowId);
      ps.setString(8, expireTime);
      ps.executeUpdate();
      try (var keys = ps.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new IllegalStateException("Missing generated key");
        }
        return keys.getLong(1);
      }
    }
  }

  private static void insertP3Worn(
      Database db, long characterId, int tab, int slot, long instance, int visible)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES (?,?,?,?,?)")) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setLong(4, instance);
      ps.setInt(5, visible);
      ps.executeUpdate();
    }
  }

  private static void insertVisibilityOverride(
      Database db, long characterId, int tab, int slot, int visible) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p4_avatar_visibility(character_id,tab,slot,visible) VALUES (?,?,?,?)")) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setInt(4, visible);
      ps.executeUpdate();
    }
  }

  private static int countRows(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        var rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void assertWornEntry(
      Phase3Gear.Worn actual,
      int expectedTab,
      int expectedSlot,
      long expectedInstance,
      String expectedId,
      long expectedSerial,
      boolean expectedVisible) {
    assertEquals(expectedTab, actual.tab(), "tab mismatch for " + expectedId);
    assertEquals(expectedSlot, actual.slot(), "slot mismatch for " + expectedId);
    assertEquals(expectedInstance, actual.instance(), "instance mismatch for " + expectedId);
    assertEquals(expectedId, actual.id(), "item id mismatch");
    assertEquals(expectedSerial, actual.serial(), "64-bit serial mismatch for " + expectedId);
    assertEquals(expectedVisible, actual.visible(), "visibility mismatch for " + expectedId);
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " | expected=" + expected + ", actual=" + actual);
    }
  }

  private static void deleteDirectoryRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
