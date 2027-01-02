// 【模块职责】L067 实弹靶场测试：复现回退锁单顺序撕裂并验证 L067_FallbackLockOrderGuard 封堵与合法落盘。
// 【上游入口与下游输出】运行于隔离临时 SQLite 库，调用 P12SocialService、TradeEscrowBook 与 L067_FallbackLockOrderGuard。
// 【线程模型与不变量】所有临时库、内存托管索引、批处理引擎与系统属性均在 finally 清理，不污染存量业务代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac --release 21 编译并运行本类 main 入口。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.TradeEscrowBook;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L067_FallbackLockOrderGuard;
import org.jfzr.redteam.guards.L067_FallbackLockOrderGuard.LockTransitionResult;
import org.jfzr.session.Session;

public final class L067_FallbackLockTearFuzzTest {
  private static final long MISSING_PARTNER_UID = 999_999L;
  private static final long VALID_INITIATOR_UID = 1001L;
  private static final long VALID_PARTNER_UID = 2001L;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L067_FallbackLockTearFuzzTest() {}

  public static void main(String[] args) throws Exception {
    String prevCooldown = System.getProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "1000");
    try {
      verifyBaselineFallbackLockTearReproduced();
      verifyGuardedMissingUidKeepsDatabaseUnpolluted();
      verifyGuardedLegitimateAssetsPersistLocked();
      verifyFailClosedEdgeCasesAndFuzzMatrix();
      System.out.println("PASS L067_FallbackLockTearFuzzTest checks=" + CHECKS.get());
    } finally {
      restoreProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, prevCooldown);
    }
  }

  private static void verifyBaselineFallbackLockTearReproduced() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-tear-baseline-");
    int charA = 70681;
    int charB = 70682;
    try (Database db = new Database(dir.resolve("baseline.db").toString())) {
      try {
        P12WaveStateDao dao = prepareStockBackedDao(db, charA, charB);
        TradeEscrowState escrowed =
            setupEscrowTrade(dao, charA, charB, "L067InitA", "L067PartnerB", MISSING_PARTNER_UID);
        Thread.sleep(1050L);

        Session sessionA = offlineSession(charA, "L067InitA");
        Map<String, Object> overrides = dispatch(
            dao,
            charA,
            sessionA,
            P12SocialService.OP_TRADE_FIRST_CONFIRM,
            new PacketWriter().u32(2).toByteArray());

        int confirmResult = ((Number) overrides.getOrDefault("Result", 0)).intValue();
        TradeEscrowState afterConfirm = P12SocialService.currentTrade(charA);
        String memStatus = afterConfirm == null ? "NULL" : afterConfirm.status();
        String dbState = queryEscrowState(db, escrowed.tradeId());

        check(confirmResult == 1, "基线复现：缺失 UID 999999 首次确认应返回 Result=1，actual=" + confirmResult);
        check("ESCROW".equals(memStatus), "基线复现：内存状态回退保持 ESCROW，actual=" + memStatus);
        check("LOCKED".equals(dbState), "基线复现：数据库已被提前污染为 LOCKED，actual=" + dbState);
      } finally {
        cleanupTradeRuntime(db, charA, charB);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyGuardedMissingUidKeepsDatabaseUnpolluted() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-tear-guarded-");
    int charA = 70683;
    int charB = 70684;
    try (Database db = new Database(dir.resolve("guarded.db").toString())) {
      try {
        P12WaveStateDao dao = prepareStockBackedDao(db, charA, charB);
        TradeEscrowState escrowed =
            setupEscrowTrade(dao, charA, charB, "L067GuardA", "L067GuardB", MISSING_PARTNER_UID);
        AtomicInteger persistCalls = new AtomicInteger();

        LockTransitionResult result = L067_FallbackLockOrderGuard.executeLockTransition(
            dao,
            true,
            () -> computeRealSnapshotHash(db, escrowed),
            () -> withStatus(escrowed, "LOCKED"),
            locked -> {
              persistCalls.incrementAndGet();
              persistEscrowState(dao, locked);
            });

        String memStatus = P12SocialService.currentTrade(charA).status();
        String dbState = queryEscrowState(db, escrowed.tradeId());
        check(!result.accepted(), "守卫生效：缺失 UID 999999 必须拒绝进入 LOCKED");
        check(persistCalls.get() == 0, "守卫生效：哈希失败时绝不能触发 persistFn");
        check("ESCROW".equals(memStatus), "守卫生效：内存状态保持 ESCROW，actual=" + memStatus);
        check("ESCROW".equals(dbState), "守卫生效：数据库保持 ESCROW 不被污染，actual=" + dbState);
      } finally {
        cleanupTradeRuntime(db, charA, charB);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyGuardedLegitimateAssetsPersistLocked() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-tear-valid-");
    int charA = 70685;
    int charB = 70686;
    try (Database db = new Database(dir.resolve("valid.db").toString())) {
      try {
        P12WaveStateDao dao = prepareStockBackedDao(db, charA, charB);
        TradeEscrowState escrowed =
            setupEscrowTrade(dao, charA, charB, "L067LegitA", "L067LegitB", VALID_PARTNER_UID);
        AtomicInteger persistCalls = new AtomicInteger();

        LockTransitionResult result = L067_FallbackLockOrderGuard.executeLockTransition(
            dao,
            true,
            () -> computeRealSnapshotHash(db, escrowed),
            () -> withStatus(escrowed, "LOCKED"),
            locked -> {
              persistCalls.incrementAndGet();
              persistEscrowState(dao, locked);
            });

        String dbState = queryEscrowState(db, escrowed.tradeId());
        check(result.accepted(), "合法资产：有效 SHA-256 哈希应允许进入 LOCKED");
        check(
            L067_FallbackLockOrderGuard.isValidSnapshotHash(result.snapshotHash()),
            "合法资产：返回 64 位 SHA-256 哈希");
        check(persistCalls.get() == 1, "合法资产：persistFn 应精确触发 1 次");
        check("LOCKED".equals(result.lockedState().status()), "合法资产：返回状态为 LOCKED");
        check("LOCKED".equals(dbState), "合法资产：数据库成功落库 LOCKED，actual=" + dbState);
      } finally {
        cleanupTradeRuntime(db, charA, charB);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyFailClosedEdgeCasesAndFuzzMatrix() {
    TradeEscrowState sample = new TradeEscrowState(
        "tr-edge-1", 101, 102, "Partner", 0L, 0L, 50L, 0L, Set.of(), Set.of(2001L), "ESCROW");
    AtomicInteger persistCalls = new AtomicInteger();

    String[] badHashes = {
        null,
        "",
        "   ",
        "deadbeef",
        "g".repeat(64),
        "a".repeat(63),
        "a".repeat(65)
    };
    for (String badHash : badHashes) {
      expectThrows(
          IllegalStateException.class,
          () -> L067_FallbackLockOrderGuard.prepareLockTransition(
              badHash, () -> withStatus(sample, "LOCKED"), s -> persistCalls.incrementAndGet()),
          "非法哈希必须立即拒绝: " + badHash);
    }
    check(persistCalls.get() == 0, "所有非法哈希均不得触发 persistFn");

    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackLockOrderGuard.prepareLockTransition(
            "a".repeat(64), null, s -> persistCalls.incrementAndGet()),
        "null lockFactory 必须拒绝");
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackLockOrderGuard.prepareLockTransition(
            "a".repeat(64), () -> withStatus(sample, "LOCKED"), null),
        "null persistFn 必须拒绝");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackLockOrderGuard.prepareLockTransition(
            "a".repeat(64), () -> sample, s -> persistCalls.incrementAndGet()),
        "非 LOCKED 状态不得触发持久化");
    check(persistCalls.get() == 0, "非 LOCKED 或空回调分支不得触发 persistFn");

    LockTransitionResult nullDao = L067_FallbackLockOrderGuard.executeLockTransition(
        null, true, () -> "a".repeat(64), () -> withStatus(sample, "LOCKED"),
        s -> persistCalls.incrementAndGet());
    check(!nullDao.accepted(), "stateDao == null 且 requireStateDao=true 必须 fail-closed");

    LockTransitionResult bizReject = L067_FallbackLockOrderGuard.executeLockTransition(
        null, false, () -> {
          throw new BusinessRejectionException("missing uid");
        }, () -> withStatus(sample, "LOCKED"), s -> persistCalls.incrementAndGet());
    check(!bizReject.accepted(), "BusinessRejectionException 必须 fail-closed");

    LockTransitionResult sqlReject = L067_FallbackLockOrderGuard.executeLockTransition(
        null, false, () -> {
          throw new SQLException("sqlite busy");
        }, () -> withStatus(sample, "LOCKED"), s -> persistCalls.incrementAndGet());
    check(!sqlReject.accepted(), "SQLException 必须 fail-closed");
    check(persistCalls.get() == 0, "所有异常路径均不得残留 persistFn 调用");

    runDeterministicHashFuzz(sample);
  }

  private static void runDeterministicHashFuzz(TradeEscrowState sample) {
    SplittableRandom rng = new SplittableRandom(0x67_0067L);
    char[] hexChars = "0123456789abcdefABCDEF".toCharArray();
    for (int i = 0; i < 200; i++) {
      AtomicInteger calls = new AtomicInteger();
      boolean validCase = rng.nextBoolean();
      if (validCase) {
        StringBuilder sb = new StringBuilder(64);
        for (int c = 0; c < 64; c++) {
          sb.append(hexChars[rng.nextInt(hexChars.length)]);
        }
        TradeEscrowState locked = L067_FallbackLockOrderGuard.prepareLockTransition(
            sb.toString(), () -> withStatus(sample, "LOCKED"), s -> calls.incrementAndGet());
        check("LOCKED".equals(locked.status()) && calls.get() == 1, "fuzz valid iter=" + i);
      } else {
        int len = rng.nextInt(0, 70);
        String malformed = len == 64 ? "z" + "a".repeat(63) : "a".repeat(len);
        expectThrows(
            IllegalStateException.class,
            () -> L067_FallbackLockOrderGuard.prepareLockTransition(
                malformed, () -> withStatus(sample, "LOCKED"), s -> calls.incrementAndGet()),
            "fuzz malformed iter=" + i);
        check(calls.get() == 0, "fuzz malformed persistCalls==0 iter=" + i);
      }
    }
  }

  private static P12WaveStateDao prepareStockBackedDao(Database db, int charA, int charB)
      throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER DEFAULT 0, dia INTEGER DEFAULT 0, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY, character_id INTEGER, item_serial INTEGER, "
              + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER DEFAULT 0, "
              + "grade TEXT DEFAULT '', stack_count INTEGER DEFAULT 1, enhance_level INTEGER DEFAULT 0, "
              + "option_choice TEXT DEFAULT '', durability REAL, is_bound INTEGER DEFAULT 0, "
              + "expire_time TEXT DEFAULT '', equipped INTEGER DEFAULT 0)");
      st.execute(
          "INSERT INTO account(id, login, password_hash) VALUES "
              + "(9001, 'acc_" + charA + "', ''),"
              + "(9002, 'acc_" + charB + "', '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, gold, dia, level) VALUES "
              + "(" + charA + ", 9001, 0, 'Init_" + charA + "', 5000, 100, 60),"
              + "(" + charB + ", 9002, 0, 'Partner_" + charB + "', 5000, 100, 60)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi, item_id, equipped) VALUES "
              + "(" + VALID_INITIATOR_UID + ", " + charA + ", " + VALID_INITIATOR_UID + ", 0, 'ITEM_A', 0),"
              + "(" + VALID_PARTNER_UID + ", " + charB + ", " + VALID_PARTNER_UID + ", 0, 'ITEM_B', 0)");
    }
    return new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private static TradeEscrowState setupEscrowTrade(
      P12WaveStateDao dao, int charA, int charB, String nameA, String nameB, long partnerUid) {
    Session sessionA = offlineSession(charA, nameA);
    Session sessionB = offlineSession(charB, nameB);
    dispatch(dao, charA, sessionA, P12SocialService.OP_TRADE_BEGIN, wide(nameB));
    dispatch(dao, charB, sessionB, P12SocialService.OP_TRADE_ANSWER, new PacketWriter().u32(0).toByteArray());
    boolean reg = P12SocialService.registerPartnerEscrow(dao, charA, charB, 100L, Set.of(partnerUid));
    check(reg, "对端托管注册必须成功，partnerUid=" + partnerUid);
    TradeEscrowState escrowed = P12SocialService.currentTrade(charA);
    check(escrowed != null && "ESCROW".equals(escrowed.status()), "注册后内存状态应为 ESCROW");
    return escrowed;
  }

  private static String computeRealSnapshotHash(Database db, TradeEscrowState state)
      throws SQLException {
    try (Connection conn = db.open()) {
      Method compute = TradeEscrowBook.class.getDeclaredMethod(
          "computeSnapshotHash", Connection.class, TradeEscrowState.class, Map.class);
      compute.setAccessible(true);
      return (String) compute.invoke(null, conn, state, Map.of());
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof SQLException sqlEx) {
        throw sqlEx;
      }
      if (cause instanceof RuntimeException runtimeEx) {
        throw runtimeEx;
      }
      throw new IllegalStateException("Unexpected checked exception from computeSnapshotHash", cause);
    } catch (ReflectiveOperationException reflectionError) {
      throw new IllegalStateException("Unable to invoke TradeEscrowBook.computeSnapshotHash", reflectionError);
    }
  }

  private static void persistEscrowState(P12WaveStateDao dao, TradeEscrowState escrow) {
    String itemsA = joinUids(escrow.itemsA());
    String itemsB = joinUids(escrow.itemsB());
    dao.upsertTradeEscrow(
        escrow.tradeId(),
        escrow.initiatorId(),
        escrow.partnerId(),
        escrow.gold(),
        escrow.partnerGold(),
        escrow.dia(),
        escrow.partnerDia(),
        itemsA,
        itemsB,
        escrow.status());
  }

  private static String joinUids(Set<Long> uids) {
    if (uids == null || uids.isEmpty()) {
      return "";
    }
    return uids.stream().sorted().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse("");
  }

  private static String queryEscrowState(Database db, String tradeId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "SELECT state FROM p12_trade_escrow WHERE trade_id = ?")) {
      stmt.setString(1, tradeId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : "MISSING";
      }
    }
  }

  private static TradeEscrowState withStatus(TradeEscrowState source, String newStatus) {
    return new TradeEscrowState(
        source.tradeId(),
        source.initiatorId(),
        source.partnerId(),
        source.targetName(),
        source.gold(),
        source.dia(),
        source.partnerGold(),
        source.partnerDia(),
        source.itemsA(),
        source.itemsB(),
        newStatus);
  }

  private static Session offlineSession(int characterId, String account) {
    Session session = new Session("offline-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static Map<String, Object> dispatch(
      P12WaveStateDao dao, int characterId, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new HashMap<>();
    Packet packet = new Packet(opcode, body);
    P12SocialService.handleWave3(dao, characterId, session, "TradeSystem", packet, overrides);
    return overrides;
  }

  private static byte[] wide(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    return new PacketWriter().u16(text.length() + 1).bytes(utf16).u16(0).toByteArray();
  }

  private static void cleanupTradeRuntime(Database db, int charA, int charB) {
    P12SocialService.onCharacterDisconnect(null, charA);
    P12SocialService.onCharacterDisconnect(null, charB);
    P12WaveRouter.shutdownBatchEngine(db);
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String context) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        CHECKS.incrementAndGet();
        return;
      }
      throw new AssertionError(context + " threw unexpected " + thrown.getClass().getName(), thrown);
    }
    throw new AssertionError(context + " expected " + expected.getSimpleName() + " but succeeded");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    CHECKS.incrementAndGet();
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
