/* 【模块职责】L142 旧版专属点数原子迁移、损坏行失败关闭与装备槽权威过滤回归测试。
 * 【上游入口与下游输出】在隔离临时 SQLite 库调用 AbilityLedger 与 P12WaveRouter 验证边界守卫。
 * 【线程模型与不变量】单测独立临时库与批引擎，结束后彻底清理临时文件；绝不访问已有角色库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main。
 */

package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.progression.social.AbilityLedger.EquippedAbility;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class L142AbilityEdgeGuardHardeningTest {
  private static final long ACCOUNT_ID = 4294967501L;
  private static final int OP_UPGRADE = P12ProgressionMiscService.OP_UPGRADE_ABILITY;
  private static final int OP_EQUIP = P12ProgressionMiscService.OP_EQUIP_ABILITIES;
  private static final String EFFECT_ATK = "AtkBoost";
  private static final String EFFECT_CRIT = "CritBoost";

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;

  private L142AbilityEdgeGuardHardeningTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(4294967501,'L142Edge')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(301,4294967501,0,'LegacySolo',60),(302,4294967501,1,'LegacyMerge',60),"
          + "(303,4294967501,2,'LegacyBad',60),(304,4294967501,3,'CorruptPts',60),"
          + "(305,4294967501,4,'CorruptLvl',60),(306,4294967501,5,'GhostEquip',60),"
          + "(307,4294967501,6,'ZeroValid',60)");
    }
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private static Session actor(int characterId) {
    Session session = new Session("l142-edge-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(ACCOUNT_ID);
    session.account("L142Edge");
    session.playerSerial(characterId + 2000);
    return session;
  }

  private long queryLong(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getLong(1);
    }
  }

  private String queryString(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private void execSql(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private boolean claimExists(int characterId, String claimKey) throws Exception {
    String sql = "SELECT count(*) FROM p12_progression_state WHERE character_id=? AND state_key=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, "ability_point_claim:" + claimKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  private void expectRejected(Runnable action, String context) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks.incrementAndGet();
      return;
    }
    throw new AssertionError(context + ": expected BusinessRejectionException");
  }

  private void verifyLegacyPointsMigratedOnPoolGrant() throws Exception {
    // 角色 301：存在旧版 (ability_points, AtkBoost, 5)，领取 3 点通用点后应迁移为 ability_points:AtkBoost=5 且 POOL=3。
    dao.upsertProgressionState(301, AbilityLedger.POINTS_POOL_KEY, EFFECT_ATK, 5);
    int pool = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 301, 3, 10, "legacy_mig_1"));
    check(pool == 3, "expected pool=3 after grant, got " + pool);
    check(
        AbilityLedger.POINTS_POOL_VALUE.equals(queryString(
            "SELECT state_value FROM p12_progression_state "
                + "WHERE character_id=301 AND state_key='ability_points'")),
        "ability_points row must be converted to POOL");
    check(
        queryLong("SELECT level_value FROM p12_progression_state "
            + "WHERE character_id=301 AND state_key='ability_points:AtkBoost'") == 5L,
        "legacy effect points must be migrated to ability_points:AtkBoost=5");

    // 后续消耗应可完整使用 3 点 POOL + 5 点专属点 = 8 级，总点严格守恒。
    Session hero = actor(301);
    for (int expectedLevel = 1; expectedLevel <= 8; expectedLevel++) {
      List<Packet> emitted = new ArrayList<>();
      boolean handled = P12WaveRouter.dispatch(
          db, hero, new Packet(OP_UPGRADE, RoleListBuilder.wstr(EFFECT_ATK)), emitted::add);
      check(handled && emitted.size() == 1, "upgrade dispatch failed at level " + expectedLevel);
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(OP_UPGRADE), emitted.getFirst().body());
      check(((Number) decoded.get("Result")).intValue() == 0, "upgrade rejected at " + expectedLevel);
      check(((Number) decoded.get("Level")).intValue() == expectedLevel,
          "expected level " + expectedLevel + ", got " + decoded.get("Level"));
    }
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=301 AND state_key='ability_points'") == 0L,
        "POOL must be exhausted to 0");
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=301 AND state_key='ability_points:AtkBoost'") == 0L,
        "migrated ability_points:AtkBoost must be exhausted to 0");
  }

  private void verifyLegacyPointsMergeAndOverflowRollback() throws Exception {
    // 角色 302：同时存在旧版 (ability_points, AtkBoost, 5) 与新版 (ability_points:AtkBoost, AtkBoost, 3)，合并为 8。
    dao.upsertProgressionState(302, AbilityLedger.POINTS_POOL_KEY, EFFECT_ATK, 5);
    dao.upsertProgressionState(302, "ability_points:" + EFFECT_ATK, EFFECT_ATK, 3);
    int pool = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 302, 2, 20, "legacy_merge_1"));
    check(pool == 2, "expected pool=2 after merge grant, got " + pool);
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=302 AND state_key='ability_points:AtkBoost'") == 8L,
        "legacy 5 + existing 3 must merge to 8 instead of overwriting");

    // 合并溢出（Integer.MAX_VALUE - 2 + 5）必须拒绝并回滚，旧行与目标行保持原状。
    dao.upsertProgressionState(302, AbilityLedger.POINTS_POOL_KEY, EFFECT_ATK, 5);
    dao.upsertProgressionState(302, "ability_points:" + EFFECT_ATK, EFFECT_ATK, Integer.MAX_VALUE - 2);
    Method creditMethod = AbilityLedger.class.getDeclaredMethod(
        "creditPoolPoints", Connection.class, int.class, int.class, long.class);
    creditMethod.setAccessible(true);
    expectRejected(() -> dao.runAtomic(true, conn -> {
      try {
        return (int) creditMethod.invoke(null, conn, 302, 1, System.currentTimeMillis());
      } catch (InvocationTargetException wrapped) {
        if (wrapped.getCause() instanceof BusinessRejectionException rejected) {
          throw rejected;
        }
        throw new RuntimeException(wrapped.getCause());
      } catch (Exception other) {
        throw new RuntimeException(other);
      }
    }), "legacy merge overflow");
    check(EFFECT_ATK.equals(queryString("SELECT state_value FROM p12_progression_state "
        + "WHERE character_id=302 AND state_key='ability_points'")),
        "rolled-back overflow must keep legacy ability_points state_value");
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=302 AND state_key='ability_points:AtkBoost'") == Integer.MAX_VALUE - 2,
        "rolled-back overflow must keep target effect points unchanged");
  }

  private void verifyInvalidLegacyEffectIdFailsClosed() throws Exception {
    // 角色 303：旧版 ability_points 的 state_value 非法时直接失败关闭回滚，不消费 claimKey。
    dao.upsertProgressionState(303, AbilityLedger.POINTS_POOL_KEY, "bad;id!", 4);
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 303, 2, 10, "legacy_bad_id")),
        "invalid legacy effectId");
    check(!claimExists(303, "legacy_bad_id"), "failed legacy migration must not consume claimKey");
    check("bad;id!".equals(queryString("SELECT state_value FROM p12_progression_state "
        + "WHERE character_id=303 AND state_key='ability_points'")),
        "invalid legacy row must remain untouched after rollback");
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=303 AND state_key='ability_points'") == 4L,
        "invalid legacy row value must remain 4 after rollback");
  }

  private void verifyCorruptedSpendablePointsRejected() throws Exception {
    // 角色 304：负值、非整型、超 Int.MAX 的 ability_points:<effectId> 均必须拒绝且不消费 claimKey。
    dao.upsertProgressionState(304, "ability_points:" + EFFECT_ATK, EFFECT_ATK, -3);
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 304, 2, 10, "corrupt_pts_neg")),
        "negative ability_points:<effectId>");
    check(!claimExists(304, "corrupt_pts_neg"), "negative effect points must not consume claimKey");

    // 直连 auto-commit 也不得消费 claimKey。
    try (Connection conn = db.open()) {
      expectRejected(() -> {
        try {
          AbilityLedger.grantAbilityPoints(conn, 304, 2, 10, "corrupt_pts_neg_auto");
        } catch (BusinessRejectionException rejected) {
          throw rejected;
        } catch (Exception other) {
          throw new RuntimeException(other);
        }
      }, "negative ability_points:<effectId> auto-commit");
    }
    check(!claimExists(304, "corrupt_pts_neg_auto"),
        "auto-commit negative effect points must not consume claimKey");

    execSql("UPDATE p12_progression_state SET level_value='not_an_int' "
        + "WHERE character_id=304 AND state_key='ability_points:AtkBoost'");
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 304, 2, 10, "corrupt_pts_text")),
        "non-integer ability_points:<effectId>");
    check(!claimExists(304, "corrupt_pts_text"), "text effect points must not consume claimKey");

    execSql("UPDATE p12_progression_state SET level_value=2147483648 "
        + "WHERE character_id=304 AND state_key='ability_points:AtkBoost'");
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 304, 2, 10, "corrupt_pts_high")),
        "overflow ability_points:<effectId>");
    check(!claimExists(304, "corrupt_pts_high"), "overflow effect points must not consume claimKey");
  }

  private void verifyCorruptedAbilityLevelsRejected() throws Exception {
    // 角色 305：负值、非整型、超 Int.MAX 的 ability:<effectId> 均必须拒绝且不消费 claimKey。
    dao.upsertProgressionState(305, "ability:" + EFFECT_ATK, EFFECT_ATK, -2);
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 305, 2, 10, "corrupt_lvl_neg")),
        "negative ability:<effectId>");
    check(!claimExists(305, "corrupt_lvl_neg"), "negative ability level must not consume claimKey");

    execSql("UPDATE p12_progression_state SET level_value='corrupt' "
        + "WHERE character_id=305 AND state_key='ability:AtkBoost'");
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 305, 2, 10, "corrupt_lvl_text")),
        "non-integer ability:<effectId>");
    check(!claimExists(305, "corrupt_lvl_text"), "text ability level must not consume claimKey");

    execSql("UPDATE p12_progression_state SET level_value=2147483648 "
        + "WHERE character_id=305 AND state_key='ability:AtkBoost'");
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 305, 2, 10, "corrupt_lvl_high")),
        "overflow ability:<effectId>");
    check(!claimExists(305, "corrupt_lvl_high"), "overflow ability level must not consume claimKey");
  }

  private void verifyZeroedValidRowsAllowed() throws Exception {
    // 角色 307：已归零的合法行（level_value = 0）必须放行，不误报损坏。
    dao.upsertProgressionState(307, AbilityLedger.POINTS_POOL_KEY, EFFECT_ATK, 0);
    dao.upsertProgressionState(307, "ability_points:" + EFFECT_ATK, EFFECT_ATK, 0);
    dao.upsertProgressionState(307, "ability:" + EFFECT_ATK, EFFECT_ATK, 0);
    int pool = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 307, 4, 10, "zero_valid_1"));
    check(pool == 4, "zeroed valid rows must allow grant of 4, got " + pool);
  }

  private void verifyGhostEquippedSlotFilteredOut() throws Exception {
    // 角色 306：装配两个已解锁能力后删除其中一个权威 ability:<effectId> 行，loadEquipped 不得回退读取 slot.level_value。
    Session hero = actor(306);
    dao.upsertProgressionState(306, "ability:" + EFFECT_ATK, EFFECT_ATK, 3);
    dao.upsertProgressionState(306, "ability:" + EFFECT_CRIT, EFFECT_CRIT, 2);

    PacketWriter writer = new PacketWriter()
        .u32(2)
        .u32(0).bytes(RoleListBuilder.wstr(EFFECT_ATK))
        .u32(1).bytes(RoleListBuilder.wstr(EFFECT_CRIT));
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, P12WaveRouter.batchEngineFor(db), hero, new Packet(OP_EQUIP, writer.toByteArray()),
        emitted::add);
    check(handled && emitted.size() == 1, "initial equip dispatch failed");
    check(new SocialBody(emitted.getFirst()).number() == 0, "initial equip must return Result=0");
    check(AbilityLedger.loadEquipped(dao, 306).size() == 2, "expected 2 equipped slots initially");

    // 删除 EFFECT_ATK 的权威行，slot.level_value 仍为 3，但 loadEquipped 必须忽略幽灵槽位。
    execSql("DELETE FROM p12_progression_state "
        + "WHERE character_id=306 AND state_key='ability:AtkBoost'");
    List<EquippedAbility> afterDelete = AbilityLedger.loadEquipped(dao, 306);
    check(
        List.of(new EquippedAbility(1, EFFECT_CRIT, 2)).equals(afterDelete),
        "missing authoritative ability row must not fall back to slot.level_value: " + afterDelete);

    // 将 EFFECT_CRIT 的权威行改为 0 或非整型文本，同样不得回退读取 slot.level_value。
    dao.upsertProgressionState(306, "ability:" + EFFECT_CRIT, EFFECT_CRIT, 0);
    check(AbilityLedger.loadEquipped(dao, 306).isEmpty(),
        "zero authoritative ability level must be filtered out");

    execSql("UPDATE p12_progression_state SET level_value='broken' "
        + "WHERE character_id=306 AND state_key='ability:CritBoost'");
    check(AbilityLedger.loadEquipped(dao, 306).isEmpty(),
        "non-integer authoritative ability level must be filtered out");
    try (Connection conn = db.open()) {
      check(AbilityLedger.loadEquippedDynamicEntries(conn, 306).isEmpty(),
          "loadEquippedDynamicEntries must also exclude ghost slots");
    }
  }

  private void run() throws Exception {
    verifyLegacyPointsMigratedOnPoolGrant();
    verifyLegacyPointsMergeAndOverflowRollback();
    verifyInvalidLegacyEffectIdFailsClosed();
    verifyCorruptedSpendablePointsRejected();
    verifyCorruptedAbilityLevelsRejected();
    verifyZeroedValidRowsAllowed();
    verifyGhostEquippedSlotFilteredOut();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "batch engine reported SQL errors");
    check("ok".equals(queryString("PRAGMA quick_check")), "SQLite quick_check failed");
    System.out.println("{\"assertions\":" + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l142-ability-edge-guard-");
    Path dbPath = tempDir.resolve("synthetic.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new L142AbilityEdgeGuardHardeningTest(db).run();
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
