/* 【模块职责】复现 P12KriPetEventService N5 缺表免费涨经验与超扣卡缺陷，并实弹验证 L086_KriPetEventGuard 守卫胶囊。
 * 【上游入口与下游输出】独立运行 main，在 /tmp 临时 SQLite WAL 库与 SqliteWriteBatchEngine 上测试缺表拒单、按需扣卡、窗口 TOCTOU 与 32 线程并发进化。
 * 【线程模型与不变量】每个用例隔离使用临时库或独立角色/宠物键，单调时钟前推不回退，finally 严格关闭批引擎并删除临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L086_KriPetEventGuard 或 P12KriPetEventService 后编译并运行本类 main。
 */

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12KriPetEventService;
import org.jfzr.feature.P12KriPetEventService.GrowthState;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L086_KriPetEventGuard;
import org.jfzr.redteam.guards.L086_KriPetEventGuard.GuardedEvolveResult;
import org.jfzr.redteam.guards.L086_KriPetEventGuard.GuardedFeedResult;

/** Live SQLite & 32-thread concurrency verification suite for {@link L086_KriPetEventGuard}. */
public final class L086_KriPetEventRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L086_KriPetEventRaceTest() {}

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    MutableClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    void set(Instant next) {
      this.current.set(next);
    }

    @Override
    public ZoneId getZone() {
      return CST;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current.get();
    }
  }

  public static void main(String[] args) throws Exception {
    long baseAnchor =
        Math.max(System.currentTimeMillis(), Instant.parse("2026-06-01T00:00:00Z").toEpochMilli())
            + 60_000L;
    MutableClock clock = new MutableClock(Instant.ofEpochMilli(baseAnchor));

    verifyReadOnlyLoadGrowthState();
    verifyN5MissingInventoryFailClosed(clock);
    verifyOnDemandCardDeduction(clock);
    verifyEventWindowToctouInterception(clock);
    verify32ThreadConcurrentEvolutionConservation(clock);

    System.out.println(
        "{\"l086KriPetEventRaceAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }

  private static void verifyReadOnlyLoadGrowthState() throws Exception {
    Path dir = Files.createTempDirectory("kz-l086-kripet-ro-");
    Database db = new Database(dir.resolve("ro.db").toString());
    try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      GrowthState missing = L086_KriPetEventGuard.loadGrowthStateReadOnly(dao, 1001, 1);
      check(missing.stage() == 0 && missing.exp() == 0 && missing.maxExp() == 100,
          "无表只读查询应返回初始状态 (0, 0, 100)");
      try (Connection conn = db.open()) {
        check(!TradeModels.tableExists(conn, L086_KriPetEventGuard.TABLE_KRIPET_GROWTH),
            "只读查询不得隐式创建 p12_kripet_growth 表");
      }
      P12KriPetEventService.ensureSchema(dao);
      seedGrowthRow(dao, 1001, 1, 1, 120, 250);
      GrowthState loaded = L086_KriPetEventGuard.loadGrowthStateReadOnly(dao, 1001, 1);
      check(loaded.stage() == 1 && loaded.exp() == 120 && loaded.maxExp() == 250,
          "runAtomic(false) 应准确读取成长状态");
      System.out.println("[GUARD RO] no_ddl_on_read=true loaded_stage=1 loaded_exp=120");
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyN5MissingInventoryFailClosed(MutableClock clock) throws Exception {
    Path dir = Files.createTempDirectory("kz-l086-kripet-n5-");
    Database db = new Database(dir.resolve("n5.db").toString());
    try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, 0L, 0L);
      P12KriPetEventService.ensureSchema(dao);

      // 1. 复现主服务 N5 缺 character_inventory 表时跳过扣卡仍免费涨经验
      Map<String, Object> overrides = new LinkedHashMap<>();
      Packet feedPkt = new Packet(P12EventSessionService.OP_EVENT_KRIPET_EXP, feedBody(1, 2));
      P12KriPetEventService.useExpCard(dao, 2001, feedPkt, overrides);
      int baselineResult = ((Number) overrides.get("Result")).intValue();
      int baselineExp = ((Number) overrides.get("ResultExp")).intValue();
      check(baselineResult == P12KriPetEventService.RESULT_OK && baselineExp == 100,
          "主服务应复现 N5 缺表免费涨经验 result=0, exp=100");

      // 2. 验证胶囊 fail-closed 拦截，经验增量严格为 0
      AtomicInteger rejectCode = new AtomicInteger(P12KriPetEventService.RESULT_OK);
      boolean rejected = false;
      try {
        dao.runAtomic(
            true,
            conn -> L086_KriPetEventGuard.executeGuardedFeedInTx(
                conn, 2001, 2, 2, "", clock, rejectCode));
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "缺 character_inventory 表时守卫胶囊必须抛 BusinessRejectionException");
      check(rejectCode.get() == P12KriPetEventService.RESULT_INSUFFICIENT_EXP_CARD,
          "缺表拒单错误码应为 RESULT_INSUFFICIENT_EXP_CARD");
      GrowthState guardedState = L086_KriPetEventGuard.loadGrowthStateReadOnly(dao, 2001, 2);
      check(guardedState.exp() == 0, "缺表被拒后宠物经验增量必须为 0");
      check(engine.errors() == 0L, "业务拒绝不应产生 WAL 错误");
      System.out.println(
          "[N5 FAIL-CLOSED] baseline_result=" + baselineResult + " baseline_exp=" + baselineExp
              + " guard_rejected=true guard_exp=" + guardedState.exp());
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyOnDemandCardDeduction(MutableClock clock) throws Exception {
    check(L086_KriPetEventGuard.computeEffectiveCardCount(80, 100, 5) == 1, "差 20 经验传 5 卡仅需 1 张");
    check(L086_KriPetEventGuard.computeEffectiveCardCount(50, 100, 5) == 1, "差 50 经验传 5 卡仅需 1 张");
    check(L086_KriPetEventGuard.computeEffectiveCardCount(49, 100, 5) == 2, "差 51 经验传 5 卡需 2 张");
    check(L086_KriPetEventGuard.computeEffectiveCardCount(0, 100, 5) == 2, "差 100 经验传 5 卡仅需 2 张");
    check(L086_KriPetEventGuard.computeEffectiveCardCount(100, 100, 5) == 0, "满级需 0 张");
    check(L086_KriPetEventGuard.computeEffectiveCardCount(0, Integer.MAX_VALUE, 10) == 10,
        "极大上限计算不得整数溢出");

    Path dir = Files.createTempDirectory("kz-l086-kripet-cap-");
    Database db = new Database(dir.resolve("cap.db").toString());
    try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      seedInventorySchema(db);
      P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, 0L, 0L);
      P12KriPetEventService.ensureSchema(dao);

      // 场景：距满级仅差 20 点经验 (80/100)，传入 5 张卡 -> 胶囊仅扣 1 张保留 4 张
      addExpCards(db, 3001, 5);
      seedGrowthRow(dao, 3001, 1, 0, 80, 100);
      AtomicInteger rejectCode = new AtomicInteger();
      GuardedFeedResult res =
          dao.runAtomic(
              true,
              conn -> L086_KriPetEventGuard.executeGuardedFeedInTx(
                  conn, 3001, 1, 5, "", clock, rejectCode));
      check(res.consumedCards() == 1, "差 20 点经验传 5 张卡应仅扣 1 张");
      check(res.state().exp() == 100 && res.state().maxExp() == 100, "喂养后经验应置满 100");
      check(countExpCards(db, 3001) == 4, "背包应保留剩余 4 张经验卡");

      // 满级再次提交应拒绝 RESULT_EXP_ALREADY_FULL 且不扣卡
      boolean fullRejected = false;
      try {
        dao.runAtomic(
            true,
            conn -> L086_KriPetEventGuard.executeGuardedFeedInTx(
                conn, 3001, 1, 1, "", clock, rejectCode));
      } catch (BusinessRejectionException expected) {
        fullRejected = true;
      }
      check(fullRejected && rejectCode.get() == P12KriPetEventService.RESULT_EXP_ALREADY_FULL,
          "满级再次喂养应拒单 RESULT_EXP_ALREADY_FULL");
      check(countExpCards(db, 3001) == 4, "满级拒单不得扣卡");

      // 对照主服务超扣：50/100 传入 5 张卡会全额扣光 5 张
      addExpCards(db, 3002, 5);
      seedGrowthRow(dao, 3002, 1, 0, 50, 100);
      Map<String, Object> baseOut = new LinkedHashMap<>();
      P12KriPetEventService.useExpCard(
          dao, 3002, new Packet(P12EventSessionService.OP_EVENT_KRIPET_EXP, feedBody(1, 5)), baseOut);
      check(countExpCards(db, 3002) == 0, "未接线主服务对照复现超扣：剩余 0 张");
      System.out.println(
          "[CARD CAP] requested=5 needed=1 guard_consumed=1 guard_remaining=4 baseline_remaining=0");
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyEventWindowToctouInterception(MutableClock clock) throws Exception {
    Path dir = Files.createTempDirectory("kz-l086-kripet-toctou-");
    Database db = new Database(dir.resolve("toctou.db").toString());
    try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      seedInventorySchema(db);
      P12KriPetEventService.ensureSchema(dao);

      long tStart = clock.millis() + 10_000L;
      long tEnd = tStart + 60_000L;
      clock.set(Instant.ofEpochMilli(tStart + 5_000L));
      P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, tStart, tEnd);
      addExpCards(db, 4001, 5);

      CountDownLatch preCheckPassed = new CountDownLatch(1);
      CountDownLatch adminDisabled = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<Integer> playerFuture =
            pool.submit(
                () -> {
                  check(
                      P12EventConfigStore.isEventActive(
                          dao, P12KriPetEventService.EVENT_KEY, clock.millis()),
                      "锁前活动窗口校验应通过");
                  preCheckPassed.countDown();
                  check(adminDisabled.await(5, TimeUnit.SECONDS), "等待管理员停用超时");
                  AtomicInteger rejectCode = new AtomicInteger(P12KriPetEventService.RESULT_OK);
                  try {
                    dao.runAtomic(
                        true,
                        conn -> L086_KriPetEventGuard.executeGuardedFeedInTx(
                            conn, 4001, 1, 1, "", clock, rejectCode));
                    return P12KriPetEventService.RESULT_OK;
                  } catch (BusinessRejectionException rejected) {
                    return rejectCode.get();
                  }
                });
        Future<Void> adminFuture =
            pool.submit(
                () -> {
                  check(preCheckPassed.await(5, TimeUnit.SECONDS), "等待玩家锁前校验超时");
                  P12EventConfigStore.configureWindow(
                      dao, P12KriPetEventService.EVENT_KEY, false, tStart, tEnd);
                  adminDisabled.countDown();
                  return null;
                });
        adminFuture.get(5, TimeUnit.SECONDS);
        int feedReject = playerFuture.get(5, TimeUnit.SECONDS);
        check(feedReject == P12KriPetEventService.RESULT_EVENT_INACTIVE,
            "停用窗口临界并发喂养必须被事务内拦截 RESULT_EVENT_INACTIVE");
      } finally {
        pool.shutdownNow();
      }
      check(countExpCards(db, 4001) == 5, "窗口拦截回滚后经验卡不得减少");
      check(L086_KriPetEventGuard.loadGrowthStateReadOnly(dao, 4001, 1).exp() == 0,
          "窗口拦截回滚后经验增量必须为 0");

      // 时钟越过 end_at 后进化同样被事务内拦截
      P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, tStart, tEnd);
      seedGrowthRow(dao, 4001, 2, 0, 100, 100);
      clock.set(Instant.ofEpochMilli(tEnd + 1_000L));
      AtomicInteger evolveCode = new AtomicInteger();
      boolean evolveBlocked = false;
      try {
        dao.runAtomic(
            true,
            conn -> L086_KriPetEventGuard.executeGuardedEvolveInTx(
                conn, 4001, 2, clock, evolveCode));
      } catch (BusinessRejectionException rejected) {
        evolveBlocked = true;
      }
      check(evolveBlocked && evolveCode.get() == P12KriPetEventService.RESULT_EVENT_INACTIVE,
          "时钟越过 end_at 后进化必须被事务内拦截");
      check(L086_KriPetEventGuard.loadGrowthStateReadOnly(dao, 4001, 2).stage() == 0,
          "进化窗口拦截后阶段必须保持 0");
      System.out.println("[WINDOW TOCTOU] disable_feed_blocked=true expired_evolve_blocked=true");
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verify32ThreadConcurrentEvolutionConservation(MutableClock clock)
      throws Exception {
    Path dir = Files.createTempDirectory("kz-l086-kripet-race32-");
    Database db = new Database(dir.resolve("race32.db").toString());
    try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 4)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      seedInventorySchema(db);
      P12KriPetEventService.ensureSchema(dao);
      long now = clock.millis() + 10_000L;
      clock.set(Instant.ofEpochMilli(now));
      P12EventConfigStore.configureWindow(
          dao, P12KriPetEventService.EVENT_KEY, true, now - 5_000L, now + 300_000L);
      addExpCards(db, 5001, 1);
      seedGrowthRow(dao, 5001, 7, 0, 100, 100);

      int threads = 32;
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch go = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger rejectedCount = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<?>> futures = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    try {
                      go.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                    AtomicInteger rejectCode = new AtomicInteger();
                    try {
                      GuardedEvolveResult evolved =
                          dao.runAtomic(
                              true,
                              conn -> L086_KriPetEventGuard.executeGuardedEvolveInTx(
                                  conn, 5001, 7, clock, rejectCode));
                      if (evolved.grantedRewardCount() == 1) {
                        okCount.incrementAndGet();
                      }
                    } catch (BusinessRejectionException expected) {
                      rejectedCount.incrementAndGet();
                    }
                  }));
        }
        check(ready.await(10, TimeUnit.SECONDS), "32 线程就绪超时");
        go.countDown();
        for (Future<?> f : futures) {
          f.get(15, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      GrowthState finalState = L086_KriPetEventGuard.loadGrowthStateReadOnly(dao, 5001, 7);
      int rewardQty = countItem(db, 5001, P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID);
      int progressRows = countProgressRows(db, 5001, "kripet_evolve_reward:pet_7:stage_1");
      check(okCount.get() == 1 && rejectedCount.get() == 31,
          "32 线程并发进化必须严格 1 成功 31 拒绝，实际 ok=" + okCount.get() + " rejected=" + rejectedCount.get());
      check(finalState.stage() == 1 && finalState.exp() == 0 && finalState.maxExp() == 250,
          "进化后状态应为 stage=1, exp=0, maxExp=250");
      check(rewardQty == 1, "32 线程并发进化奖励数量必须严格守恒为 1，实际=" + rewardQty);
      check(progressRows == 1, "p12_event_progress 幂等去重记录应为 1，实际=" + progressRows);
      check(engine.errors() == 0L, "32 线程并发进化不应产生任何 WAL 错误");
      System.out.println(
          "[32T EVOLVE] threads=32 ok=" + okCount.get() + " rejected=" + rejectedCount.get()
              + " reward_qty=" + rewardQty + " progress_rows=" + progressRows);
    } finally {
      deleteRecursively(dir);
    }
  }

  private static byte[] feedBody(int petIndex, int cardCount) {
    return new PacketWriter().u32(petIndex).u32(cardCount).toByteArray();
  }

  private static void seedGrowthRow(
      P12WaveStateDao dao, int characterId, int petIndex, int stage, int exp, int maxExp) {
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT INTO p12_kripet_growth (character_id, pet_index, stage, exp, max_exp, updated_at) "
                  + "VALUES (?, ?, ?, ?, ?, ?) "
                  + "ON CONFLICT(character_id, pet_index) DO UPDATE SET "
                  + "stage = excluded.stage, exp = excluded.exp, max_exp = excluded.max_exp";
          try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, characterId);
            stmt.setInt(2, petIndex);
            stmt.setInt(3, stage);
            stmt.setInt(4, exp);
            stmt.setInt(5, maxExp);
            stmt.setLong(6, System.currentTimeMillis());
            stmt.executeUpdate();
          }
          return Boolean.TRUE;
        });
  }

  private static void seedInventorySchema(Database database) throws Exception {
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 2, item_row_id INTEGER NOT NULL DEFAULT 201, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
              + "durability REAL NOT NULL DEFAULT 100, grade TEXT NOT NULL DEFAULT 'NORMAL', "
              + "option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES (101, '"
              + P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID
              + "', 'MATERIAL', 99, 99, 'RARE', 100.0)");
    }
  }

  private static void addExpCards(Database db, int characterId, int count) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ensureChar =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO game_character(id, name, level, gold, dia) "
                  + "VALUES (?, 'KriPetGuardHero', 60, 0, 0)")) {
        ensureChar.setInt(1, characterId);
        ensureChar.executeUpdate();
      }
      try (PreparedStatement stmt =
          conn.prepareStatement(
              "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped) "
                  + "VALUES (?, ?, ?, 0)")) {
        stmt.setInt(1, characterId);
        stmt.setString(2, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
        stmt.setInt(3, count);
        stmt.executeUpdate();
      }
    }
  }

  private static int countExpCards(Database db, int characterId) throws Exception {
    return countItem(db, characterId, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
  }

  private static int countItem(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      stmt.setInt(1, characterId);
      stmt.setString(2, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static int countProgressRows(Database db, int characterId, String eventKey)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p12_event_progress WHERE character_id = ? AND event_key = ?")) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void check(boolean condition, String message) {
    CHECKS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("L086_KriPetEventRaceTest failed: " + message);
    }
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  System.err.println("Failed to delete temp path: " + path + " (" + ignored.getMessage() + ")");
                }
              });
    } catch (IOException failure) {
      System.err.println("Failed to walk temp dir: " + dir + " (" + failure.getMessage() + ")");
    }
  }
}
