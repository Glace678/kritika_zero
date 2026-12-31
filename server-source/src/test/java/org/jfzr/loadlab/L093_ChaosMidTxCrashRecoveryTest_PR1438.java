/* 【模块职责】复现 ReproA/ReproE3 缺陷并验收 L093 交易托管守卫与逻辑尸检守卫的故障恢复能力。
 * 【上游入口与下游输出】直接驱动 P12SocialService、P12StockSaveBridge、SaveGuardianService 与 L093 守卫类。
 * 【线程模型与不变量】独立临时 SQLite 文件与隔离角色 ID；故障时内存与磁盘差异为 0，干净回滚库尸检误报为 0。
 * 【修改后的验证入口】javac --release 21 编译并以 java org.jfzr.loadlab.L093_ChaosMidTxCrashRecoveryTest 执行。
 */

package org.jfzr.loadlab;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard.EscrowMemorySnapshot;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard.ReconciliationReport;
import org.jfzr.redteam.guards.L093_SaveGuardianAutopsyGuard;
import org.jfzr.redteam.guards.L093_SaveGuardianAutopsyGuard.AutopsyResult;
import org.jfzr.session.Session;

/** Standalone JDK 21 chaos recovery verification suite for Loop L093 guard capsules. */
public final class L093_ChaosMidTxCrashRecoveryTest_PR1438 {
  private static final int CHAR_A = 93001;
  private static final int CHAR_B = 93002;
  private static final String NAME_A = "L093HeroA";
  private static final String NAME_B = "L093HeroB";

  private L093_ChaosMidTxCrashRecoveryTest_PR1438() {}

  public static void main(String[] args) throws Exception {
    String prevCooldown = System.getProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
    try {
      verifyBaselineReproAAndReproE3();
      verifyGuardedReproAAndCleanAutopsy();
      verifyAllSevenPathsUnderIoAndBusyFaults();
      verifyTradeEscrowItemsHeldOrphanAndCleanReturn();
      System.out.println("L093_CHAOS_RECOVERY_ALL_PASSED");
    } finally {
      restoreCooldownProperty(prevCooldown);
    }
  }

