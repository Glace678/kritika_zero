// 【模块职责】定向验证 GuildExpeditionService 攻城权限矩阵（0x5069/0x47C9/0xE0A1）、0xDABA/0xCA1A 软删阻断、Int32 钱包上限溢出与 kickSiegeEntry 边界。
// 【上游入口与下游输出】直接调用 GuildExpeditionService.handlePacket、creditCharacterDia 反射入口与 PvpMatchStore.kickSiegeEntry，断言响应码与 SQLite 状态。
// 【线程模型与不变量】使用独立临时 SQLite 库单线程串行执行；拒绝路径不得修改金库、角色钻石及双录流水表。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 GuildExpeditionService 攻城鉴权或分钻软删/溢出守卫后运行本回归。

package org.jfzr.pvp;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;

public final class GuildSiegeAuthAndDiaGuardRegression {
  private static final int GUILD_ID = 10;
  private static final int MASTER_ID = 101;
  private static final int MANAGER_ID = 102;
  private static final int NORMAL_ID = 103;
  private static final int TARGET_ID = 104;
  private static int checks = 0;

  private GuildSiegeAuthAndDiaGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-siege-dia-guard-");
    try (Database db = new Database(dir.resolve("test.db").toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedFixture(db, dao);
      verifySiegeWriteRoutesMatrix(db, dao);
      verifySoftDeletedActorRejected(db, dao);
      verifySoftDeletedTargetRejected(db, dao);
      verifyWalletOverflowAtomicRollback(db, dao);
      verifyCreditCharacterDiaDirect(db);
      verifyKickSiegeEntryGuardForNormalWithSiegeAuth(db, dao);
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println("PASS GuildSiegeAuthAndDiaGuardRegression checks=" + checks);
  }

  private static void seedFixture(Database db, P12WaveStateDao dao) throws Exception {
    dao.runAtomic(true, conn -> {
      GuildExpeditionService.ensureSchema(conn);
      PvpMatchStore.ensureSchema(conn);
      return null;
    });
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "level INTEGER NOT NULL DEFAULT 5, capacity INTEGER NOT NULL DEFAULT 30, "
          + "novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO game_guild(id, guild_id, level, capacity, novice) "
          + "VALUES(" + GUILD_ID + ", 'SiegeGuardGuild', 5, 30, 0)");
      seedMember(st, MASTER_ID, "MasterChar", "MASTER", 500L);
      seedMember(st, MANAGER_ID, "ManagerChar", "MANAGER", 500L);
      seedMember(st, NORMAL_ID, "NormalChar", "NORMAL", 500L);
      seedMember(st, TARGET_ID, "TargetChar", "NORMAL", 100L);
      st.execute("INSERT INTO guild_treasury_dia(guild_id, balance, updated_at) "
          + "VALUES(" + GUILD_ID + ", 1000, 1)");
      st.execute("INSERT INTO guild_siege_stats(guild_id, point) VALUES(" + GUILD_ID + ", 50000)");
    }
  }

  private static void seedMember(
      Statement st, int charId, String name, String grade, long dia) throws Exception {
    st.execute("INSERT INTO account(id, login, password_hash) "
        + "VALUES(" + charId + ", 'u" + charId + "', 'h')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, exp, gold, dia) "
        + "VALUES(" + charId + ", " + charId + ", 0, '" + name + "', 0, 0, " + dia + ")");
    st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) "
        + "VALUES(" + charId + ", " + GUILD_ID + ", '" + grade + "', 1)");
  }

  private static void verifySiegeWriteRoutesMatrix(Database db, P12WaveStateDao dao)
      throws Exception {
    // 默认状态：NORMAL 被拒，MANAGER 与 MASTER 放行
    assertSiegeRoutesDenied(db, dao, NORMAL_ID, 201, 100, "默认 NORMAL 应被拒");
    assertSiegeRoutesAllowed(db, dao, MANAGER_ID, 202, 100, "默认 MANAGER 应放行");
    assertSiegeRoutesAllowed(db, dao, MASTER_ID, 203, 100, "默认 MASTER 应放行");

    // 经 0xCA1A 授予 NORMAL 攻城权限并撤销 MANAGER
    int normalMask = GuildExpeditionService.AUTH_MASK_MASTER
        | GuildExpeditionService.AUTH_MASK_NORMAL;
    updateAuthority(dao, MASTER_ID, Map.of(GuildExpeditionService.AUTH_KEY_SIEGE, normalMask), 0);
    assertSiegeRoutesAllowed(db, dao, NORMAL_ID, 204, 200, "获授 AUTH_MASK_NORMAL 后 NORMAL 应放行");
    assertSiegeRoutesDenied(db, dao, MANAGER_ID, 205, 200, "撤销 MANAGER 后应被拒");
    assertSiegeRoutesAllowed(db, dao, MASTER_ID, 206, 200, "MASTER 应始终放行");

    // 撤销 NORMAL 后三条写路由立即再次被拒
    updateAuthority(
        dao, MASTER_ID,
        Map.of(GuildExpeditionService.AUTH_KEY_SIEGE, GuildExpeditionService.AUTH_MASK_MASTER), 0);
    assertSiegeRoutesDenied(db, dao, NORMAL_ID, 207, 300, "撤销 AUTH_MASK_NORMAL 后 NORMAL 应被拒");
  }

  private static void assertSiegeRoutesAllowed(
      Database db, P12WaveStateDao dao, int actorId, int zoneId, int bidPoint, String label)
      throws Exception {
    seedOccupiedZone(db, zoneId);
    checkEq(0, sendBidSiege(dao, actorId, zoneId, bidPoint), label + " (0x5069)");
    checkEq("OK", sendWithdrawSiege(dao, actorId, zoneId), label + " (0x47C9)");
    checkEq(0, sendBanSiegeSkills(dao, actorId, 1001, 1002), label + " (0xE0A1)");
  }

  private static void assertSiegeRoutesDenied(
      Database db, P12WaveStateDao dao, int actorId, int zoneId, int bidPoint, String label)
      throws Exception {
    seedOccupiedZone(db, zoneId);
    checkEq(2, sendBidSiege(dao, actorId, zoneId, bidPoint), label + " (0x5069)");
    checkEq("UNAUTHORIZED", sendWithdrawSiege(dao, actorId, zoneId), label + " (0x47C9)");
    checkEq(2, sendBanSiegeSkills(dao, actorId, 1001, 1002), label + " (0xE0A1)");
  }

  private static void verifySoftDeletedActorRejected(Database db, P12WaveStateDao dao)
      throws Exception {
    int diaMask = GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_NORMAL;
    updateAuthority(dao, MASTER_ID, Map.of(GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA, diaMask), 0);

    // 将已授权普通成员软删后发起 0xDABA 分钻
    setDeleteAt(db, NORMAL_ID, "2027-01-01T00:00:00Z");
    Object res = sendDistributeDia(dao, NORMAL_ID, TARGET_ID, 50L, "req-deleted-actor");
    checkEq("UNAUTHORIZED", res, "软删操作者发起 0xDABA 应返回 UNAUTHORIZED");
    checkEq(1000L, scalarLong(db, "SELECT balance FROM guild_treasury_dia WHERE guild_id=" + GUILD_ID),
        "软删操作者被拒后金库余额不变");
    checkEq(100L, scalarLong(db, "SELECT dia FROM game_character WHERE id=" + TARGET_ID),
        "软删操作者被拒后目标钻石不变");
    assertNoDistributionOrJournalRows(db, "req-deleted-actor");
    setDeleteAt(db, NORMAL_ID, null);

    // 将会长软删后发起 0xCA1A 修改权限矩阵
    setDeleteAt(db, MASTER_ID, "2027-01-01T00:00:00Z");
    updateAuthority(dao, MASTER_ID, Map.of(GuildExpeditionService.AUTH_KEY_SIEGE, diaMask), 1);
    setDeleteAt(db, MASTER_ID, null);
  }

  private static void verifySoftDeletedTargetRejected(Database db, P12WaveStateDao dao)
      throws Exception {
    setDeleteAt(db, TARGET_ID, "2027-01-01T00:00:00Z");
    Object res = sendDistributeDia(dao, MASTER_ID, TARGET_ID, 50L, "req-deleted-target");
    checkEq("TARGET_NOT_IN_GUILD", res, "软删目标成员收钻应返回 TARGET_NOT_IN_GUILD");
    checkEq(1000L, scalarLong(db, "SELECT balance FROM guild_treasury_dia WHERE guild_id=" + GUILD_ID),
        "软删目标被拒后金库余额不变");
    checkEq(100L, scalarLong(db, "SELECT dia FROM game_character WHERE id=" + TARGET_ID),
        "软删目标被拒后目标钻石不变");
    assertNoDistributionOrJournalRows(db, "req-deleted-target");
    setDeleteAt(db, TARGET_ID, null);
  }

  private static void verifyWalletOverflowAtomicRollback(Database db, P12WaveStateDao dao)
      throws Exception {
    execUpdate(db, "UPDATE game_character SET dia = 2147483640 WHERE id = " + TARGET_ID);
    Object res = sendDistributeDia(dao, MASTER_ID, TARGET_ID, 10L, "req-wallet-overflow");
    checkEq("WALLET_OVERFLOW", res, "存活目标钱包溢出应返回 WALLET_OVERFLOW");
    checkEq(1000L, scalarLong(db, "SELECT balance FROM guild_treasury_dia WHERE guild_id=" + GUILD_ID),
        "钱包溢出事务回滚后金库余额完整恢复");
    checkEq(2147483640L, scalarLong(db, "SELECT dia FROM game_character WHERE id=" + TARGET_ID),
        "钱包溢出后目标钻石维持原值");
    assertNoDistributionOrJournalRows(db, "req-wallet-overflow");
  }

  private static void verifyCreditCharacterDiaDirect(Database db) throws Exception {
    Method creditDia = GuildExpeditionService.class.getDeclaredMethod(
        "creditCharacterDia", Connection.class, int.class, long.class);
    creditDia.setAccessible(true);
    try (Connection conn = db.open()) {
      expectCreditRejection(creditDia, conn, 99999, 10L, "TARGET_NOT_FOUND",
          "不存在角色直调 creditCharacterDia 应抛 TARGET_NOT_FOUND");
      expectCreditRejection(creditDia, conn, TARGET_ID, 10L, "WALLET_OVERFLOW",
          "存活角色溢出直调 creditCharacterDia 应抛 WALLET_OVERFLOW");
      setDeleteAt(db, TARGET_ID, "2027-01-01T00:00:00Z");
      expectCreditRejection(creditDia, conn, TARGET_ID, 1L, "TARGET_NOT_FOUND",
          "软删角色直调 creditCharacterDia 应抛 TARGET_NOT_FOUND");
      checkEq(2147483640L, scalarLong(db, "SELECT dia FROM game_character WHERE id=" + TARGET_ID),
          "软删角色直调被拒后钻石不变");
      setDeleteAt(db, TARGET_ID, null);
    }
  }

  private static void verifyKickSiegeEntryGuardForNormalWithSiegeAuth(
      Database db, P12WaveStateDao dao) throws Exception {
    int normalSiegeMask = GuildExpeditionService.AUTH_MASK_MASTER
        | GuildExpeditionService.AUTH_MASK_NORMAL;
    updateAuthority(dao, MASTER_ID, Map.of(GuildExpeditionService.AUTH_KEY_SIEGE, normalSiegeMask), 0);
    execUpdate(db, "INSERT OR REPLACE INTO pvp_guild_siege_entry("
        + "zone_index, guild_id, character_id, player_name, state, room_serial, is_watch, updated_at) "
        + "VALUES(1, " + GUILD_ID + ", " + NORMAL_ID + ", 'NormalChar', 'JOINED', 0, 0, 1000)");
    execUpdate(db, "INSERT OR REPLACE INTO pvp_guild_siege_entry("
        + "zone_index, guild_id, character_id, player_name, state, room_serial, is_watch, updated_at) "
        + "VALUES(1, " + GUILD_ID + ", " + TARGET_ID + ", 'TargetChar', 'JOINED', 0, 0, 1000)");
    try (Connection conn = db.open()) {
      PvpMatchStore.SiegeKickOutcome outcome = PvpMatchStore.kickSiegeEntry(
          conn, 1, GUILD_ID, NORMAL_ID, "TargetChar", 2000L);
      check(!outcome.ok(), "获授 AUTH_KEY_SIEGE 的 NORMAL 成员仍不得通过 kickSiegeEntry 踢人");
    }
    checkEq("JOINED",
        scalarString(db, "SELECT state FROM pvp_guild_siege_entry "
            + "WHERE zone_index=1 AND character_id=" + TARGET_ID),
        "kickSiegeEntry 被拒后目标状态仍为 JOINED");
  }

  private static void expectCreditRejection(
      Method creditDia, Connection conn, int targetId, long amount,
      String expectedCode, String msg) throws Exception {
    try {
      creditDia.invoke(null, conn, targetId, amount);
      throw new AssertionError("FAILED " + msg + ": expected BusinessRejectionException");
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      check(cause instanceof BusinessRejectionException, msg + " (exception type)");
      checkEq(expectedCode, cause.getMessage(), msg + " (error code)");
    }
  }

  private static void updateAuthority(
      P12WaveStateDao dao, int actorId, Map<Integer, Integer> matrix, int expectedResult) {
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, actorId, null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH,
            GuildExpeditionService.encodeUpdateAuthorityRequest(matrix)),
        ov);
    checkEq(expectedResult, ov.get("Result"), "0xCA1A Result");
  }

  private static Object sendBidSiege(P12WaveStateDao dao, int actorId, int zoneId, int bidPoint) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u32(zoneId).u32(bidPoint).toByteArray();
    GuildExpeditionService.handlePacket(
        dao, actorId, null, new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, body), ov);
    return ov.get("Result");
  }

  private static Object sendWithdrawSiege(P12WaveStateDao dao, int actorId, int zoneId) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u32(zoneId).toByteArray();
    GuildExpeditionService.handlePacket(
        dao, actorId, null, new Packet(GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, body), ov);
    return ov.get("Result");
  }

  private static Object sendBanSiegeSkills(
      P12WaveStateDao dao, int actorId, int skillA, int skillB) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u32(skillA).u32(skillB).toByteArray();
    GuildExpeditionService.handlePacket(
        dao, actorId, null, new Packet(GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS, body), ov);
    return ov.get("Result");
  }

  private static Object sendDistributeDia(
      P12WaveStateDao dao, int actorId, int targetId, long amount, String requestKey) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = GuildExpeditionService.encodeDistributeDiaRequest(targetId, amount, requestKey);
    GuildExpeditionService.handlePacket(
        dao, actorId, null, new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, body), ov);
    return ov.get("Result");
  }

  private static void seedOccupiedZone(Database db, int zoneId) throws Exception {
    execUpdate(db, "INSERT OR REPLACE INTO guild_siege_zone("
        + "zone_id, owner_guild_id, occupied_at, state) "
        + "VALUES(" + zoneId + ", " + GUILD_ID + ", 1, 'OCCUPIED')");
  }

  private static void setDeleteAt(Database db, int charId, String deleteAt) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setInt(2, charId);
      ps.executeUpdate();
    }
  }

  private static void assertNoDistributionOrJournalRows(Database db, String requestKey)
      throws Exception {
    checkEq(0L,
        scalarLong(db, "SELECT COUNT(*) FROM guild_dia_distribution WHERE request_key='"
            + requestKey + "'"),
        "拒绝路径不应写入 guild_dia_distribution");
    if (hasTable(db, "economy_double_entry_journal")) {
      checkEq(0L,
          scalarLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE reason_opcode="
              + GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA),
          "拒绝路径不应写入 economy_double_entry_journal");
    }
  }

  private static boolean hasTable(Database db, String tableName) throws Exception {
    try (Connection conn = db.open()) {
      return PvpMatchService.hasTable(conn, tableName);
    }
  }

  private static void execUpdate(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "scalarLong query returned row: " + sql);
      return rs.getLong(1);
    }
  }

  private static String scalarString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "scalarString query returned row: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
    checks++;
  }

  private static void checkEq(Object expected, Object actual, String msg) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError("FAILED " + msg + ": expected=" + expected + " actual=" + actual);
    }
    checks++;
  }
}
