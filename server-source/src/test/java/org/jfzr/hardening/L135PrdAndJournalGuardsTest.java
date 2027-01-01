/* 【模块职责】验证 L135 强化 PRD 数学单调性/硬保底/跨件穿脱重启隔离、双表保底自愈，以及 StageGoldJournal/TradeJournal 护栏。
 * 【上游入口与下游输出】直接作为独立 Java 主类运行，使用临时 SQLite 库验证 EnhancementJournal、StageGoldJournal、TradeJournal 与 EnhancementPrd。
 * 【线程模型与不变量】单线程独立临时库执行，所有异常分支均核验无脏账本写入且回滚后状态完整。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整保底自愈阈值或账本校验规则后重跑本测试与 ZenithLedgerRegression、ZenithPrdOracle。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.EnhancementJournal;
import org.jfzr.economy.zenith.EnhancementPrd;
import org.jfzr.economy.zenith.StageGoldJournal;
import org.jfzr.economy.zenith.TradeJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12SocialService.TradeEscrowState;

public final class L135PrdAndJournalGuardsTest {
  private static final Random ALWAYS_MISS = new Random(0) {
    @Override
    public double nextDouble() {
      return Math.nextDown(1.0);
    }
  };

  private L135PrdAndJournalGuardsTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l135-prd-journal-guards-");
    Path dbPath = tempDir.resolve("l135.db");
    try {
      verifyPrdMonotonicityAndHardPity();
      verifyCrossItemEquipRestartIsolation(dbPath);
      verifyPitySelfHealingAndGoldReceipt(dbPath);
      verifyStageGoldJournalGuards(dbPath);
      verifyAccountLedgerGuards(dbPath);
      verifyStageAccountJournalGuards(dbPath);
      verifyTradeJournalGuards(dbPath);
      System.out.println("L135_PRD_AND_JOURNAL_GUARDS_OK");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyPrdMonotonicityAndHardPity() {
    for (int level = 0; level <= 14; level++) {
      var profile = EnhancementPrd.profile(level);
      check(profile.cap() >= 1, "level " + level + " cap must be >= 1");
      double previous = -1.0;
      for (int misses = 0; misses < profile.cap(); misses++) {
        double chance = profile.chance(misses);
        check(chance > 0.0 && chance <= 1.0, "level " + level + " chance out of range");
        check(chance >= previous, "level " + level + " PRD chance must be monotonic");
        previous = chance;
      }
      int hardMisses = profile.cap() - 1;
      check(profile.chance(hardMisses) == 1.0, "level " + level + " hard pity must reach 1.0");
      var forecast = profile.forecast(hardMisses);
      check(forecast.guaranteed() && forecast.chargeBps() == 10000,
          "level " + level + " hard pity forecast must be guaranteed");
      var moment = EnhancementPrd.evaluate(profile.slope(), profile.cap());
      double error = Math.abs(moment.expectation() - 1.0 / profile.target());
      check(error < 1e-12, "level " + level + " PRD expectation error >= 1e-12: " + error);
      expectThrows(IllegalArgumentException.class, () -> profile.chance(-1),
          "negative misses must fail");
    }
  }

  private static void verifyCrossItemEquipRestartIsolation(Path dbPath) throws Exception {
    try (var db = openSoloDb(dbPath)) {
      seedSchema(db);
      var service = new EnhanceService(db, ALWAYS_MISS);
      for (int i = 1; i <= 3; i++) {
        var res = service.apply(1L, 0, 0, 1, 20, EnhanceService.MATERIAL);
        check(!res.improved() && res.losses() == i, "gear A miss " + i);
      }
      check(queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=101") == 3L,
          "gear A pity should be 3");
      check(queryLong(db, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=102") == 0L,
          "gear B must not inherit gear A pity (anti-padding)");

      // 穿戴装备 A 后继续强化，保底应连续递增至 4
      exec(db, "UPDATE character_inventory SET equipped=1 WHERE id=101");
      exec(db, "INSERT INTO character_equipment(character_id,slot,instance_id) VALUES(1,'MAIN_WEAPON',101)");
      var wornAttempt = service.applyWorn(1L, 0, 0, 1, 20, EnhanceService.MATERIAL);
      check(!wornAttempt.improved() && wornAttempt.losses() == 4,
          "worn gear A must preserve pity across equip");

      // 卸下装备 A 并重新打开数据库（模拟重启），A 从 4->5，B 独立从 0->1
      exec(db, "DELETE FROM character_equipment WHERE character_id=1 AND instance_id=101");
      exec(db, "UPDATE character_inventory SET equipped=0 WHERE id=101");
    }
    try (var restartedDb = openSoloDb(dbPath)) {
      var service = new EnhanceService(restartedDb, ALWAYS_MISS);
      var gearAAfterRestart = service.apply(1L, 0, 0, 1, 20, EnhanceService.MATERIAL);
      check(!gearAAfterRestart.improved() && gearAAfterRestart.losses() == 5,
          "gear A pity must survive restart");
      var gearBFirst = service.apply(1L, 0, 1, 1, 20, EnhanceService.MATERIAL);
      check(!gearBFirst.improved() && gearBFirst.losses() == 1,
          "gear B must start independently from 0 -> 1");
    }
  }

  private static void verifyPitySelfHealingAndGoldReceipt(Path dbPath) throws Exception {
    try (var db = openSoloDb(dbPath)) {
      // 场景 1：economy_enhance_pity.misses=0 且 legacy=1（典型 legacyFallback 切回场景），单调收敛至 1 不锁死装备
      exec(db, "UPDATE character_inventory SET enhance_level=14 WHERE id=101");
      exec(db, "UPDATE economy_enhance_pity SET level=14, misses=0 WHERE instance_id=101");
      exec(db, "UPDATE solo_enhance_blessing SET misses=1 WHERE instance_id=101");
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        var journal = new EnhancementJournal(conn, 1L, 101L, 201L, EnhanceService.MATERIAL, 50, java.util.List.of());
        int reconciled = journal.prior(14, 1);
        check(reconciled == 1, "prior(14, 1) must monotonically reconcile to 1");
        expectThrows(IllegalArgumentException.class, () -> journal.prior(14, -1),
            "legacy < 0 must reject");
        expectThrows(IllegalArgumentException.class, () -> journal.prior(14, 11),
            "legacy > 10 must reject");
        st.execute("COMMIT");
      }
      check(queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=101") == 1L,
          "reconciled pity must be persisted back to economy_enhance_pity");
      var service = new EnhanceService(db, ALWAYS_MISS);
      var healedAttempt = service.apply(1L, 0, 0, 1, 20, EnhanceService.MATERIAL);
      check(!healedAttempt.improved() && healedAttempt.losses() == 2,
          "equipment must not lock after pity self-healing");

      // 场景 2：value < legacy 且 legacy 超过 cap-1 时，按 cap-1 上界裁剪（level=1, cap=2 => cap-1=1）
      exec(db, "UPDATE character_inventory SET enhance_level=1 WHERE id=101");
      exec(db, "UPDATE economy_enhance_pity SET level=1, misses=0 WHERE instance_id=101");
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        var journal = new EnhancementJournal(conn, 1L, 101L, 201L, EnhanceService.MATERIAL, 49, java.util.List.of());
        int clamped = journal.prior(1, 5);
        check(clamped == 1, "reconciled pity must clamp to cap - 1");
        st.execute("COMMIT");
      }

      // 场景 3：value > 10 && legacy < 10（旧表被截断/重置），保持 value 不降级，并在 apply 同步回写旧表镜像 Math.min(next, 10)
      exec(db, "UPDATE character_inventory SET enhance_level=14 WHERE id=101");
      exec(db, "UPDATE economy_enhance_pity SET level=14, misses=14 WHERE instance_id=101");
      exec(db, "UPDATE solo_enhance_blessing SET misses=0 WHERE instance_id=101");
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        long goldBefore = queryLong(conn, "SELECT gold FROM game_character WHERE id=1");
        int qty = (int) queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id=201");
        var journal = new EnhancementJournal(conn, 1L, 101L, 201L, EnhanceService.MATERIAL, qty, java.util.List.of());
        int preserved = journal.prior(14, 0);
        check(preserved == 14, "pity > 10 must not downgrade when legacy < 10");
        // 核验 apply 拒绝不匹配的 goldAfter 与负手续费
        expectThrows(IllegalArgumentException.class,
            () -> journal.apply(14, 15, 100, goldBefore - 50),
            "mismatched goldAfter must reject");
        expectThrows(IllegalArgumentException.class,
            () -> journal.apply(14, 15, -10, goldBefore + 10),
            "negative fee must reject");
        // 正常扣款与扣材料后调用 apply，应同步回写 solo_enhance_blessing 为 Math.min(15, 10)=10
        exec(conn, "UPDATE game_character SET gold=gold-100 WHERE id=1");
        exec(conn, "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=201");
        journal.apply(14, 15, 100, goldBefore - 100);
        st.execute("COMMIT");
      }
      check(queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=101") == 15L,
          "economy_enhance_pity must advance to 15");
      check(queryLong(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=101") == 10L,
          "solo_enhance_blessing mirror must sync to Math.min(15, 10)=10");
    }
  }

  private static void verifyStageGoldJournalGuards(Path dbPath) throws Exception {
    try (var db = openSoloDb(dbPath); var conn = db.open()) {
      long currentGold = queryLong(conn, "SELECT gold FROM game_character WHERE id=1");
      long txBefore = queryLong(conn, "SELECT count(*) FROM economy_ledger_tx");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.record(conn, 1L, "", currentGold - 100, currentGold, 100L),
          "empty run must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.record(conn, 1L, "   ", currentGold - 100, currentGold, 100L),
          "blank run must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.record(conn, 1L, null, currentGold - 100, currentGold, 100L),
          "null run must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.record(conn, 0L, "run-bad-owner", 0L, 100L, 100L),
          "non-positive owner must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.record(conn, 1L, "run-neg-before", -1L, 99L, 100L),
          "negative before must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.record(conn, 1L, "run-mismatch", currentGold, currentGold + 200L, 200L),
          "after diverging from game_character.gold must reject");
      check(queryLong(conn, "SELECT count(*) FROM economy_ledger_tx") == txBefore,
          "rejected StageGoldJournal calls must not leak ledger tx rows");

      try (var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        exec(conn, "UPDATE game_character SET gold=? WHERE id=1", currentGold + 300L);
        StageGoldJournal.record(conn, 1L, "run-valid-l135", currentGold, currentGold + 300L, 300L);
        st.execute("COMMIT");
      }
      check(queryLong(conn,
          "SELECT count(*) FROM economy_ledger_tx WHERE request_key='stage:ordinary-gold:1:run-valid-l135'") == 1L,
          "valid StageGoldJournal.record must persist");
    }
  }

  private static void verifyAccountLedgerGuards(Path dbPath) throws Exception {
    try (var db = openSoloDb(dbPath); var conn = db.open(); var st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
      var ledger = new UnifiedGameLedgerRepository(conn, 0xC30D, "acct-guard-invalid");
      long sysBefore = queryLong(conn, "SELECT count(*) FROM economy_system_account");
      long jBefore = queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.consumeAccount(11L, "cash_shop", "CASH_POINT", 0L, 100L),
          "consumeAccount units<=0 must reject");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.consumeAccount(11L, "cash_shop", "CASH_POINT", (long) Integer.MAX_VALUE + 1L, 0L),
          "consumeAccount units>MAX_INT must reject");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.consumeAccount(0L, "cash_shop", "CASH_POINT", 10L, 90L),
          "consumeAccount accountId<=0 must reject");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.consumeAccount(11L, "  ", "CASH_POINT", 10L, 90L),
          "consumeAccount blank sink must reject");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.consumeAccount(11L, "cash_shop", "", 10L, 90L),
          "consumeAccount blank asset must reject");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.grantAccount(11L, "stage_clear", "BOUND_CASH", Long.MIN_VALUE, 100L),
          "grantAccount Long.MIN_VALUE must reject without overflow");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.grantAccount(11L, null, "BOUND_CASH", 10L, 110L),
          "grantAccount null source must reject");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.grantAccount(-1L, "stage_clear", "BOUND_CASH", 10L, 110L),
          "grantAccount accountId<=0 must reject");
      expectThrows(BusinessRejectionException.class,
          () -> ledger.grantAccount(11L, "stage_clear", null, 10L, 110L),
          "grantAccount null asset must reject");
      check(queryLong(conn, "SELECT count(*) FROM economy_system_account") == sysBefore,
          "rejected consumeAccount/grantAccount must not dirty economy_system_account");
      check(queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal") == jBefore,
          "rejected consumeAccount/grantAccount must not write journal rows");
      st.execute("ROLLBACK");
    }
  }

  private static void verifyStageAccountJournalGuards(Path dbPath) throws Exception {
    try (var db = openSoloDb(dbPath); var conn = db.open()) {
      long txBefore = queryLong(conn, "SELECT count(*) FROM economy_ledger_tx");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloCash(conn, 0L, 1L, "solo-bad-acc", 100L, 150L, 50L),
          "non-positive accountId must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloCash(conn, 11L, 0L, "solo-bad-owner", 100L, 150L, 50L),
          "non-positive owner must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloCash(conn, 11L, 1L, "  ", 100L, 150L, 50L),
          "blank run must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloBoundCash(conn, 11L, 1L, "solo-neg-before", -1L, 49L, 50L),
          "negative before must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloCash(conn, 11L, 1L, "solo-cash-mismatch", 100L, 150L, 50L),
          "account.cash_point mismatch must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloBoundCash(conn, 11L, 1L, "solo-bound-mismatch", 50L, 80L, 30L),
          "account.bound_cash_point mismatch must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloCash(conn, 999L, 1L, "solo-missing-acc", 0L, 50L, 50L),
          "missing account row must reject");
      expectThrows(SQLException.class,
          () -> StageGoldJournal.recordSoloBoundCash(conn, 12L, 1L, "solo-null-bound", 0L, 20L, 20L),
          "null account.bound_cash_point must reject");
      check(queryLong(conn, "SELECT count(*) FROM economy_ledger_tx") == txBefore,
          "rejected StageGoldJournal account calls must not leak ledger tx rows");

      try (var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        exec(conn, "UPDATE account SET cash_point=150, bound_cash_point=80 WHERE id=11");
        StageGoldJournal.recordSoloCash(conn, 11L, 1L, "solo-valid-l135", 100L, 150L, 50L);
        StageGoldJournal.recordSoloBoundCash(conn, 11L, 1L, "solo-valid-l135", 50L, 80L, 30L);
        st.execute("COMMIT");
      }
      long txAfterValid = queryLong(conn, "SELECT count(*) FROM economy_ledger_tx");
      check(txAfterValid == txBefore + 2L, "valid solo cash and bound cash must persist");
      expectThrows(BusinessRejectionException.class,
          () -> StageGoldJournal.recordSoloCash(conn, 11L, 1L, "solo-valid-l135", 100L, 150L, 50L),
          "duplicate solo cash request_key must reject");
      expectThrows(BusinessRejectionException.class,
          () -> StageGoldJournal.recordSoloBoundCash(conn, 11L, 1L, "solo-valid-l135", 50L, 80L, 30L),
          "duplicate solo bound cash request_key must reject");
      check(queryLong(conn, "SELECT count(*) FROM economy_ledger_tx") == txAfterValid,
          "duplicate solo account calls must not leak ledger tx rows");
    }
  }

  private static void verifyTradeJournalGuards(Path dbPath) throws Exception {
    try (var db = openSoloDb(dbPath); var conn = db.open()) {
      // 1. 负交易金币拒绝
      try (var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        seedLockedEscrow(conn, "trade-neg", 1, 2, -100L, 0L, 0L, 0L);
        var before = new TradeEscrowState("trade-neg", 1, 2, "P2", -100L, 0L, 0L, 0L, Set.of(), Set.of(), "LOCKED");
        var after = new TradeEscrowState("trade-neg", 1, 2, "P2", 0L, 0L, -100L, 0L, Set.of(), Set.of(), "COMMITTED");
        var journal = new TradeJournal(conn, before, after, null);
        long goldA = queryLong(conn, "SELECT gold FROM game_character WHERE id=1");
        long goldB = queryLong(conn, "SELECT gold FROM game_character WHERE id=2");
        expectThrows(BusinessRejectionException.class,
            () -> journal.wallet(conn, new long[] {goldA, 1000L}, new long[] {goldB, 1000L},
                new long[] {goldA, 1000L}, new long[] {goldB, 1000L}),
            "negative trade gold must reject");
        st.execute("ROLLBACK");
      }

      // 2. 整数溢出拒绝（startA - 0 + b 溢出 long）
      try (var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        long nearMax = Long.MAX_VALUE - 10L;
        exec(conn, "UPDATE game_character SET gold=? WHERE id=1", nearMax);
        exec(conn, "UPDATE game_character SET gold=? WHERE id=2", 100L);
        seedLockedEscrow(conn, "trade-ovf", 1, 2, 0L, 50L, 0L, 0L);
        var before = new TradeEscrowState("trade-ovf", 1, 2, "P2", 0L, 0L, 50L, 0L, Set.of(), Set.of(), "LOCKED");
        var after = new TradeEscrowState("trade-ovf", 1, 2, "P2", 50L, 0L, 0L, 0L, Set.of(), Set.of(), "COMMITTED");
        var journal = new TradeJournal(conn, before, after, null);
        long wrappedEndA = nearMax + 50L;
        exec(conn, "UPDATE game_character SET gold=? WHERE id=1", wrappedEndA);
        exec(conn, "UPDATE game_character SET gold=? WHERE id=2", 50L);
        expectThrows(BusinessRejectionException.class,
            () -> journal.wallet(conn, new long[] {nearMax, 1000L}, new long[] {100L, 1000L},
                new long[] {wrappedEndA, 1000L}, new long[] {50L, 1000L}),
            "long overflow in trade settlement must reject");
        st.execute("ROLLBACK");
      }

      // 3. 正常双边交易通过
      try (var st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        long startGoldA = queryLong(conn, "SELECT gold FROM game_character WHERE id=1");
        long startGoldB = queryLong(conn, "SELECT gold FROM game_character WHERE id=2");
        seedLockedEscrow(conn, "trade-ok", 1, 2, 200L, 50L, 100L, 40L);
        var before = new TradeEscrowState("trade-ok", 1, 2, "P2", 200L, 100L, 50L, 40L, Set.of(), Set.of(), "LOCKED");
        var after = new TradeEscrowState("trade-ok", 1, 2, "P2", 50L, 40L, 200L, 100L, Set.of(), Set.of(), "COMMITTED");
        var journal = new TradeJournal(conn, before, after, null);
        long endGoldA = startGoldA - 200L + 50L;
        long endGoldB = startGoldB - 50L + 200L;
        long endDiaA = 1000L - 100L + (40L - 40L / 20L);
        long endDiaB = 1000L - 40L + (100L - 100L / 20L);
        exec(conn, "UPDATE game_character SET gold=?, dia=? WHERE id=1", endGoldA, endDiaA);
        exec(conn, "UPDATE game_character SET gold=?, dia=? WHERE id=2", endGoldB, endDiaB);
        journal.wallet(conn, new long[] {startGoldA, 1000L}, new long[] {startGoldB, 1000L},
            new long[] {endGoldA, endDiaA}, new long[] {endGoldB, endDiaB});
        st.execute("COMMIT");
      }
      check(queryLong(conn,
          "SELECT count(*) FROM economy_ledger_tx WHERE request_key='trade:trade-ok'") == 1L,
          "valid trade settlement must persist");
    }
  }

  private static void seedSchema(Database db) throws SQLException {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER, bound_cash_point INTEGER)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
          + "slot_index INTEGER NOT NULL, slot_key TEXT NOT NULL, item_row_id INTEGER NOT NULL, "
          + "item_id TEXT NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
          + "enhance_level INTEGER NOT NULL DEFAULT 0, grade TEXT NOT NULL DEFAULT 'RARE')");
      st.execute("CREATE TABLE character_equipment("
          + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, instance_id INTEGER NOT NULL)");
      st.execute("CREATE TABLE equipment_slot_map("
          + "slot TEXT PRIMARY KEY, enabled INTEGER NOT NULL, equip_tab TEXT NOT NULL, "
          + "tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL)");
      st.execute("CREATE TABLE ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, ItemLevel TEXT NOT NULL, "
          + "EquipInfo_EquipPart TEXT NOT NULL, EnhanceInfo_Enable TEXT NOT NULL, "
          + "Grade TEXT NOT NULL, InventoryTab TEXT NOT NULL)");
      st.execute("CREATE TABLE solo_enhance_blessing("
          + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute("CREATE TABLE p12_trade_escrow("
          + "trade_id TEXT PRIMARY KEY, state TEXT NOT NULL, initiator_id INTEGER NOT NULL, "
          + "partner_id INTEGER NOT NULL, gold_a INTEGER NOT NULL, gold_b INTEGER NOT NULL, "
          + "dia_a INTEGER NOT NULL, dia_b INTEGER NOT NULL, items_a TEXT NOT NULL, items_b TEXT NOT NULL)");

      st.execute("INSERT INTO account VALUES(11, 100, 50)");
      st.execute("INSERT INTO account VALUES(12, NULL, NULL)");
      st.execute("INSERT INTO game_character VALUES(1, 5000000, 1000)");
      st.execute("INSERT INTO game_character VALUES(2, 5000000, 1000)");
      st.execute("INSERT INTO equipment_slot_map VALUES('MAIN_WEAPON', 1, 'BASIC', 0, 0)");
      st.execute("INSERT INTO ItemInfo VALUES(1, 'TestSword', '65', 'MAIN_WEAPON', 'TRUE', 'RARE', 'EQUIPMENT_TAB')");
      st.execute("INSERT INTO ItemInfo VALUES(2, '" + EnhanceService.MATERIAL
          + "', '1', '', 'FALSE', 'LOW', 'CONSUME_TAB')");
      st.execute("INSERT INTO character_inventory VALUES(101, 1, 0, 0, '0:0', 1, 'TestSword', 9001, 0, 1, 0, 14, 'RARE')");
      st.execute("INSERT INTO character_inventory VALUES(102, 1, 0, 1, '0:1', 1, 'TestSword', 9002, 0, 1, 0, 14, 'RARE')");
      st.execute("INSERT INTO character_inventory VALUES(201, 1, 1, 20, '1:20', 2, '"
          + EnhanceService.MATERIAL + "', 9003, 0, 56, 0, 0, 'LOW')");
    }
  }

  private static void seedLockedEscrow(
      Connection conn, String tradeId, int a, int b, long goldA, long goldB, long diaA, long diaB)
      throws SQLException {
    exec(conn,
        "INSERT INTO p12_trade_escrow(trade_id,state,initiator_id,partner_id,gold_a,gold_b,dia_a,dia_b,items_a,items_b) "
            + "VALUES(?,'LOCKED',?,?,?,?,?,?,'','')",
        tradeId, a, b, goldA, goldB, diaA, diaB);
  }

  private static Database openSoloDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.from(new Properties()));
  }

  private static void exec(Database db, String sql, Object... args) throws SQLException {
    try (var conn = db.open()) {
      exec(conn, sql, args);
    }
  }

  private static void exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (var conn = db.open()) {
      return queryLong(conn, sql);
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "expected row for: " + sql);
      return rs.getLong(1);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable actual) {
      if (expected.isInstance(actual)) {
        return;
      }
      throw new AssertionError(message + " (unexpected " + actual.getClass().getName() + ")", actual);
    }
    throw new AssertionError(message + " (expected " + expected.getSimpleName() + ")");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
