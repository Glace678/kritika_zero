// 【模块职责】验证 P12CashShop 0x05D2 灵魂扩容 16 档官方配额对齐与 0xA2CB VIP 升档有效 VIP 前置守卫。
// 【上游入口与下游输出】在隔离临时 SQLite 上导入官方直购目录，经 P12EconomyService.handleWave2 核对扣费、复式账本、配额表、灵魂容量与 account_vip 状态。
// 【线程模型与不变量】单测独占临时库并在 finally 中关闭 P12WaveRouter 批处理引擎；覆盖 16 档扩容、旧库 max_count=8 兼容、无/空/过期 VIP 拒单与激活后顺序升档。
// 【安全修改指南（供人类与轻量 AI 阅读）】在 server-source 目录构建后以 java -ea org.jfzr.feature.P12CashShopSoulAndVipStepUpRegression 运行。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l011.L011SoulCapacityPolicy;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12CashShopSoulAndVipStepUpRegression {
  private static final long[] OFFICIAL_SOUL_PRICES = {
      600L, 700L, 900L, 1100L, 1400L, 1700L,
      2100L, 2100L, 2100L, 2100L, 2100L, 2100L, 2100L, 2100L, 2100L, 2100L
  };
  private static final int[] VIP_STEP_OIDS = {
      104100501, 104100502, 104100503, 104100504, 121002688
  };
  private static final long[] VIP_STEP_PRICES = {
      5800L, 15800L, 25800L, 25800L, 25800L
  };
  private static final int OID_NOBLE_MEMBERSHIP_30D = 105000023;

  private static int assertions;

  private P12CashShopSoulAndVipStepUpRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-soul-vip-guard-");
    Path dbPath = dir.resolve("regression.db");
    Database db = new Database(dbPath.toString());
    try {
      seedDatabase(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyOfficialSixteenTierSoulExpansion(db, dao);
      verifyLegacyEightCapSoulQuotaContinuation(db, dao);
      verifyVipStepUpFailClosedWithoutActiveVip(db, dao);
      verifyVipStepUpSequentialAfterActivation(db, dao);
      System.out.printf(
          "PASS P12CashShopSoulAndVipStepUpRegression assertions=%d%n", assertions);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    DirectPurchaseMigration.apply(db);
    exec(db, "CREATE TABLE IF NOT EXISTS account_vip("
        + "account_id INTEGER PRIMARY KEY,"
        + "vip_step INTEGER NOT NULL DEFAULT 1,"
        + "membership_expire TEXT,"
        + "noble_ticket_expire TEXT)");
    exec(db, "INSERT INTO account(id, login, password_hash, cash_point, banned) VALUES"
        + "(1, 'SoulFresh', 'h', 100000, 0),"
        + "(2, 'SoulLegacy', 'h', 100000, 0),"
        + "(3, 'VipNoRow', 'h', 200000, 0),"
        + "(4, 'VipNullExp', 'h', 200000, 0),"
        + "(5, 'VipExpired', 'h', 200000, 0),"
        + "(6, 'VipActive', 'h', 200000, 0)");
    exec(db, "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES"
        + "(101, 1, 0, 'SoulFresh', 1, 70, 0),"
        + "(102, 2, 0, 'SoulLegacy', 1, 70, 0),"
        + "(103, 3, 0, 'VipNoRow', 1, 70, 0),"
        + "(104, 4, 0, 'VipNullExp', 1, 70, 0),"
        + "(105, 5, 0, 'VipExpired', 1, 70, 0),"
        + "(106, 6, 0, 'VipActive', 1, 70, 0)");
    exec(db, "INSERT INTO account_vip(account_id, vip_step, membership_expire) VALUES"
        + "(4, 1, NULL),"
        + "(5, 1, '2020-01-01 00:00:00')");
  }

  private static void verifyOfficialSixteenTierSoulExpansion(Database db, P12WaveStateDao dao)
      throws Exception {
    Session fresh = makeSession(101, 1L, "SoulFresh");
    long expectedCash = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    for (int i = 0; i < OFFICIAL_SOUL_PRICES.length; i++) {
      Map<String, Object> out = dispatch(dao, fresh, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      expectedCash -= OFFICIAL_SOUL_PRICES[i];
      long expectedCapacity = 16L + 8L * (i + 1);
      check(Integer.valueOf(0).equals(out.get("Result")), "第 " + (i + 1) + " 档灵魂扩容成功");
      check(Long.valueOf(expectedCapacity).equals(out.get("SoulCapacity")),
          "第 " + (i + 1) + " 档回包容量达到 " + expectedCapacity);
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == expectedCash,
          "第 " + (i + 1) + " 档按官方定价扣除 " + OFFICIAL_SOUL_PRICES[i]);
    }
    check(L011SoulCapacityPolicy.resolveUnlockedCapacity(db, 101L) == 144,
        "16 档满配后 L011SoulCapacityPolicy.resolveUnlockedCapacity 为 144");
    check(queryLong(db, "SELECT used_count FROM p12_cashshop_quota"
            + " WHERE character_id=101 AND quota_key='soul_capacity_expand'") == 16L,
        "配额表 used_count 为 16");
    check(queryLong(db, "SELECT max_count FROM p12_cashshop_quota"
            + " WHERE character_id=101 AND quota_key='soul_capacity_expand'") == 16L,
        "配额表 max_count 为 16");

    long journalBefore = queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal");
    Map<String, Object> blocked =
        dispatch(dao, fresh, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
    check(Integer.valueOf(1).equals(blocked.get("Result")), "第 17 次灵魂扩容按配额上限拒绝");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == expectedCash,
        "第 17 次拒单零扣费");
    check(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal") == journalBefore,
        "第 17 次拒单零账本增量");
  }

  private static void verifyLegacyEightCapSoulQuotaContinuation(Database db, P12WaveStateDao dao)
      throws Exception {
    long nowMs = System.currentTimeMillis();
    exec(db, "INSERT INTO p12_cashshop_quota(character_id, quota_key, used_count, max_count, updated_at)"
        + " VALUES(102, 'soul_capacity_expand', 8, 8, " + nowMs + ")");
    exec(db, "INSERT INTO p12_progression_state(character_id, state_key, level_value, updated_at)"
        + " VALUES(102, 'soul_capacity_delta', 64, " + nowMs + "),"
        + " (102, 'soul_capacity', 80, " + nowMs + ")");

    Session legacy = makeSession(102, 2L, "SoulLegacy");
    long expectedCash = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
    for (int tier = 9; tier <= 16; tier++) {
      Map<String, Object> out = dispatch(dao, legacy, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      expectedCash -= OFFICIAL_SOUL_PRICES[tier - 1];
      check(Integer.valueOf(0).equals(out.get("Result")), "旧库角色续购第 " + tier + " 档成功");
      check(Long.valueOf(16L + 8L * tier).equals(out.get("SoulCapacity")),
          "旧库角色第 " + tier + " 档容量达到 " + (16 + 8 * tier));
    }
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == expectedCash,
        "旧库角色第 9~16 档按官方定价扣费");
    check(queryLong(db, "SELECT used_count FROM p12_cashshop_quota"
            + " WHERE character_id=102 AND quota_key='soul_capacity_expand'") == 16L,
        "旧库角色续购后 used_count 达到 16");
    check(queryLong(db, "SELECT max_count FROM p12_cashshop_quota"
            + " WHERE character_id=102 AND quota_key='soul_capacity_expand'") == 16L,
        "旧库角色续购后 max_count 刷新为 16");
    check(L011SoulCapacityPolicy.resolveUnlockedCapacity(db, 102L) == 144,
        "旧库角色续购后解锁容量为 144");
    Map<String, Object> blocked =
        dispatch(dao, legacy, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
    check(Integer.valueOf(1).equals(blocked.get("Result")), "旧库角色第 17 次扩容拒绝");
  }

  private static void verifyVipStepUpFailClosedWithoutActiveVip(Database db, P12WaveStateDao dao)
      throws Exception {
    byte[] step2Body = new PacketWriter().u32(VIP_STEP_OIDS[0]).toByteArray();
    long journalBefore = queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal");

    Session noRow = makeSession(103, 3L, "VipNoRow");
    Map<String, Object> rNoRow = dispatch(dao, noRow, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, step2Body);
    check(Integer.valueOf(1).equals(rNoRow.get("Result")), "无 account_vip 记录时 0xA2CB 返回 Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == 200000L, "无记录拒单零扣费");
    check(queryLong(db, "SELECT count(*) FROM account_vip WHERE account_id=3") == 0L,
        "无记录拒单不写入 account_vip");

    Session nullExp = makeSession(104, 4L, "VipNullExp");
    Map<String, Object> rNullExp = dispatch(dao, nullExp, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, step2Body);
    check(Integer.valueOf(1).equals(rNullExp.get("Result")), "membership_expire 为空时 0xA2CB 返回 Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=4") == 200000L, "空过期时间拒单零扣费");
    check(queryLong(db, "SELECT vip_step FROM account_vip WHERE account_id=4") == 1L,
        "空过期时间拒单不篡改 vip_step");

    Session expired = makeSession(105, 5L, "VipExpired");
    Map<String, Object> rExpired = dispatch(dao, expired, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, step2Body);
    check(Integer.valueOf(1).equals(rExpired.get("Result")), "VIP 已过期时 0xA2CB 返回 Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=5") == 200000L, "过期 VIP 拒单零扣费");
    check(queryLong(db, "SELECT vip_step FROM account_vip WHERE account_id=5") == 1L,
        "过期 VIP 拒单不篡改 vip_step");
    check(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal") == journalBefore,
        "三类无有效 VIP 拒单均无账本增量");
  }

  private static void verifyVipStepUpSequentialAfterActivation(Database db, P12WaveStateDao dao)
      throws Exception {
    Session active = makeSession(106, 6L, "VipActive");
    Map<String, Object> activate = dispatch(
        dao,
        active,
        P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new PacketWriter().u32(OID_NOBLE_MEMBERSHIP_30D).toByteArray());
    check(Integer.valueOf(0).equals(activate.get("Result")), "0x2263(105000023) 激活有效 VIP 成功");
    long expectedCash = 200000L - 1500L;
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=6") == expectedCash,
        "激活 VIP 扣除官方定价 1500 点券");

    Map<String, Object> skip = dispatch(
        dao, active, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
        new PacketWriter().u32(VIP_STEP_OIDS[1]).toByteArray());
    check(Integer.valueOf(1).equals(skip.get("Result")), "有效 VIP 跳档 1->3 仍被拒绝");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=6") == expectedCash, "跳档拒单零扣费");

    for (int i = 0; i < VIP_STEP_OIDS.length; i++) {
      Map<String, Object> stepReply = dispatch(
          dao, active, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
          new PacketWriter().u32(VIP_STEP_OIDS[i]).toByteArray());
      expectedCash -= VIP_STEP_PRICES[i];
      check(Integer.valueOf(0).equals(stepReply.get("Result")),
          "有效 VIP 顺序升档到 vip_step=" + (i + 2) + " 成功");
      check(queryLong(db, "SELECT vip_step FROM account_vip WHERE account_id=6") == i + 2L,
          "account_vip.vip_step 更新为 " + (i + 2));
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=6") == expectedCash,
          "顺序升档扣除官方定价 " + VIP_STEP_PRICES[i]);
    }

    Map<String, Object> repeatMax = dispatch(
        dao, active, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
        new PacketWriter().u32(VIP_STEP_OIDS[0]).toByteArray());
    check(Integer.valueOf(1).equals(repeatMax.get("Result")), "满级 6 档重购/降档被拒绝");
    check(queryLong(db, "SELECT vip_step FROM account_vip WHERE account_id=6") == 6L
            && queryLong(db, "SELECT cash_point FROM account WHERE id=6") == expectedCash,
        "满级重购拒单零扣费且维持 vip_step=6");
  }

  private static Session makeSession(int characterId, long accountId, String account) {
    Session session = new Session("p12-soul-vip-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.playerSerial(characterId * 10);
    session.account(account);
    return session;
  }

  private static Map<String, Object> dispatch(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, session.characterId(), session, "CashShopSystem", new Packet(opcode, body), overrides);
    check(overrides.containsKey("Result"),
        "opcode 0x" + Integer.toHexString(opcode) + " 命中 CashShopSystem 路由并返回 Result");
    return overrides;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12CashShopSoulAndVipStepUpRegression failed: " + label);
    }
  }
}