  private static void verifyBaselineReproAAndReproE3() throws Exception {
    Path dir = Files.createTempDirectory("l093-baseline-");
    Path dbPath = dir.resolve("baseline.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String tradeId = driveToLockedTrade(dao);
      installFaultTrigger(db, "game_character", "UPDATE", "SQLITE_IOERR: injected commit I/O fault");
      boolean commitThrew = invokeSecondConfirmExpectFailure(dao);
      dropFaultTrigger(db, "l093_fault_trg");
      check(commitThrew, "Baseline ReproA expected commit failure under SQLITE_IOERR");
      TradeEscrowState memA = P12SocialService.currentTrade(CHAR_A);
      TradeEscrowState memB = P12SocialService.currentTrade(CHAR_B);
      String dbState = dao.loadTradeEscrowState(tradeId);
      int cancelResult = sendTradeOp(dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      String dbAfterCancel = dao.loadTradeEscrowState(tradeId);
      check(memA == null && memB == null, "Baseline ReproA expected memA=null and memB=null");
      check("LOCKED".equals(dbState), "Baseline ReproA expected db=LOCKED, got " + dbState);
      check(cancelResult == 1, "Baseline ReproA expected cancelResult=1, got " + cancelResult);
      check("LOCKED".equals(dbAfterCancel), "Baseline ReproA expected dbAfterCancel=LOCKED");
      ReconciliationReport tear = L093_P12TradeEscrowGuard.reconcile(dbPath, Map.of());
      check(!tear.consistent() && tear.dbOnlyActiveTradeIds().contains(tradeId + ":LOCKED"),
          "Reconcile must detect ReproA DB-only LOCKED orphan: " + tear);
      verifyBaselineReproE3AndAutopsyBlock(dbPath, tradeId);
      System.out.println(
          "[PASS] Baseline ReproA+ReproE3 observed: tradeId=" + tradeId
              + " memA=null memB=null db=" + dbState + " cancelResult=" + cancelResult
              + " dbAfterCancel=" + dbAfterCancel + " autopsyBlocked=true");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyBaselineReproE3AndAutopsyBlock(Path dbPath, String tradeId)
      throws Exception {
    SaveGuardianService guardian = new SaveGuardianService(dbPath, 2);
    try {
      Path manifest = guardian.snapshot();
      boolean orphanSnapshotOk = manifest != null && Files.isRegularFile(manifest);
      boolean orphanRecover = guardian.recoverIfNeeded();
      check(orphanSnapshotOk, "Baseline ReproE3 expected SaveGuardianService.snapshot() to succeed");
      check(!orphanRecover, "Baseline ReproE3 expected SaveGuardianService.recoverIfNeeded()=false");
    } finally {
      guardian.close();
    }
    AutopsyResult autopsy = L093_SaveGuardianAutopsyGuard.inspect(dbPath, Set.of());
    check(autopsy.physicallyHealthy(), "Orphan DB must be physicallyHealthy=true");
    check(!autopsy.logicallyHealthy(), "Orphan DB must be logicallyHealthy=false");
    check(!autopsy.healthy(), "Orphan DB must fail combined healthy()");
    check(autopsy.orphanReasons().stream().anyMatch(r -> r.contains(tradeId)),
        "Autopsy reasons must cite orphan tradeId=" + tradeId + ": " + autopsy.orphanReasons());
    boolean blocked = false;
    try {
      L093_SaveGuardianAutopsyGuard.assertSnapshotSafe(dbPath, Set.of());
    } catch (IllegalStateException expected) {
      blocked = true;
    }
    check(blocked, "assertSnapshotSafe must throw IllegalStateException on orphan DB");
  }

  private static void verifyGuardedReproAAndCleanAutopsy() throws Exception {
    Path dir = Files.createTempDirectory("l093-guarded-");
    Path dbPath = dir.resolve("guarded.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String tradeId = "tr-l093-guarded-1";
      InMemoryBook book = new InMemoryBook();
      TradeEscrowState locked = new TradeEscrowState(
          tradeId, CHAR_A, CHAR_B, NAME_B, 100L, 0L, 50L, 0L, Set.of(), Set.of(), "LOCKED");
      book.put(locked, CHAR_A, 1000L, Map.of(), null);
      persistRow(dao, locked);
      installFaultTrigger(db, "game_character", "UPDATE", "SQLITE_IOERR: injected commit I/O fault");
      TradeEscrowState committed = new TradeEscrowState(
          tradeId, CHAR_A, CHAR_B, NAME_B, 50L, 0L, 100L, 0L, Set.of(), Set.of(), "COMMITTED");
      boolean threw = executeGuardedCommitExpectFailure(dao, book, locked, committed);
      dropFaultTrigger(db, "l093_fault_trg");
      check(threw, "Guarded commit must propagate SQLITE_IOERR instead of swallowing");
      check(book.currentTrade(CHAR_A) != null && "LOCKED".equals(book.currentTrade(CHAR_A).status()),
          "Guarded commit failure must preserve Party A LOCKED memory state");
      check(book.currentTrade(CHAR_B) != null && "LOCKED".equals(book.currentTrade(CHAR_B).status()),
          "Guarded commit failure must preserve Party B LOCKED memory state");
      ReconciliationReport afterFault = L093_P12TradeEscrowGuard.reconcile(dbPath, book.tradesById);
      check(afterFault.consistent(), "Zero tear expected after guarded commit fault: " + afterFault);
      AutopsyResult activeAutopsy = L093_SaveGuardianAutopsyGuard.inspect(dbPath, Set.of(tradeId));
      check(activeAutopsy.healthy(), "Legitimate in-memory LOCKED trade must not trigger false positive");
      int cancelResult = executeGuardedCancel(dao, book, tradeId);
      check(cancelResult == 0, "Post-fault cancel must succeed with Result=0, got " + cancelResult);
      check(book.currentTrade(CHAR_A) == null && book.currentTrade(CHAR_B) == null,
          "Post-cancel memory indices must be cleared");
      String reopenedState = readTradeStateFreshConnection(dbPath, tradeId);
      check("ROLLED_BACK".equals(reopenedState),
          "Reopened SQLite must show ROLLED_BACK, got " + reopenedState);
      ReconciliationReport afterCancel = L093_P12TradeEscrowGuard.reconcile(dbPath, book.tradesById);
      check(afterCancel.consistent(), "Post-cancel reconcile must be consistent: " + afterCancel);
      AutopsyResult cleanAutopsy = L093_SaveGuardianAutopsyGuard.inspect(dbPath, Set.of());
      check(cleanAutopsy.physicallyHealthy() && cleanAutopsy.logicallyHealthy(),
          "Clean rolled-back DB must pass autopsy with 0 false positives: " + cleanAutopsy);
      System.out.println(
          "[PASS] Guarded ReproA+Cancel+Autopsy verified: cancelResult=0 reopenedDb="
              + reopenedState + " cleanAutopsy=" + cleanAutopsy.diagnosticSummary());
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyAllSevenPathsUnderIoAndBusyFaults() throws Exception {
    List<String> faults = List.of(
        "SQLITE_IOERR: injected disk I/O error",
        "SQLITE_BUSY: database is locked");
    List<String> paths = List.of(
        "handleTradeBegin",
        "handleTradeAnswer",
        "handleTradePutGold",
        "handleTradePutItem",
        "handleFirstConfirm",
        "handleCancel",
        "commitAtomicTrade");
    Path dir = Files.createTempDirectory("l093-7paths-");
    Path dbPath = dir.resolve("seven_paths.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        dao.ensureSchema(conn);
      }
      int idx = 0;
      for (String fault : faults) {
        for (String pathName : paths) {
          idx++;
          verifySinglePathFaultRollback(db, dbPath, dao, pathName, fault, idx);
        }
      }
      System.out.println("[PASS] All 7 trade paths x 2 SQLite faults (14/14) verified with 0 tear");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifySinglePathFaultRollback(
      Database db, Path dbPath, P12WaveStateDao dao, String pathName, String faultMsg, int seq)
      throws Exception {
    InMemoryBook book = new InMemoryBook();
    String tradeId = "tr-l093-p" + seq;
    TradeEscrowState initial = initialStateForPath(pathName, tradeId);
    if (initial != null) {
      book.put(initial, "LOCKED".equals(initial.status()) ? CHAR_A : null, 500L, Map.of(), null);
      persistRow(dao, initial);
    }
    EscrowMemorySnapshot snap = book.snapshot(tradeId);
    String targetTable = "commitAtomicTrade".equals(pathName) ? "game_character" : "p12_trade_escrow";
    String triggerEvent = initial == null ? "INSERT" : "UPDATE";
    installFaultTrigger(db, targetTable, triggerEvent, faultMsg);
    boolean threw = false;
    try {
      executeGuardedPathMutation(dao, book, snap, pathName, tradeId);
    } catch (RuntimeException expected) {
      threw = true;
    } finally {
      dropFaultTrigger(db, "l093_fault_trg");
    }
    check(threw, pathName + " under " + faultMsg + " must propagate persistence failure");
    check(java.util.Objects.equals(book.tradesById.get(tradeId), initial),
        pathName + " must restore exact pre-mutation TradeEscrowState");
    ReconciliationReport report = L093_P12TradeEscrowGuard.reconcile(dbPath, book.tradesById);
    check(report.consistent(), pathName + " under " + faultMsg + " produced tear: " + report);
    if (initial != null) {
      persistRow(dao, withStatus(initial, "ROLLED_BACK"));
    }
  }

  private static void executeGuardedPathMutation(
      P12WaveStateDao dao,
      InMemoryBook book,
      EscrowMemorySnapshot snap,
      String pathName,
      String tradeId) {
    if ("commitAtomicTrade".equals(pathName)) {
      TradeEscrowState before = snap.state();
      TradeEscrowState after = new TradeEscrowState(
          before.tradeId(), before.initiatorId(), before.partnerId(), before.targetName(),
          before.partnerGold(), before.partnerDia(), before.gold(), before.dia(),
          before.itemsB(), before.itemsA(), "COMMITTED");
      L093_P12TradeEscrowGuard.executeAtomicCommit(
          snap,
          () -> P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after, "", ""),
          () -> book.remove(tradeId),
          () -> book.remove(tradeId),
          book::restore);
      return;
    }
    TradeEscrowState mutated = nextStateForPath(pathName, tradeId, snap.state());
    L093_P12TradeEscrowGuard.runWithSnapshotRollback(
        snap,
        () -> applyMemoryMutation(book, pathName, tradeId, mutated),
        () -> persistRow(dao, mutated),
        book::restore);
  }

  private static void verifyTradeEscrowItemsHeldOrphanAndCleanReturn() throws Exception {
    Path dir = Files.createTempDirectory("l093-items-");
    Path dbPath = dir.resolve("live_items.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockCharacters(db);
      TradeTransactionService svc = new TradeTransactionService(db);
      String liveId = svc.beginTrade(CHAR_A, NAME_B).tradeId();
      svc.answerTrade(CHAR_B, liveId, true);
      executeSql(db,
          "UPDATE trade_sessions SET status='FIRST_CONFIRMED', first_confirmer_id=93001 "
              + "WHERE trade_id='" + liveId + "'");
      executeSql(db,
          "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,"
              + "item_row_id,grade,durability,stack_count,enhance_level,option_choice,tab,"
              + "origin_slot,state) VALUES('" + liveId + "',93001,77001,77001,'item_sword',1,"
              + "'RARE',100.0,1,0,'',0,0,'HELD')");
      AutopsyResult orphan = L093_SaveGuardianAutopsyGuard.inspect(dbPath, Set.of());
      check(orphan.physicallyHealthy() && !orphan.logicallyHealthy(),
          "HELD trade_escrow_items without active session must fail logical autopsy");
      check(orphan.orphanReasons().stream().anyMatch(r -> r.contains("trade_escrow_items")),
          "Autopsy must report trade_escrow_items HELD orphan: " + orphan.orphanReasons());
      executeSql(db, "UPDATE trade_escrow_items SET state='RETURNED' WHERE trade_id='" + liveId + "'");
      executeSql(db, "UPDATE trade_sessions SET status='ROLLED_BACK' WHERE trade_id='" + liveId + "'");
      AutopsyResult clean = L093_SaveGuardianAutopsyGuard.inspect(dbPath, Set.of());
      check(clean.physicallyHealthy() && clean.logicallyHealthy() && clean.orphanReasons().isEmpty(),
          "Returned trade_escrow_items and ROLLED_BACK session must pass autopsy: " + clean);
      System.out.println("[PASS] trade_escrow_items(HELD) orphan detection & clean return verified");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static String driveToLockedTrade(P12WaveStateDao dao) {
    byte[] beginBody = encodeWideString(NAME_B);
    sendTradeOp(dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_BEGIN, beginBody);
    byte[] answerBody = new PacketWriter().u32(0).toByteArray();
    sendTradeOp(dao, CHAR_B, NAME_B, P12SocialService.OP_TRADE_ANSWER, answerBody);
    byte[] goldBody = new PacketWriter().u32(100).u32(0).toByteArray();
    sendTradeOp(dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_PUT_GOLD, goldBody);
    sendTradeOp(dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]);
    TradeEscrowState locked = P12SocialService.currentTrade(CHAR_A);
    check(locked != null && "LOCKED".equals(locked.status()), "Expected LOCKED trade before commit");
    return locked.tradeId();
  }

  private static boolean invokeSecondConfirmExpectFailure(P12WaveStateDao dao) {
    try {
      sendTradeOp(dao, CHAR_B, NAME_B, P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]);
      return false;
    } catch (RuntimeException expected) {
      return true;
    }
  }

  private static boolean executeGuardedCommitExpectFailure(
      P12WaveStateDao dao,
      InMemoryBook book,
      TradeEscrowState locked,
      TradeEscrowState committed) {
    EscrowMemorySnapshot snap = book.snapshot(locked.tradeId());
    try {
      L093_P12TradeEscrowGuard.executeAtomicCommit(
          snap,
          () -> P12StockSaveBridge.commitBilateralTradeAtomic(dao, locked, committed, "", ""),
          () -> book.remove(locked.tradeId()),
          () -> book.remove(locked.tradeId()),
          book::restore);
      return false;
    } catch (RuntimeException expected) {
      return true;
    }
  }

  private static int executeGuardedCancel(P12WaveStateDao dao, InMemoryBook book, String tradeId) {
    EscrowMemorySnapshot snap = book.snapshot(tradeId);
    TradeEscrowState existing = snap.state();
    if (existing == null) {
      return 1;
    }
    TradeEscrowState rolledBack = withStatus(existing, "ROLLED_BACK");
    L093_P12TradeEscrowGuard.runWithSnapshotRollback(
        snap,
        () -> book.remove(tradeId),
        () -> persistRow(dao, rolledBack),
        book::restore);
    return 0;
  }

  private static int sendTradeOp(
      P12WaveStateDao dao, int charId, String accountName, int opcode, byte[] body) {
    Session session = new Session("s-" + charId, null, null);
    session.account(accountName);
    session.characterId(charId);
    Map<String, Object> overrides = new HashMap<>();
    P12SocialService.handleWave3(
        dao, charId, session, "TradeSystem", new Packet(opcode, body), overrides);
    Object res = overrides.get("Result");
    return res instanceof Number num ? num.intValue() : 0;
  }

  private static void seedStockCharacters(Database db) throws Exception {
    db.applySchema();
    executeSql(db, "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(93001, 'accA', 'h')");
    executeSql(db, "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(93002, 'accB', 'h')");
    executeSql(db,
        "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, gold, dia) "
            + "VALUES(93001, 93001, 0, 'L093HeroA', 1000, 100)");
    executeSql(db,
        "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, gold, dia) "
            + "VALUES(93002, 93002, 0, 'L093HeroB', 1000, 100)");
  }

  private static void installFaultTrigger(
      Database db, String table, String event, String errorMessage) throws Exception {
    String sql =
        "CREATE TRIGGER l093_fault_trg BEFORE "
            + event
            + " ON "
            + table
            + " BEGIN SELECT RAISE(ABORT, '"
            + errorMessage.replace("'", "''")
            + "'); END";
    executeSql(db, sql);
  }

  private static void dropFaultTrigger(Database db, String name) throws Exception {
    executeSql(db, "DROP TRIGGER IF EXISTS " + name);
  }

  private static void executeSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static String readTradeStateFreshConnection(Path dbPath, String tradeId) throws Exception {
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath().normalize().toUri() + "?mode=ro";
    try (Connection conn = DriverManager.getConnection(url);
        PreparedStatement stmt =
            conn.prepareStatement("SELECT state FROM p12_trade_escrow WHERE trade_id = ?")) {
      stmt.setString(1, tradeId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void persistRow(P12WaveStateDao dao, TradeEscrowState state) {
    String itemsA = state.itemsA().stream().sorted().map(String::valueOf)
        .collect(java.util.stream.Collectors.joining(","));
    String itemsB = state.itemsB().stream().sorted().map(String::valueOf)
        .collect(java.util.stream.Collectors.joining(","));
    dao.upsertTradeEscrow(
        state.tradeId(), state.initiatorId(), state.partnerId(),
        state.gold(), state.partnerGold(), state.dia(), state.partnerDia(),
        itemsA, itemsB, state.status());
  }

  private static TradeEscrowState initialStateForPath(String pathName, String tradeId) {
    return switch (pathName) {
      case "handleTradeBegin" -> null;
      case "handleTradeAnswer" -> new TradeEscrowState(
          tradeId, CHAR_A, CHAR_B, NAME_B, 0L, 0L, 0L, 0L, Set.of(), Set.of(), "PENDING");
      case "handleTradePutGold", "handleTradePutItem", "handleFirstConfirm" -> new TradeEscrowState(
          tradeId, CHAR_A, CHAR_B, NAME_B, 10L, 0L, 0L, 0L, Set.of(), Set.of(), "OPEN");
      case "handleCancel", "commitAtomicTrade" -> new TradeEscrowState(
          tradeId, CHAR_A, CHAR_B, NAME_B, 100L, 0L, 50L, 0L, Set.of(), Set.of(), "LOCKED");
      default -> throw new IllegalArgumentException(pathName);
    };
  }

  private static TradeEscrowState nextStateForPath(
      String pathName, String tradeId, TradeEscrowState current) {
    return switch (pathName) {
      case "handleTradeBegin" -> new TradeEscrowState(
          tradeId, CHAR_A, 0, NAME_B, 0L, 0L, 0L, 0L, Set.of(), Set.of(), "PENDING");
      case "handleTradeAnswer" -> withStatus(current, "OPEN");
      case "handleTradePutGold" -> new TradeEscrowState(
          tradeId, CHAR_A, CHAR_B, NAME_B, 250L, 0L, 0L, 0L, Set.of(), Set.of(), "ESCROW");
      case "handleTradePutItem" -> new TradeEscrowState(
          tradeId, CHAR_A, CHAR_B, NAME_B, 10L, 0L, 0L, 0L, Set.of(88001L), Set.of(), "ESCROW");
      case "handleFirstConfirm" -> withStatus(current, "LOCKED");
      case "handleCancel" -> withStatus(current, "ROLLED_BACK");
      default -> throw new IllegalArgumentException(pathName);
    };
  }

  private static void applyMemoryMutation(
      InMemoryBook book, String pathName, String tradeId, TradeEscrowState mutated) {
    if ("handleCancel".equals(pathName)) {
      book.remove(tradeId);
      return;
    }
    Integer approver = "handleFirstConfirm".equals(pathName) ? CHAR_A : null;
    Map<Long, Integer> qty = "handleTradePutItem".equals(pathName) ? Map.of(88001L, 1) : Map.of();
    String pending = "handleTradeBegin".equals(pathName) ? NAME_B : null;
    book.put(mutated, approver, System.currentTimeMillis(), qty, pending);
  }

  private static TradeEscrowState withStatus(TradeEscrowState src, String status) {
    return new TradeEscrowState(
        src.tradeId(), src.initiatorId(), src.partnerId(), src.targetName(),
        src.gold(), src.dia(), src.partnerGold(), src.partnerDia(),
        src.itemsA(), src.itemsB(), status);
  }

  private static byte[] encodeWideString(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    int codeUnits = text.length() + 1;
    byte[] out = new byte[2 + codeUnits * 2];
    out[0] = (byte) (codeUnits & 0xFF);
    out[1] = (byte) ((codeUnits >>> 8) & 0xFF);
    System.arraycopy(utf16, 0, out, 2, utf16.length);
    return out;
  }

  private static void restoreCooldownProperty(String prev) {
    if (prev == null) {
      System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    } else {
      System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, prev);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  /** Local mirror of TradeEscrowBook maps to exercise guard rollback without touching src/main. */
  private static final class InMemoryBook {
    final Map<String, TradeEscrowState> tradesById = new LinkedHashMap<>();
    final Map<Integer, String> charToTrade = new ConcurrentHashMap<>();
    final Map<String, Integer> firstApprover = new ConcurrentHashMap<>();
    final Map<String, Long> offerUpdatedMs = new ConcurrentHashMap<>();
    final Map<String, Map<Long, Integer>> quantities = new ConcurrentHashMap<>();
    final Map<String, String> pendingByTarget = new ConcurrentHashMap<>();

    TradeEscrowState currentTrade(int charId) {
      String id = charToTrade.get(charId);
      return id == null ? null : tradesById.get(id);
    }

    EscrowMemorySnapshot snapshot(String tradeId) {
      TradeEscrowState state = tradesById.get(tradeId);
      String pendingKey = state != null && tradeId.equals(pendingByTarget.get(state.targetName()))
          ? state.targetName() : null;
      return EscrowMemorySnapshot.capture(
          tradeId, state, firstApprover.get(tradeId), offerUpdatedMs.get(tradeId),
          quantities.getOrDefault(tradeId, Map.of()), pendingKey);
    }

    void put(
        TradeEscrowState state,
        Integer approver,
        Long updatedMs,
        Map<Long, Integer> qty,
        String pendingKey) {
      tradesById.put(state.tradeId(), state);
      if (state.initiatorId() > 0) {
        charToTrade.put(state.initiatorId(), state.tradeId());
      }
      if (state.partnerId() > 0) {
        charToTrade.put(state.partnerId(), state.tradeId());
      }
      if (approver != null) {
        firstApprover.put(state.tradeId(), approver);
      }
      if (updatedMs != null) {
        offerUpdatedMs.put(state.tradeId(), updatedMs);
      }
      if (qty != null && !qty.isEmpty()) {
        quantities.put(state.tradeId(), Map.copyOf(qty));
      }
      if (pendingKey != null) {
        pendingByTarget.put(pendingKey, state.tradeId());
      }
    }

    void remove(String tradeId) {
      TradeEscrowState existing = tradesById.remove(tradeId);
      firstApprover.remove(tradeId);
      offerUpdatedMs.remove(tradeId);
      quantities.remove(tradeId);
      if (existing == null) {
        return;
      }
      if (existing.initiatorId() > 0) {
        charToTrade.remove(existing.initiatorId(), tradeId);
      }
      if (existing.partnerId() > 0) {
        charToTrade.remove(existing.partnerId(), tradeId);
      }
      if (existing.targetName() != null) {
        pendingByTarget.remove(existing.targetName(), tradeId);
      }
    }

    void restore(EscrowMemorySnapshot snap) {
      remove(snap.tradeId());
      if (snap.existed()) {
        put(snap.state(), snap.firstApprover(), snap.offerUpdatedMs(),
            snap.quantities(), snap.pendingTargetKey());
      }
    }
  }
}
