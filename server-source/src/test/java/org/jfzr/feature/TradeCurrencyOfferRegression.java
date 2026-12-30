/* 【模块职责】通过自有交易入口核实一张要约内的金币与钻石一起落盘或一起回滚。
 * 【上下游】复用 Phase D 正常角色、正式交易分派、临时 SQLite 文件和独立连接回读。
 * 【不变量】正常编辑、数据库临时失败、重试及撤单均不能发布半张要约。
 * 【修改指南】分别核对钱包、托管行与会话版本，不以成功回包代替余额。
 */
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.economy.zenith.TradeWire;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class TradeCurrencyOfferRegression {
  private TradeCurrencyOfferRegression() {}

  private record Balance(long gold, long dia, long heldGold, long heldDia, long version) {}

  private static final class MutableClock extends Clock {
    private long millis;

    MutableClock(long startMillis) {
      this.millis = startMillis;
    }

    void advanceMillis(long delta) {
      this.millis += delta;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis);
    }

    @Override
    public long millis() {
      return millis;
    }
  }

  private static Balance read(Database db, String tradeId) throws Exception {
    String sql = "SELECT c.gold, c.dia, t.version,"
        + " MAX(CASE WHEN e.asset='GOLD' THEN e.amount ELSE 0 END),"
        + " MAX(CASE WHEN e.asset='DIA' THEN e.amount ELSE 0 END)"
        + " FROM trade_sessions t JOIN game_character c ON c.id=t.initiator_id"
        + " LEFT JOIN trade_escrow_currency e ON e.trade_id=t.trade_id AND e.owner_id=c.id"
        + " WHERE t.trade_id=? GROUP BY t.trade_id";
    try (var conn = db.open(); var statement = conn.prepareStatement(sql)) {
      statement.setString(1, tradeId);
      try (var row = statement.executeQuery()) {
        if (!row.next()) {
          throw new AssertionError("no trade");
        }
        return new Balance(row.getLong(1), row.getLong(2), row.getLong(4), row.getLong(5), row.getLong(3));
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static boolean offer(P12WaveStateDao dao, int charId, String name, int gold, int dia) {
    int op = P12SocialService.OP_TRADE_PUT_GOLD;
    byte[] fields = new PacketWriter().u32(gold).u32(dia).toByteArray();
    var result = new HashMap<String, Object>();
    P12SocialService.delegateLiveTrade(dao, charId, name, op, fields, result);
    return result.get("Gold") instanceof Number value && value.intValue() == gold
        && result.get("Dia") instanceof Number gems && gems.intValue() == dia;
  }

  private static Map<String, Object> sendLive(
      P12WaveStateDao dao, int charId, String name, int opcode, byte[] body) {
    var result = new HashMap<String, Object>();
    P12SocialService.delegateLiveTrade(dao, charId, name, opcode, body, result);
    return result;
  }

  private static void execute(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement statement = conn.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T extends Throwable> void expectThrows(
      Class<T> type, ThrowingRunnable action, String reason) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (type.isInstance(caught)) {
        return;
      }
      throw new AssertionError(reason + " (unexpected " + caught + ")", caught);
    }
    throw new AssertionError("expected " + type.getSimpleName() + ": " + reason);
  }

  public static void run(Database db) throws Exception {
    var service = new TradeTransactionService(db);
    String id = service.beginOpenTrade(1, 2, "Bob").tradeId();
    var dao = new P12WaveStateDao(db);
    check(offer(dao, 1, "Alice", 120, 80), "initial own two-currency edit");
    Balance before = read(db, id);
    check(before.gold == 4880 && before.dia == 920 && before.heldGold == 120 && before.heldDia == 80,
        "initial offer balances: " + before);
    execute(db, "CREATE TRIGGER cp_test_dia BEFORE UPDATE ON trade_escrow_currency WHEN NEW.asset='DIA'"
        + " BEGIN SELECT RAISE(ABORT, 'temporary fixture write failure'); END");
    check(!offer(dao, 1, "Alice", 150, 90), "failed second write reported as success");
    Balance after = read(db, id);
    check(before.equals(after), "half-published offer: before=" + before + " after=" + after);
    execute(db, "DROP TRIGGER cp_test_dia");
    check(offer(dao, 1, "Alice", 150, 90), "retry failed");
    Balance retry = read(db, id);
    check(retry.gold == 4850 && retry.dia == 910 && retry.heldGold == 150 && retry.heldDia == 90,
        "retry reserved more than the offer: " + retry);
    service.cancelTrade(2, id);
    Balance end = read(db, id);
    check(end.gold == 5000 && end.dia == 1000, "cancel did not restore both assets: " + end);
    System.out.println("two-currency offer rollback/retry/cancel: " + before + " -> " + after + " -> " + retry);

    verifyProbe3CooldownBlocksBaitAndSwitch(db);
    verifyProbe4EnforcedConfirmVersionAndCooldownFloor(db);
    verifyVersionedOptimisticLock(db);
    verifySocialServiceRoutingAndCooldown(db);
    verifyAnswerTradeTargetAuthorization(db);
    verifyLegacySchemaMigration();
  }

  private static void verifyProbe3CooldownBlocksBaitAndSwitch(Database db) throws Exception {
    var clock = new MutableClock(1_700_000_000_000L);
    var svc = new TradeTransactionService(db, clock, TradeTransactionService.DEFAULT_CONFIRM_COOLDOWN_MS);
    String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putCurrency(1L, tradeId, "GOLD", 4000L);
    svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
    clock.advanceMillis(100L);
    svc.putCurrency(1L, tradeId, "GOLD", 0L);
    int ver = svc.getSession(tradeId).version();
    check(svc.getSession(tradeId).offerUpdatedMs() == 1_700_000_000_100L, "offer_updated_ms updated");
    clock.advanceMillis(200L);
    expectThrows(IllegalStateException.class, () -> svc.firstConfirm(2L, tradeId, ver),
        "PROBE 3: firstConfirm during cooldown must reject");
    check("OPEN".equals(svc.getSession(tradeId).status()), "session remains OPEN after cooldown reject");
    expectThrows(IllegalArgumentException.class, () -> svc.secondConfirmAndSettle(1L, tradeId, ver),
        "PROBE 3: secondConfirmAndSettle rejected while OPEN");
    assertGoldDiaConserved(db, tradeId, 10000L, 2000L);
    check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE item_uid=2001 AND owner_id=2 AND state='HELD'") == 1L,
        "Equip_Blade_01 remains HELD for Bob");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=2001") == 0L,
        "Equip_Blade_01 not transferred to Alice");
    svc.cancelTrade(2L, tradeId);
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5000L, "Alice gold restored");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "Bob gold restored");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 1000L, "Alice dia conserved");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1000L, "Bob dia conserved");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 2L,
        "Equip_Blade_01 returned to Bob");
  }

  private static void verifyProbe4EnforcedConfirmVersionAndCooldownFloor(Database db) throws Exception {
    Session localBob = new Session("probe4-bob", null, null);
    localBob.characterId(2);
    check(TradeWire.decode(localBob, new Packet(0xD57C, new byte[0])) == null,
        "PROBE 4: 0-byte 0xD57C rejected by TradeWire.decode");
    check(TradeWire.decode(localBob, new Packet(0x5005, new byte[0])) == null,
        "PROBE 4: 0-byte 0x5005 rejected by TradeWire.decode");
    check(TradeWire.decode(localBob, new Packet(0x91E0, new byte[0])) != null,
        "PROBE 4: 0-byte 0x91E0 cancel remains allowed");

    var clock = new MutableClock(1_700_000_005_000L);
    var svc = new TradeTransactionService(db, clock, TradeTransactionService.DEFAULT_CONFIRM_COOLDOWN_MS);
    String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putCurrency(1L, tradeId, "GOLD", 5000L);
    svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
    int staleVersion = svc.getSession(tradeId).version();
    svc.putCurrency(1L, tradeId, "GOLD", 1L);
    check(svc.getSession(tradeId).version() == staleVersion + 1, "PROBE 4: bait-and-switch bumped version");

    expectThrows(IllegalArgumentException.class, () -> svc.firstConfirm(2L, tradeId),
        "PROBE 4: versionless firstConfirm overload must throw IllegalArgumentException");
    expectThrows(IllegalArgumentException.class, () -> svc.secondConfirmAndSettle(1L, tradeId),
        "PROBE 4: versionless secondConfirmAndSettle overload must throw IllegalArgumentException");
    check("OPEN".equals(svc.getSession(tradeId).status()), "PROBE 4: status stays OPEN after versionless call");

    clock.advanceMillis(5000L);
    try {
      svc.firstConfirm(2L, tradeId, staleVersion);
      throw new AssertionError("PROBE 4: expected stale version rejection");
    } catch (IllegalStateException expected) {
      check(expected.getMessage() != null && expected.getMessage().contains("Trade version mismatch"),
          "PROBE 4: stale version error message: " + expected.getMessage());
    }
    check("OPEN".equals(svc.getSession(tradeId).status()), "PROBE 4: session remains OPEN on stale version");
    assertGoldDiaConserved(db, tradeId, 10000L, 2000L);
    check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE item_uid=2001 AND owner_id=2 AND state='HELD'") == 1L,
        "PROBE 4: Equip_Blade_01 remains HELD for Bob");

    verifyProbe4RuntimeCooldownFloor(db, tradeId);
    svc.cancelTrade(2L, tradeId);
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5000L, "PROBE 4: Alice gold restored");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "PROBE 4: Bob gold restored");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 2L,
        "PROBE 4: Equip_Blade_01 returned to Bob");
  }

  private static void verifyProbe4RuntimeCooldownFloor(Database db, String tradeId) throws Exception {
    for (String badValue : new String[] {"0", "-500"}) {
      System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, badValue);
      try {
        var runtimeSvc = new TradeTransactionService(db);
        check(runtimeSvc.confirmCooldownMs() >= TradeTransactionService.MIN_RUNTIME_CONFIRM_COOLDOWN_MS,
            "PROBE 4: confirmCooldownMs=" + badValue + " clamped to >= 1000ms, got " + runtimeSvc.confirmCooldownMs());
      } finally {
        System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
      }
    }
    System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
    try {
      var runtimeSvc = new TradeTransactionService(db);
      runtimeSvc.putCurrency(1L, tradeId, "GOLD", 2L);
      int freshVer = runtimeSvc.getSession(tradeId).version();
      try {
        runtimeSvc.firstConfirm(2L, tradeId, freshVer);
        throw new AssertionError("PROBE 4: expected cooldown rejection even with confirmCooldownMs=0");
      } catch (IllegalStateException expected) {
        check(expected.getMessage() != null && expected.getMessage().contains("Trade offer recently modified"),
            "PROBE 4: cooldown floor message: " + expected.getMessage());
      }
    } finally {
      System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    }
  }

  private static void verifyVersionedOptimisticLock(Database db) throws Exception {
    var clock = new MutableClock(1_700_000_010_000L);
    var svc = new TradeTransactionService(db, clock, TradeTransactionService.DEFAULT_CONFIRM_COOLDOWN_MS);
    String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putCurrency(1L, tradeId, "GOLD", 500L);
    svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
    int staleVersion = svc.getSession(tradeId).version();
    svc.putCurrency(1L, tradeId, "GOLD", 0L);
    int currentVersion = svc.getSession(tradeId).version();
    check(currentVersion == staleVersion + 1, "offer edit bumped version");
    clock.advanceMillis(5000L);
    expectThrows(IllegalStateException.class, () -> svc.firstConfirm(2L, tradeId, staleVersion),
        "stale expectedVersion rejected even after cooldown");
    check("OPEN".equals(svc.getSession(tradeId).status()), "status stays OPEN on version mismatch");
    var locked = svc.firstConfirm(2L, tradeId, currentVersion);
    check("FIRST_CONFIRMED".equals(locked.status()), "matching expectedVersion succeeds");
    expectThrows(IllegalArgumentException.class, () -> svc.putCurrency(1L, tradeId, "GOLD", 10L),
        "offer edit forbidden in FIRST_CONFIRMED");
    expectThrows(IllegalStateException.class,
        () -> svc.secondConfirmAndSettle(1L, tradeId, currentVersion),
        "secondConfirm rejects stale version before firstConfirm");
    check("FIRST_CONFIRMED".equals(svc.getSession(tradeId).status()), "status stays FIRST_CONFIRMED");
    svc.cancelTrade(2L, tradeId);
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 2L,
        "item returned to Bob after version lock test");
  }

  private static void verifySocialServiceRoutingAndCooldown(Database db) throws Exception {
    var svc = new TradeTransactionService(db);
    var dao = new P12WaveStateDao(db);
    String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    check(offer(dao, 1, "Alice", 100, 0), "Alice live gold offer");
    check(offer(dao, 2, "Bob", 100, 0), "Bob live gold offer");
    var cooled = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]);
    check(Integer.valueOf(1).equals(cooled.get("Result")), "0-byte firstConfirm rejected");
    check("OPEN".equals(svc.getSession(tradeId).status()), "live session stays OPEN on 0-byte confirm");
    var badLen = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[2]);
    check(Integer.valueOf(1).equals(badLen.get("Result")), "malformed confirm payload length rejected");
    System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
    try {
      check(svc.confirmCooldownMs() >= TradeTransactionService.MIN_RUNTIME_CONFIRM_COOLDOWN_MS,
          "runtime cooldown floor enforced even when property is 0");
      int ver = svc.getSession(tradeId).version();
      byte[] okVer = new PacketWriter().u32(ver).toByteArray();
      var floorBlocked = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, okVer);
      check(Integer.valueOf(1).equals(floorBlocked.get("Result")),
          "4-byte firstConfirm still blocked by >=1000ms cooldown floor");
      execute(db, "UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 1500 WHERE trade_id='"
          + tradeId + "'");
      byte[] stale = new PacketWriter().u32(ver - 1).toByteArray();
      var staleRes = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, stale);
      check(Integer.valueOf(1).equals(staleRes.get("Result")), "4-byte stale version rejected");
      var okRes = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, okVer);
      check("Bob".equals(okRes.get("Confirmer")), "4-byte matching version accepted");
      var emptySecond = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]);
      check(Integer.valueOf(1).equals(emptySecond.get("Result")), "0-byte secondConfirm rejected");
      var staleSecond = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_SECOND_CONFIRM, okVer);
      check(Integer.valueOf(1).equals(staleSecond.get("Result")), "4-byte stale secondConfirm rejected");
      byte[] nextVer = new PacketWriter().u32(ver + 1).toByteArray();
      var settled = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_SECOND_CONFIRM, nextVer);
      check(Integer.valueOf(0).equals(settled.get("Result")), "4-byte matching secondConfirm settles after cooldown");
    } finally {
      System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    }
    check("COMMITTED".equals(svc.getSession(tradeId).status()), "live trade committed");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5000L, "Alice gold conserved");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "Bob gold conserved");
  }

  private static void verifyAnswerTradeTargetAuthorization(Database db) throws Exception {
    var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    long g1 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long g2 = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long g3 = scalar(db, "SELECT gold FROM game_character WHERE id=3");
    long d1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
    long d2 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
    long d3 = scalar(db, "SELECT dia FROM game_character WHERE id=3");
    var pending = svc.beginTrade(1L, " Bob ");
    String tradeId = pending.tradeId();
    check("Bob".equals(pending.targetName()), "beginTrade trims targetName");
    expectThrows(IllegalArgumentException.class, () -> svc.answerTrade(3L, tradeId, true),
        "third-party Carol cannot accept Bob's trade");
    expectThrows(IllegalArgumentException.class, () -> svc.answerTrade(3L, tradeId, false),
        "third-party Carol cannot reject Bob's trade");
    check("PENDING".equals(svc.getSession(tradeId).status()), "invite stays PENDING after Carol IDOR");
    var opened = svc.answerTrade(2L, tradeId, true);
    check("OPEN".equals(opened.status()) && opened.partnerId() == 2L, "Bob accepts trimmed target invite");
    svc.putCurrencyOffer(1L, tradeId, 100L, 0L);
    svc.putCurrencyOffer(2L, tradeId, 100L, 0L);
    var locked = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
    var settled = svc.secondConfirmAndSettle(2L, tradeId, locked.version());
    check("COMMITTED".equals(settled.status()), "Bob trade commits cleanly");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == g1
        && scalar(db, "SELECT gold FROM game_character WHERE id=2") == g2
        && scalar(db, "SELECT gold FROM game_character WHERE id=3") == g3, "gold conserved");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == d1
        && scalar(db, "SELECT dia FROM game_character WHERE id=2") == d2
        && scalar(db, "SELECT dia FROM game_character WHERE id=3") == d3, "dia conserved");
  }

  private static void verifyLegacySchemaMigration() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-migrate-");
    try (Database legacyDb = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA)) {
      execute(legacyDb, "CREATE TABLE trade_sessions ("
          + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL,"
          + "partner_id INTEGER NOT NULL DEFAULT 0, target_name TEXT NOT NULL,"
          + "status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL DEFAULT 0,"
          + "version INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      TradeTransactionService.installSchema(legacyDb);
      try (Connection conn = legacyDb.open()) {
        check(TradeModels.columnExists(conn, "trade_sessions", "offer_updated_ms"),
            "legacy trade_sessions migrated with offer_updated_ms");
      }
    }
  }

  private static void assertGoldDiaConserved(
      Database db, String tradeId, long totalGold, long totalDia) throws Exception {
    long g1 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long g2 = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long heldG = scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency "
        + "WHERE trade_id='" + tradeId + "' AND asset='GOLD' AND state='HELD'");
    check(g1 + g2 + heldG == totalGold, "gold conservation equation failed");
    long d1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
    long d2 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
    long heldD = scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency "
        + "WHERE trade_id='" + tradeId + "' AND asset='DIA' AND state='HELD'");
    check(d1 + d2 + heldD == totalDia, "dia conservation equation failed");
  }
}
