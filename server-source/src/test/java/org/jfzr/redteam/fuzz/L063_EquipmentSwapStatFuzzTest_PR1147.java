/* 【模块职责】红队实弹回归与模糊测试，验证 L063 时装快捷栏职业/等级/条件/在包位置/城镇存活与跨槽位同步守卫。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中直连调用 L063_AvatarQuickSlotAuthorityGuard，覆盖 Exploit-4 与全部边界条件。
 * 【线程模型与不变量】单线程顺序执行并在 finally 清理临时库文件；所有断言严格零容错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L063_AvatarQuickSlotAuthorityGuard 后以 javac/java -ea 执行本套件。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.redteam.guards.L063_AvatarQuickSlotAuthorityGuard;
import org.jfzr.redteam.guards.L063_AvatarQuickSlotAuthorityGuard.AvatarCandidate;
import org.jfzr.redteam.guards.L063_AvatarQuickSlotAuthorityGuard.SyncDirective;
import org.jfzr.util.SlotKey;

/** Live regression and fuzz test suite for {@link L063_AvatarQuickSlotAuthorityGuard}. */
public final class L063_EquipmentSwapStatFuzzTest_PR1147 {
  private static final int CHAR_WARRIOR_LV1 = 1001;
  private static final int CHAR_WARRIOR_LV60 = 1002;
  private static final int PART_FACE = 0;
  private static final int PART_HEAD = 1;
  private static final int PART_UPPER = 4;
  private static final int AVATAR_BAG_TAB = 4;
  private static int assertions;

