// 【模块职责】复现 BattlePassRoyalAndReturnRegression:152 的 R4 回退缺陷，并实弹验证 L069_BattlePassEntitlementStrictGuard 严格拒绝零过期、旧键、已过期与跨赛季权益。
// 【上游入口与下游输出】在隔离临时 SQLite 上构建 P12WaveStateDao 与 P12WaveRouter，驱动 0xF250 基线复现与 L069_BattlePassEntitlementStrictGuard 全矩阵校验。
// 【线程模型与不变量】单测独占临时 SQLite 数据库并在 finally 中关闭批处理引擎与清理文件；不修改任何存量源码与数据库表结构。
// 【安全修改指南】运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后编译并执行 org.jfzr.redteam.fuzz.L069_BattlePassZeroExpiryGuardTest。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L069_BattlePassEntitlementStrictGuard;
import org.jfzr.session.Session;

/** Regression and exploit-verification test for L069 strict battle-pass entitlement guard. */
public final class L069_BattlePassZeroExpiryGuardTest {
  private static final byte[] EMPTY = new byte[0];
  private static final int OP_ROYAL = P12ProgressionMiscService.OP_SELECT_BP_ROYAL;

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private L069_BattlePassZeroExpiryGuardTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    seedCharacters();
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l069-bp-zero-expiry-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      try {
        L069_BattlePassZeroExpiryGuardTest suite = new L069_BattlePassZeroExpiryGuardTest(database);
        suite.runAll();
        System.out.println(
            "L069_BattlePassZeroExpiryGuardTest PASS (" + suite.assertions + " assertions)");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void seedCharacters() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (int id = 101; id <= 115; id++) {
        st.execute(
            "INSERT INTO account(id,login,cash_point) VALUES(" + id + ",'l069_bp_" + id + "',2000)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
                + id
                + ","
                + id
                + ",0,'BpHero"
                + id
                + "',50,10000)");
      }
    }
  }

  private void runAll() throws Exception {
    testReproduceRegressionLine152AndGuardRejection();
    testZeroExpiryAndLegacyKeysRejected();
    testExpiredDepletedAndCrossSeasonRejected();
    testWildcardAndInvalidInputsFailClosed();
    testValidCurrentSeasonAllowedAndMixedIsolation();
    testMissingTableFailClosed();
    P12WaveRouter.shutdownBatchEngine(db);
  }

  private void testReproduceRegressionLine152AndGuardRejection() throws Exception {
    long now = System.currentTimeMillis();
    Session legacyEternal = offlineSession(102, 1002);
    dao.grantEntitlement(102, "battle_pass:1001", 1, 0L);
    dao.grantEntitlement(102, "battle_pass:S1:1001", 1, 0L);

    Map<String, Object> legacyReply = decodeSingleReply(legacyEternal, OP_ROYAL, EMPTY);
    check(
        intVal(legacyReply, "Result") == 0,
        "unpatched baseline reproduces BattlePassRoyalAndReturnRegression:152 (0xF250 accepts zero-expiry)");
    check(
        "SELECTED".equals(dao.loadProgressionValue(102, "battle_pass_royal", "")),
        "unpatched baseline erroneously writes battle_pass_royal=SELECTED");

    try (Connection conn = db.open()) {
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 102, "S1", now),
          "strict guard must reject character 102 with battle_pass:1001(0) and battle_pass:S1:1001(0)");
    }
  }

  private void testZeroExpiryAndLegacyKeysRejected() throws Exception {
    long now = 1_700_000_000_000L;
    long future = now + 3_600_000L;
    dao.grantEntitlement(103, "battle_pass:1001", 1, 0L);
    dao.grantEntitlement(104, "battle_pass:1001", 1, future);
    dao.grantEntitlement(105, "battle_pass:S1:1001", 1, 0L);
    dao.grantEntitlement(106, "battle_pass:S1", 1, 0L);
    dao.grantEntitlement(107, "battle_pass:S1", 1, future);

    try (Connection conn = db.open()) {
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 103, "S1", now),
          "legacy key battle_pass:1001 with expires_at=0 must be rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 104, "S1", now),
          "legacy key battle_pass:1001 with future expiry must be rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 105, "S1", now),
          "season key battle_pass:S1:1001 with expires_at=0 must be rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 106, "S1", now),
          "bare season key battle_pass:S1 with expires_at=0 must be rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 107, "S1", now),
          "bare season key battle_pass:S1 without product suffix must be rejected");
    }
  }

  private void testExpiredDepletedAndCrossSeasonRejected() throws Exception {
    long now = 1_700_000_000_000L;
    long future = now + 3_600_000L;
    dao.grantEntitlement(108, "battle_pass:S1:2001", 1, now - 60_000L);
    dao.grantEntitlement(109, "battle_pass:S1:2002", 1, now);
    dao.grantEntitlement(110, "battle_pass:S1:2003", 1, future);
    dao.grantEntitlement(111, "battle_pass:S2:2004", 1, future);
    dao.grantEntitlement(112, "battle_pass:S10:2005", 1, future);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE p12_cashshop_entitlement SET quantity = 0 WHERE character_id = 110");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 108, "S1", now),
          "expired entitlement (expires_at < now) must be rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 109, "S1", now),
          "boundary expired entitlement (expires_at == now) must be rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 110, "S1", now),
          "depleted entitlement (quantity = 0) must be rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 111, "S1", now),
          "cross-season key battle_pass:S2:2004 must be rejected for S1");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 112, "S1", now),
          "prefix-colliding season key battle_pass:S10:2005 must be rejected for S1");
    }
  }

  private void testWildcardAndInvalidInputsFailClosed() throws Exception {
    long now = 1_700_000_000_000L;
    long future = now + 3_600_000L;
    dao.grantEntitlement(113, "battle_pass:S1:2006", 1, future);

    try (Connection conn = db.open()) {
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              null, 113, "S1", now),
          "null connection must fail closed");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 0L, "S1", now),
          "non-positive characterId must fail closed");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 113, null, now),
          "null seasonId must fail closed");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 113, "   ", now),
          "blank seasonId must fail closed");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 113, "S%", now),
          "LIKE wildcard '%' in seasonId must be escaped and rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 113, "S_", now),
          "LIKE wildcard '_' in seasonId must be escaped and rejected");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 113, "S1:2006", now),
          "colon-containing seasonId must fail closed");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 105, "S1", -100L),
          "negative nowMillis must never permit expires_at=0");
    }
  }

  private void testValidCurrentSeasonAllowedAndMixedIsolation() throws Exception {
    long now = 1_700_000_000_000L;
    long future = now + 3_600_000L;
    dao.grantEntitlement(114, "battle_pass:1001", 1, 0L);
    dao.grantEntitlement(114, "battle_pass:S1:1001", 1, 0L);
    dao.grantEntitlement(114, "battle_pass:S2:3001", 1, future);
    dao.grantEntitlement(114, "battle_pass:S1:2002", 1, future);
    dao.grantEntitlement(115, "battle_pass:S1:2003", 1, now + 1L);

    try (Connection conn = db.open()) {
      check(
          L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 114, "S1", now),
          "valid current-season unexpired key battle_pass:S1:2002 must be allowed");
      check(
          L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 114, " S1 ", now),
          "trimmed current-season ID must match valid entitlement");
      check(
          L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 114, "S2", now),
          "valid S2 entitlement must be allowed for S2");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 114, "S3", now),
          "unowned season S3 must be rejected even when S1/S2 are active");
      check(
          L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 115, "S1", now),
          "strictly future boundary (expires_at == now + 1) must be allowed");
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 114, "S1", future),
          "once valid S1 key reaches expiry, legacy/zero-expiry rows must not keep it active");
    }
  }

  private void testMissingTableFailClosed() throws Exception {
    Path emptyDbFile = Files.createTempFile("l069-bp-missing-table-", ".db");
    try (Database emptyDb = new Database(emptyDbFile.toString());
        Connection conn = emptyDb.open()) {
      check(
          !L069_BattlePassEntitlementStrictGuard.hasActiveSeasonPaidEntitlement(
              conn, 102, "S1", System.currentTimeMillis()),
          "missing p12_cashshop_entitlement table must fail closed");
    } finally {
      Files.deleteIfExists(emptyDbFile);
      Files.deleteIfExists(Path.of(emptyDbFile + "-wal"));
      Files.deleteIfExists(Path.of(emptyDbFile + "-shm"));
    }
  }

  private Session offlineSession(int characterId, int serial) {
    Session session = new Session("l069-bp-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("l069_bp_" + characterId);
    session.playerSerial(serial);
    return session;
  }

  private Map<String, Object> decodeSingleReply(Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db, P12WaveRouter.batchEngineFor(db), session, new Packet(opcode, body), emitted::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "expected 1 S2C frame for 0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema route = P12BinaryWireCodec.route(opcode);
    check(emitted.getFirst().opcode() == route.s2cOpcode(), "S2C opcode mismatch");
    return P12BinaryWireCodec.decodeReply(route, emitted.getFirst().body());
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L069_BattlePassZeroExpiryGuardTest failed: " + message);
    }
    assertions++;
  }
}
