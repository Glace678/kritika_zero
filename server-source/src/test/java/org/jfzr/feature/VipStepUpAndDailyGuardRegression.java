// 【职责】验证 0xA2CB VIP 升阶同步抬升积分门槛、读侧立即生效与每日结算阶梯单调不降且不误跳阶。
// 【上下游】基于完整 FeatureSchema 与 DirectPurchaseMigration 临时库，走 P12WaveRouter 与 FeatureLedger 真实入口。
// 【线程模型与不变量】单测独占临时 SQLite；升阶不伪造会员期限，跨日结算绝不回退或错误跳级。
// 【安全修改指南】编译后直接运行 org.jfzr.feature.VipStepUpAndDailyGuardRegression，退出前清理临时库。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Arrays;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class VipStepUpAndDailyGuardRegression {
  private static final int[] STEP_UP_OIDS = {
    104100501, 104100502, 104100503, 104100504, 121002688
  };
  private static final int[] EXPECTED_STEPS = {2, 3, 4, 5, 6};
  private static final long[] EXPECTED_MIN_POINTS = {200L, 1200L, 2800L, 4800L, 5400L};
  private static final int[] EXPECTED_LEVELS = {4, 7, 10, 13, 14};
  private static final String[] EXPECTED_TIERS = {"SILVER", "GOLD", "DIAMOND", "MASTER", "BARON"};

  private VipStepUpAndDailyGuardRegression() {}

  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session session = new Session("vip-step-guard-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static void buyVipStepUp(Database db, Session actor, int oidProduct) {
    byte[] body = new PacketWriter().u32(oidProduct).toByteArray();
    boolean handled =
        P12WaveRouter.dispatch(
            db, actor, new Packet(P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, body), packet -> {});
    expect(handled, "expected P12WaveRouter to handle 0xA2CB oid=" + oidProduct);
  }

  private static void seedAccounts(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id, login, cash_point, banned) VALUES"
              + " (1, 'Alice', 200000, 0),"
              + " (2, 'Bob', 200000, 0),"
              + " (3, 'Carol', 200000, 0),"
              + " (4, 'Dave', 200000, 0)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level) VALUES"
              + " (101, 1, 0, 'Alice', 1, 60),"
              + " (102, 2, 0, 'Bob', 1, 60),"
              + " (103, 3, 0, 'Carol', 1, 60),"
              + " (104, 4, 0, 'Dave', 1, 60)");
      st.execute(
          "INSERT INTO account_vip(account_id, vip_point, vip_step, membership_expire) VALUES"
              + " (1, 0, 1, '2099-12-31 23:59:59'),"
              + " (2, 0, 1, '2099-12-31 23:59:59'),"
              + " (4, 0, 3, '2099-12-31 23:59:59')");
    }
  }

  private static void verifyScenarioAImmediateEffects(
      Database db, FeatureDb featureDb, VipEffectsDao effectsDao) {
    Session alice = makeSession(101, 1L, "Alice");
    for (int i = 0; i < STEP_UP_OIDS.length; i++) {
      buyVipStepUp(db, alice, STEP_UP_OIDS[i]);
      var vip = featureDb.vip(1L);
      expect(
          vip.step() == EXPECTED_STEPS[i],
          "expected vip_step=" + EXPECTED_STEPS[i] + ", got " + vip.step());
      expect(
          vip.point() >= EXPECTED_MIN_POINTS[i],
          "expected vip_point>=" + EXPECTED_MIN_POINTS[i] + ", got " + vip.point());
      VipEffectsDao.Active active = effectsDao.activeForCharacter(101L);
      expect(active.membership(), "expected active membership for Alice at tier " + EXPECTED_TIERS[i]);
      expect(
          active.level() == EXPECTED_LEVELS[i] && EXPECTED_TIERS[i].equals(active.step()),
          "expected VipEffectsDao (" + EXPECTED_LEVELS[i] + "," + EXPECTED_TIERS[i]
              + "), got (" + active.level() + "," + active.step() + ")");
      String[] rule = featureDb.vipRuleFor(vip.point());
      String[] expectedRule = {String.valueOf(EXPECTED_LEVELS[i]), EXPECTED_TIERS[i], "1"};
      expect(
          Arrays.equals(rule, expectedRule),
          "expected vipRuleFor " + Arrays.toString(expectedRule) + ", got " + Arrays.toString(rule));
    }
  }

  private static void verifyScenarioBDailyGuardAndNoSkip(Database db, FeatureDb featureDb)
      throws Exception {
    Session bob = makeSession(102, 2L, "Bob");
    buyVipStepUp(db, bob, 104100501);
    LocalDateTime day1 = LocalDateTime.of(2026, 3, 1, 12, 0);
    LocalDateTime day2 = LocalDateTime.of(2026, 3, 2, 12, 0);
    try (Connection conn = db.open()) {
      expect(FeatureLedger.dailyVipInTxn(conn, 2L, day1), "day1 dailyVipInTxn should grant for Bob");
    }
    var afterSilverDaily = featureDb.vip(2L);
    expect(
        afterSilverDaily.point() == 210L && afterSilverDaily.step() == 2,
        "expected Bob after SILVER daily grant (210, 2), got ("
            + afterSilverDaily.point() + ", " + afterSilverDaily.step() + ")");

    buyVipStepUp(db, bob, 104100502);
    try (Connection conn = db.open()) {
      expect(FeatureLedger.dailyVipInTxn(conn, 2L, day2), "day2 dailyVipInTxn should grant for Bob");
    }
    var afterGoldDaily = featureDb.vip(2L);
    expect(
        afterGoldDaily.point() == 1210L && afterGoldDaily.step() == 3,
        "expected Bob after GOLD daily grant (1210, 3) without jumping to 5, got ("
            + afterGoldDaily.point() + ", " + afterGoldDaily.step() + ")");

    buyVipStepUp(db, bob, 104100503);
    var afterDiamond = featureDb.vip(2L);
    expect(
        afterDiamond.step() == 4 && afterDiamond.point() == 2800L,
        "expected Bob after DIAMOND step-up (2800, 4), got ("
            + afterDiamond.point() + ", " + afterDiamond.step() + ")");

    try (Connection conn = db.open()) {
      expect(FeatureLedger.dailyVipInTxn(conn, 4L, day1), "day1 dailyVipInTxn should grant for legacy Dave");
    }
    var legacyDave = featureDb.vip(4L);
    expect(
        legacyDave.point() == 10L && legacyDave.step() == 3,
        "expected legacy low-point GOLD Dave preserved at (10, 3), got ("
            + legacyDave.point() + ", " + legacyDave.step() + ")");
  }

  private static void verifyScenarioCFailClosedWithoutMembership(
      Database db, FeatureDb featureDb, VipEffectsDao effectsDao) throws Exception {
    Session carol = makeSession(103, 3L, "Carol");
    buyVipStepUp(db, carol, 104100501);
    var carolVip = featureDb.vip(3L);
    expect(
        carolVip.step() == 2 && carolVip.point() == 200L,
        "expected Carol (200, 2), got (" + carolVip.point() + ", " + carolVip.step() + ")");
    expect(
        carolVip.membershipExpire() == null || carolVip.membershipExpire().isBlank(),
        "step-up must not forge membership_expire, got " + carolVip.membershipExpire());
    VipEffectsDao.Active active = effectsDao.activeForCharacter(103L);
    expect(!active.membership(), "expected fail-closed VipEffectsDao.membership()==false for Carol");
    try (Connection conn = db.open()) {
      expect(
          !CashShopCatalogPolicy.hasActiveVip(conn, 3L, LocalDateTime.of(2026, 3, 1, 12, 0)),
          "expected CashShopCatalogPolicy.hasActiveVip==false for Carol");
    }
  }

  private static void seedBaseTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
              + " tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + " enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT,"
              + " base_spent INTEGER NOT NULL DEFAULT 0,"
              + " membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1,"
              + " novice INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER PRIMARY KEY)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT, src_file TEXT,"
              + " EquipInfo_EquipPart TEXT, Grade TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS CashOptionTable("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, CashOptionId TEXT, Item_row_id INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemPackageInfo(Id TEXT)");
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDb = Files.createTempFile("vip-step-up-daily-guard-", ".db");
    try (Database db = new Database(tempDb.toString())) {
      try {
        db.applySchema();
        seedBaseTables(db);
        FeatureSchema.apply(db);
        DirectPurchaseMigration.apply(db);
        seedAccounts(db);
        FeatureDb featureDb = new FeatureDb(db);
        VipEffectsDao effectsDao = new VipEffectsDao(db);
        verifyScenarioAImmediateEffects(db, featureDb, effectsDao);
        verifyScenarioBDailyGuardAndNoSkip(db, featureDb);
        verifyScenarioCFailClosedWithoutMembership(db, featureDb, effectsDao);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(tempDb);
    }
    System.out.println(
        "PASS VIP step-up point threshold sync, immediate tier effects, monotonic daily guard, and fail-closed membership");
  }
}