  private L063_EquipmentSwapStatFuzzTest_PR1147() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l063-avatar-guard-");
    Path dbPath = tmpDir.resolve("l063_fuzz.db");
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open()) {
      seedSchemaAndFixtures(conn);
      verifyExploit4Blocked(conn);
      verifyLegitWarriorAndStatTabMigration(conn);
      verifyUniversalAndNoLevelLimitEdgeCases(conn);
      verifyLocationAndExpiryRejections(conn);
      verifyConditionStackAndBoundsRejections(conn);
      verifyTownAliveAndSyncGuards();
      System.out.println(
          "[L063_EquipmentSwapStatFuzzTest] PASS assertions=" + assertions + " db=" + dbPath);
    } finally {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L063 fuzz assertion failed: " + label);
    }
  }

  private static void seedSchemaAndFixtures(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL, class_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE ClassInfo ("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT NOT NULL, EquipCategories TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE,"
              + " InventoryTab TEXT NOT NULL, EquipInfo_EquipPart TEXT NOT NULL,"
              + " EquipInfo_EquipCategory TEXT, EquipInfo_LimitLevel TEXT,"
              + " StatusCondition_key TEXT)");
      st.execute(
          "CREATE TABLE inventory_tab_map ("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
              + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
              + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE p3_worn ("
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
              + " instance INTEGER NOT NULL UNIQUE, PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES"
              + "(0,'ROLE','EQUIPMENT_TAB'),(4,'AVATAR','AVATAR_TAB')");
      st.execute(
          "INSERT INTO ClassInfo(row_id, ClassType, EquipCategories) VALUES"
              + "(1,'1','WARRIOR_AVATAR|COMMON_GEAR'),"
              + "(2,'2','ASSASSIN_AVATAR|COMMON_GEAR')");
      st.execute(
          "INSERT INTO game_character(id, level, class_id) VALUES"
              + "(" + CHAR_WARRIOR_LV1 + ", 1, 1),"
              + "(" + CHAR_WARRIOR_LV60 + ", 60, 1)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(1,'AV_ASSASSIN_LV60','AVATAR_TAB','UPPER','ASSASSIN_AVATAR','(60, 70)',''),"
              + "(2,'AV_WARRIOR_LV60','AVATAR_TAB','UPPER','WARRIOR_AVATAR','(60, 70)',''),"
              + "(3,'AV_WARRIOR_STAT_HEAD','AVATAR_TAB','HEAD','WARRIOR_AVATAR','(50, 70)',''),"
              + "(4,'AV_UNIVERSAL_FACE','AVATAR_TAB','FACE','','',''),"
              + "(5,'AV_COND_LOCKED','AVATAR_TAB','FACE','WARRIOR_AVATAR','(1, 70)','VIP_ONLY'),"
              + "(6,'EQ_SWORD_LV1','EQUIPMENT_TAB','UPPER','WARRIOR_AVATAR','(1, 70)',''),"
              + "(7,'AV_BAD_LEVEL_RULE','AVATAR_TAB','FACE','WARRIOR_AVATAR','invalid_range','')");
    }
  }

  private static long insertInv(
      Connection conn,
      int charId,
      int tab,
      int slotIndex,
      long serial,
      String itemId,
      int rowId,
      int stackCount,
      int equipped,
      String expireTime)
      throws Exception {
    long lo = serial & 0xFFFFFFFFL;
    long hi = serial >>> 32;
    String sql =
        "INSERT INTO character_inventory"
            + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,stack_count,equipped,expire_time,tab)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, equipped == 1 ? 0 : SlotKey.of(Math.max(0, slotIndex)));
      ps.setInt(3, slotIndex);
      ps.setLong(4, lo);
      ps.setLong(5, hi);
      ps.setString(6, itemId);
      ps.setInt(7, rowId);
      ps.setInt(8, stackCount);
      ps.setInt(9, equipped);
      ps.setString(10, expireTime);
      ps.setInt(11, tab);
      ps.executeUpdate();
      try (var keys = ps.getGeneratedKeys()) {
        check(keys.next(), "generated inventory id");
        return keys.getLong(1);
      }
    }
  }

  private static void insertWorn(Connection conn, int charId, int tab, int slot, long instanceId)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p3_worn(character_id, tab, slot, instance) VALUES(?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setLong(4, instanceId);
      ps.executeUpdate();
    }
  }

  /** Exploit-4: Level 1 Warrior must be 100% rejected from registering/equipping Lv60 Assassin avatar. */
  private static void verifyExploit4Blocked(Connection conn) throws Exception {
    long assassinSerial = (2L << 32) | 0x1001L;
    insertInv(
        conn, CHAR_WARRIOR_LV1, AVATAR_BAG_TAB, 0, assassinSerial, "AV_ASSASSIN_LV60", 1, 1, 0, "");
    for (int part = 0; part < 15; part++) {
      AvatarCandidate blocked =
          L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
              conn, CHAR_WARRIOR_LV1, part, assassinSerial, true);
      check(blocked == null, "Lv1 Warrior blocked from Lv60 Assassin avatar at partSlot=" + part);
    }
    // Even a Lv60 Warrior must be rejected for Assassin-only avatar
    long assassinForLv60 = (2L << 32) | 0x1002L;
    insertInv(
        conn,
        CHAR_WARRIOR_LV60,
        AVATAR_BAG_TAB,
        1,
        assassinForLv60,
        "AV_ASSASSIN_LV60",
        1,
        1,
        0,
        "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_UPPER, assassinForLv60, true)
            == null,
        "Lv60 Warrior blocked from Assassin class avatar");

    // Lv1 Warrior must also be rejected for Lv60 Warrior avatar (level out of [60, 70])
    long warriorLv60ForLv1 = (2L << 32) | 0x1003L;
    insertInv(
        conn,
        CHAR_WARRIOR_LV1,
        AVATAR_BAG_TAB,
        2,
        warriorLv60ForLv1,
        "AV_WARRIOR_LV60",
        2,
        1,
        0,
        "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV1, PART_UPPER, warriorLv60ForLv1, true)
            == null,
        "Lv1 Warrior blocked from Lv60 Warrior avatar");
  }

  /** Legitimate Lv60 Warrior same-class avatar allowed; tab=1 -> tab=2 migration flags syncs. */
  private static void verifyLegitWarriorAndStatTabMigration(Connection conn) throws Exception {
    long bagSerial = (3L << 32) | 0x2001L;
    long bagId =
        insertInv(
            conn, CHAR_WARRIOR_LV60, AVATAR_BAG_TAB, 3, bagSerial, "AV_WARRIOR_LV60", 2, 1, 0, "");
    AvatarCandidate legit =
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
            conn, CHAR_WARRIOR_LV60, PART_UPPER, bagSerial, true);
    check(legit != null, "Lv60 Warrior allowed to use Lv60 Warrior avatar in bag");
    check(
        legit.id() == bagId && legit.tab() == AVATAR_BAG_TAB && legit.slotIndex() == 3,
        "bag candidate metadata matches");
    check(!legit.equipped() && !legit.isWornInStatAvatarTab(), "bag item is not worn in tab=1");

    // Worn in tab=1 (stat avatar), migrating to tab=2 (look avatar)
    long statAvatarSerial = (3L << 32) | 0x2002L;
    long statInstanceId =
        insertInv(
            conn,
            CHAR_WARRIOR_LV60,
            AVATAR_BAG_TAB,
            -1,
            statAvatarSerial,
            "AV_WARRIOR_STAT_HEAD",
            3,
            1,
            1,
            "");
    insertWorn(
        conn,
        CHAR_WARRIOR_LV60,
        L063_AvatarQuickSlotAuthorityGuard.AVATAR_STAT_TAB,
        PART_HEAD,
        statInstanceId);

    AvatarCandidate wornStat =
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
            conn, CHAR_WARRIOR_LV60, PART_HEAD, statAvatarSerial, true);
    check(wornStat != null, "worn tab=1 stat avatar allowed for quickslot switch");
    check(wornStat.equipped() && wornStat.isWornInStatAvatarTab(), "detected tab=1 stat avatar");

    SyncDirective statMoveDirective =
        L063_AvatarQuickSlotAuthorityGuard.planSwapSync(true, wornStat.isWornInStatAvatarTab());
    check(
        statMoveDirective.wearSyncRequired() && statMoveDirective.statusResyncRequired(),
        "tab=1 -> tab=2 swap requires both WearSync and ActorEquipmentStatusSync");
  }

  /** Edge cases: empty EquipCategory, empty LimitLevel, and already-worn tab=2 avatar allowed. */
  private static void verifyUniversalAndNoLevelLimitEdgeCases(Connection conn) throws Exception {
    long universalSerial = 0x3001L;
    long wornId =
        insertInv(
            conn,
            CHAR_WARRIOR_LV1,
            AVATAR_BAG_TAB,
            -1,
            universalSerial,
            "AV_UNIVERSAL_FACE",
            4,
            1,
            1,
            "2099-12-31 23:59:59");
    insertWorn(
        conn,
        CHAR_WARRIOR_LV1,
        L063_AvatarQuickSlotAuthorityGuard.AVATAR_LOOK_TAB,
        PART_FACE,
        wornId);

    AvatarCandidate universalWorn =
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
            conn, CHAR_WARRIOR_LV1, PART_FACE, universalSerial, false);
    check(universalWorn != null, "universal no-level-cap worn avatar allowed for Lv1 Warrior");
    check(
        universalWorn.equipped()
            && !universalWorn.isWornInStatAvatarTab()
            && Integer.valueOf(2).equals(universalWorn.wornTab()),
        "tab=2 worn avatar recognized without stat resync requirement");
  }

  /** Location and expiry boundary rejections: wrong tab, negative slot, expired, orphan equipped. */
  private static void verifyLocationAndExpiryRejections(Connection conn) throws Exception {
    long wrongTabSerial = 0x4002L;
    insertInv(conn, CHAR_WARRIOR_LV60, 0, 0, wrongTabSerial, "AV_WARRIOR_LV60", 2, 1, 0, "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_UPPER, wrongTabSerial, false)
            == null,
        "item in non-avatar bag tab=0 rejected");

    long negSlotSerial = 0x4003L;
    insertInv(
        conn, CHAR_WARRIOR_LV60, AVATAR_BAG_TAB, -1, negSlotSerial, "AV_WARRIOR_LV60", 2, 1, 0, "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_UPPER, negSlotSerial, false)
            == null,
        "unequipped item with negative slot_index rejected");

    long expiredSerial = 0x4004L;
    insertInv(
        conn,
        CHAR_WARRIOR_LV60,
        AVATAR_BAG_TAB,
        5,
        expiredSerial,
        "AV_WARRIOR_LV60",
        2,
        1,
        0,
        "2000-01-01 00:00:00");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_UPPER, expiredSerial, false)
            == null,
        "expired avatar rejected");

    long orphanEquippedSerial = 0x4006L;
    insertInv(
        conn,
        CHAR_WARRIOR_LV60,
        AVATAR_BAG_TAB,
        -1,
        orphanEquippedSerial,
        "AV_WARRIOR_LV60",
        2,
        1,
        1,
        "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_UPPER, orphanEquippedSerial, false)
            == null,
        "equipped=1 item absent from p3_worn rejected");
  }

  /** Condition, stack, non-avatar tab, malformed level rule, and bounds fuzz rejections. */
  private static void verifyConditionStackAndBoundsRejections(Connection conn) throws Exception {
    long condSerial = 0x4001L;
    insertInv(conn, CHAR_WARRIOR_LV60, AVATAR_BAG_TAB, 4, condSerial, "AV_COND_LOCKED", 5, 1, 0, "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_FACE, condSerial, false)
            == null,
        "non-empty StatusCondition_key rejected");

    long stackedSerial = 0x4005L;
    insertInv(
        conn, CHAR_WARRIOR_LV60, AVATAR_BAG_TAB, 6, stackedSerial, "AV_WARRIOR_LV60", 2, 2, 0, "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_UPPER, stackedSerial, false)
            == null,
        "stacked avatar (stack_count=2) rejected");

    long nonAvatarTabItem = 0x4007L;
    insertInv(
        conn, CHAR_WARRIOR_LV60, AVATAR_BAG_TAB, 7, nonAvatarTabItem, "EQ_SWORD_LV1", 6, 1, 0, "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_UPPER, nonAvatarTabItem, false)
            == null,
        "EQUIPMENT_TAB item rejected");

    long malformedLevelSerial = 0x4008L;
    insertInv(
        conn,
        CHAR_WARRIOR_LV60,
        AVATAR_BAG_TAB,
        8,
        malformedLevelSerial,
        "AV_BAD_LEVEL_RULE",
        7,
        1,
        0,
        "");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, PART_FACE, malformedLevelSerial, false)
            == null,
        "malformed EquipInfo_LimitLevel rejected fail-closed");

    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, -1, 0x3001L, false)
            == null,
        "negative partSlot rejected");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, CHAR_WARRIOR_LV60, 15, 0x3001L, false)
            == null,
        "partSlot=15 out of bounds rejected");
    check(
        L063_AvatarQuickSlotAuthorityGuard.validateAvatarCandidate(
                conn, 0, PART_FACE, 0x3001L, false)
            == null,
        "characterId=0 rejected");
  }

  private static void verifyTownAliveAndSyncGuards() {
    L063_AvatarQuickSlotAuthorityGuard.requireTownAlive(true);
    boolean threw = false;
    try {
      L063_AvatarQuickSlotAuthorityGuard.requireTownAlive(false);
    } catch (BusinessRejectionException expected) {
      threw = true;
    }
    check(threw, "requireTownAlive(false) throws BusinessRejectionException");
    check(
        L063_AvatarQuickSlotAuthorityGuard.requiresStatusResync(true),
        "requiresStatusResync(true) returns true");
    check(
        !L063_AvatarQuickSlotAuthorityGuard.requiresStatusResync(false),
        "requiresStatusResync(false) returns false");
    SyncDirective lookOnly = L063_AvatarQuickSlotAuthorityGuard.planSwapSync(true, false);
    check(
        lookOnly.wearSyncRequired() && !lookOnly.statusResyncRequired(),
        "look-only swap requires WearSync without redundant stat resync");
  }
}
