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
import org.jfzr.protocol.PacketWriter;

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
    verifyVersionedOptimisticLock(db);
    verifySocialServiceRoutingAndCooldown(db);
    verifyAnswerTradeTargetAuthorization(db);
    verifyDefaultStrictAndLegacyCompatModes();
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
    check(svc.getSession(tradeId).offerUpdatedMs() == 1_700_000_000_100L, "offer_updated_ms updated");
    int currentVersion = svc.getSession(tradeId).version();
    clock.advanceMillis(200L);
    expectThrows(IllegalArgumentException.class, () -> svc.firstConfirm(2L, tradeId),
        "default strict mode rejects unversioned firstConfirm");
    expectThrows(IllegalStateException.class, () -> svc.firstConfirm(2L, tradeId, currentVersion),
        "PROBE 3: versioned firstConfirm during cooldown must reject");
    check("OPEN".equals(svc.getSession(tradeId).status()), "session remains OPEN after cooldown reject");
    expectThrows(IllegalArgumentException.class, () -> svc.secondConfirmAndSettle(1L, tradeId),
        "default strict mode rejects unversioned secondConfirmAndSettle");
    expectThrows(IllegalArgumentException.class, () -> svc.secondConfirmAndSettle(1L, tradeId, currentVersion),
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
    var zeroBlocked = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]);
    check(Integer.valueOf(1).equals(zeroBlocked.get("Result")),
        "0-byte firstConfirm rejected in default strict mode");
    check("OPEN".equals(svc.getSession(tradeId).status()), "live session stays OPEN after 0-byte reject");
    var badLen = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[2]);
    check(Integer.valueOf(1).equals(badLen.get("Result")), "malformed confirm payload length rejected");
    System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
    try {
      check(new TradeTransactionService(db).confirmCooldownMs()
          == TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS,
          "runtime confirmCooldownMs enforces 1000ms minimum floor");
      int ver = svc.getSession(tradeId).version();
      byte[] okVer = new PacketWriter().u32(ver).toByteArray();
      var tooSoon = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, okVer);
      check(Integer.valueOf(1).equals(tooSoon.get("Result")),
          "4-byte confirm still blocked during 1000ms minimum cooldown floor");
      execute(db, "UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 1500 WHERE trade_id='"
          + tradeId + "'");
      byte[] stale = new PacketWriter().u32(ver - 1).toByteArray();
      var staleRes = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, stale);
      check(Integer.valueOf(1).equals(staleRes.get("Result")), "4-byte stale version rejected");
      var okRes = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_FIRST_CONFIRM, okVer);
      check("Bob".equals(okRes.get("Confirmer")), "4-byte matching version accepted");
      var staleSecond = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_SECOND_CONFIRM, okVer);
      check(Integer.valueOf(1).equals(staleSecond.get("Result")), "4-byte stale secondConfirm rejected");
      var zeroSecond = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]);
      check(Integer.valueOf(1).equals(zeroSecond.get("Result")),
          "0-byte secondConfirm rejected in default strict mode");
      byte[] okSecondVer = new PacketWriter().u32(ver + 1).toByteArray();
      var settled = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_SECOND_CONFIRM, okSecondVer);
      check(Integer.valueOf(0).equals(settled.get("Result")), "4-byte matching secondConfirm settles");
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
    var confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
    var settled = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
    check("COMMITTED".equals(settled.status()), "Bob trade commits cleanly");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == g1
        && scalar(db, "SELECT gold FROM game_character WHERE id=2") == g2
        && scalar(db, "SELECT gold FROM game_character WHERE id=3") == g3, "gold conserved");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == d1
        && scalar(db, "SELECT dia FROM game_character WHERE id=2") == d2
        && scalar(db, "SELECT dia FROM game_character WHERE id=3") == d3, "dia conserved");
  }

  private static void verifyDefaultStrictAndLegacyCompatModes() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-compat-");
    try (Database isolatedDb = new Database(dir.resolve("compat.db").toString(), SoloBalance.VANILLA)) {
      execute(isolatedDb, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      execute(isolatedDb, "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      execute(isolatedDb, "INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB')");
      execute(isolatedDb, "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      execute(isolatedDb, "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      execute(isolatedDb, "INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      execute(isolatedDb, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      execute(isolatedDb, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES (2,1,0,2001,0,'Equip_Blade_01',10,'RARE',88.0,1,0,0,3,'ATK+10')");

      var clock = new MutableClock(1_700_000_100_000L);
      var svc = new TradeTransactionService(isolatedDb, clock, 0L);
      String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
      svc.putCurrency(1L, tradeId, "GOLD", 5000L);
      svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
      int staleVersion = svc.getSession(tradeId).version();

      // Default strict mode: switch unset -> unversioned confirm must throw IllegalArgumentException.
      check(!TradeTransactionService.allowLegacyZeroByteConfirm(), "legacy switch disabled by default");
      expectThrows(IllegalArgumentException.class, () -> svc.firstConfirm(2L, tradeId),
          "default strict mode rejects unversioned firstConfirm");
      expectThrows(IllegalArgumentException.class, () -> svc.secondConfirmAndSettle(1L, tradeId),
          "default strict mode rejects unversioned secondConfirmAndSettle");

      // Compat mode + confirmCooldownMs=0: Alice edits 5000 -> 1 gold.
      System.setProperty(TradeTransactionService.ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP, "true");
      System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
      try {
        check(TradeTransactionService.allowLegacyZeroByteConfirm(), "legacy switch enabled");
        clock.advanceMillis(100L);
        svc.putCurrency(1L, tradeId, "GOLD", 1L);
        clock.advanceMillis(2999L);
        try {
          svc.firstConfirm(2L, tradeId);
          throw new AssertionError("expected cooldown rejection at 2999ms");
        } catch (IllegalStateException expected) {
          check("Trade offer recently modified; wait before confirming".equals(expected.getMessage()),
              "unexpected cooldown message: " + expected.getMessage());
        }
        check("OPEN".equals(svc.getSession(tradeId).status()),
            "session stays OPEN when legacy confirm rejected at 2999ms");

        // Advance past 3000ms: stale 4-byte version is still rejected, unversioned confirm succeeds.
        clock.advanceMillis(2L);
        try {
          svc.firstConfirm(2L, tradeId, staleVersion);
          throw new AssertionError("expected Trade version mismatch on stale 4-byte confirm");
        } catch (IllegalStateException expected) {
          check("Trade version mismatch".equals(expected.getMessage()),
              "unexpected version mismatch message: " + expected.getMessage());
        }
        var first = svc.firstConfirm(2L, tradeId);
        check("FIRST_CONFIRMED".equals(first.status()), "legacy unversioned firstConfirm succeeds after 3000ms");
        try {
          svc.secondConfirmAndSettle(1L, tradeId, staleVersion);
          throw new AssertionError("expected Trade version mismatch on stale 4-byte secondConfirm");
        } catch (IllegalStateException expected) {
          check("Trade version mismatch".equals(expected.getMessage()),
              "unexpected secondConfirm mismatch message: " + expected.getMessage());
        }
        var settled = svc.secondConfirmAndSettle(1L, tradeId);
        check("COMMITTED".equals(settled.status()), "legacy unversioned secondConfirm settles after 3000ms");
        check(settled.initiatorGoldAfter() == 4999L && settled.partnerGoldAfter() == 5001L,
            "compat mode settled gold balances");
      } finally {
        System.clearProperty(TradeTransactionService.ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP);
        System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
      }
    }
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
