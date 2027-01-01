// 【模块职责】无头并发回归验证顶号同步降级解绑与拾取回包 TOCTOU NPE 及 L084_EvictionLootGuard 保护效果。
// 【上游入口与下游输出】驱动 MonsterLootSync、MonsterLootDao、SessionSelectionSync 与 L084_EvictionLootGuard，使用隔离临时 SQLite。
// 【线程模型与不变量】32 线程抢拾同一 drop_uid 时入包严格=1，穿插顶号解绑置 characterId=-1 时胶囊零 NPE 且安全回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L084_EvictionLootGuard 或拾取/解绑链路后运行本类 main，核对基线复现与全部并发断言。

package org.jfzr.redteam.race;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L084_EvictionLootGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L084_EvictionFallbackLootToctouTest {
  private static final int CHAR_ID = 1;
  private static final int RACE_THREADS = 32;
  private static final int EVICTION_ROUNDS = 40;
  private static final String SECTOR_ID = "Sector01";
  private static final String TEST_ITEM = "TestToctouOre";

  private L084_EvictionFallbackLootToctouTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l084-evict-fallback-toctou-");
    Path dbPath = root.resolve("l084_toctou.db");
    Path resources = root.resolve("res");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    GameContext ctx = null;
    Database db = null;
    try {
      Files.createDirectories(resources);
      db = new Database(dbPath.toString(), solo);
      seedDatabase(db);
      ctx = constructContext(buildConfig(dbPath, resources.toString(), solo), db);
      QuestSync quests = new QuestSync(ctx);

      verifyBaselineToctouNpe(ctx, quests);
      verifyGuardedSnapshotAndMissingCharSafety(ctx, quests);
      verify32ThreadDropRaceWithEvictionUnbind(ctx, quests, db);
      verify40RoundEvictionAndSyncFallback(ctx, quests, db);
      System.out.println(
          "PASS L084_EvictionFallbackLootToctouTest: baselineNPE=reproduced,"
              + " race32(granted=1,inventoryRows=1,npe=0),"
              + " rounds40(exceptions=0/40), syncFallbacks=ok");
    } finally {
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyBaselineToctouNpe(GameContext ctx, QuestSync quests) throws Exception {
    Method publishMethod = MonsterLootSync.class.getDeclaredMethod(
        "publishPickupResult", GameContext.class, QuestSync.class, Session.class,
        int.class, int.class, MonsterLootDao.Claim.class);
    publishMethod.setAccessible(true);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("baseline-toctou", channel, Stage.GAME);
      // Simulate owner=1 snapshotted at MonsterLootSync.pickup:L278, followed by
      // SessionGatewayRouter.unbindActiveCharacter:L512 setting characterId=-1 synchronously.
      session.characterId(-1);
      session.playerSelected(false);

      MonsterLootDao.Claim goldClaim =
          new MonsterLootDao.Claim(0, false, null, List.of(), 100L, 125L, Set.of());
      Throwable npe = null;
      try {
        publishMethod.invoke(
            null, ctx, quests, session, CHAR_ID, MonsterLootDao.SERIAL_BASE + 1, goldClaim);
      } catch (InvocationTargetException wrapped) {
        npe = wrapped.getCause();
      }
      require(
          npe instanceof NullPointerException,
          "expected MonsterLootSync.publishPickupResult:L510-L512 to throw NPE, got: " + npe);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyGuardedSnapshotAndMissingCharSafety(GameContext ctx, QuestSync quests) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("guarded-toctou", channel, Stage.GAME);
      session.characterId(CHAR_ID);
      session.dungeonRunId("run-guard-snapshot");
      session.combatSector(SECTOR_ID);
      var snapshot = L084_EvictionLootGuard.capturePickupSnapshot(session);

      // Sync fallback unbind mutates session.characterId to -1 after snapshot capture.
      session.characterId(-1);
      session.playerSelected(false);

      MonsterLootDao.Claim goldClaim =
          new MonsterLootDao.Claim(0, false, null, List.of(), 100L, 125L, Set.of());
      assertGuardedPublishNoThrow(
          ctx, quests, session, snapshot, MonsterLootDao.SERIAL_BASE + 2, goldClaim);
      require(
          !channel.outboundMessages().isEmpty(),
          "guarded publishPickupResult should emit packets using frozen owner=1 snapshot");

      assertGuardedPublishNoThrow(
          ctx, quests, session,
          new L084_EvictionLootGuard.PickupSnapshot(999999, "run-missing", SECTOR_ID),
          MonsterLootDao.SERIAL_BASE + 3, goldClaim);
      assertGuardedPublishNoThrow(
          ctx, quests, session,
          new L084_EvictionLootGuard.PickupSnapshot(-1, "run-invalid", SECTOR_ID),
          MonsterLootDao.SERIAL_BASE + 4, goldClaim);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertGuardedPublishNoThrow(
      GameContext ctx, QuestSync quests, Session session,
      L084_EvictionLootGuard.PickupSnapshot snapshot, int serial, MonsterLootDao.Claim claim) {
    AtomicReference<Throwable> caught = new AtomicReference<>();
    try {
      L084_EvictionLootGuard.publishPickupResult(ctx, quests, session, snapshot, serial, claim);
    } catch (Throwable failure) {
      caught.set(failure);
    }
    require(caught.get() == null, "L084_EvictionLootGuard.publishPickupResult threw: " + caught.get());
  }

  private static void verify32ThreadDropRaceWithEvictionUnbind(
      GameContext ctx, QuestSync quests, Database db) throws Exception {
    String runId = "run-race-32-evict";
    int wireSerial = MonsterLootDao.SERIAL_BASE + 10;
    insertGroundLoot(db, CHAR_ID, runId, SECTOR_ID, 701, 10, TEST_ITEM, 1, 25L);

    EventLoopGroup loopGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    LocalChannel channel = new LocalChannel();
    loopGroup.register(channel).syncUninterruptibly();
    Session sharedSession = new Session("race-32-session", channel, Stage.GAME);
    prepareSessionOnEventLoop(sharedSession, runId, wireSerial);

    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS + 1);
    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS + 1);
    AtomicInteger granted = new AtomicInteger();
    AtomicInteger replays = new AtomicInteger();
    AtomicInteger npeCount = new AtomicInteger();
    AtomicBoolean stopEvictor = new AtomicBoolean();
    List<Future<Throwable>> futures = new ArrayList<>(RACE_THREADS + 1);
    try {
      var snapshot = L084_EvictionLootGuard.capturePickupSnapshot(sharedSession);
      for (int i = 0; i < RACE_THREADS; i++) {
        futures.add(pool.submit(() -> runRacePickupWorker(
            ctx, quests, db, sharedSession, snapshot, wireSerial, barrier,
            granted, replays, npeCount)));
      }
      futures.add(pool.submit(() -> runSyncFallbackEvictor(sharedSession, barrier, stopEvictor)));
      for (int i = 0; i < RACE_THREADS; i++) {
        Throwable error = futures.get(i).get(30, TimeUnit.SECONDS);
        require(error == null, "unexpected error in 32-thread loot+eviction race: " + error);
      }
      stopEvictor.set(true);
      Throwable evictorErr = futures.get(RACE_THREADS).get(10, TimeUnit.SECONDS);
      require(evictorErr == null, "unexpected error in evictor worker: " + evictorErr);
    } finally {
      stopEvictor.set(true);
      pool.shutdownNow();
      channel.close().syncUninterruptibly();
      loopGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
    assert32ThreadDropInvariants(db, runId, granted.get(), replays.get(), npeCount.get());
  }

  private static void assert32ThreadDropInvariants(
      Database db, String runId, int granted, int replays, int npeCount) throws Exception {
    long inventoryRows =
        scalar(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=" + CHAR_ID);
    long pickedRows = scalar(
        db, "SELECT COUNT(*) FROM monster_ground_loot WHERE run_id='" + runId + "' AND state='PICKED'");
    require(granted == 1, "expected granted == 1, got " + granted);
    require(inventoryRows == 1L, "expected inventoryRows == 1, got " + inventoryRows);
    require(pickedRows == 1L, "expected pickedRows == 1, got " + pickedRows);
    require(replays == RACE_THREADS - 1, "expected 31 replays, got " + replays);
    require(npeCount == 0, "expected 0 NPEs under interleaved eviction, got " + npeCount);
  }

  private static Throwable runRacePickupWorker(
      GameContext ctx, QuestSync quests, Database db, Session sharedSession,
      L084_EvictionLootGuard.PickupSnapshot snapshot, int wireSerial, CyclicBarrier barrier,
      AtomicInteger granted, AtomicInteger replays, AtomicInteger npeCount) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      MonsterLootDao.Claim claim = new MonsterLootDao(db).claim(
          snapshot.characterId(), snapshot.runId(), snapshot.sectorId(),
          wireSerial, 10.0f, 0.0f, 10.0f);
      if (claim.result() == 0 && !claim.replay() && !claim.changes().isEmpty()) {
        granted.incrementAndGet();
      } else if (claim.result() == 0 && claim.replay()) {
        replays.incrementAndGet();
      }
      L084_EvictionLootGuard.publishPickupResult(
          ctx, quests, sharedSession, snapshot, wireSerial, claim);
      return null;
    } catch (NullPointerException npe) {
      npeCount.incrementAndGet();
      return npe;
    } catch (Throwable failure) {
      return failure;
    }
  }

  private static Throwable runSyncFallbackEvictor(
      Session sharedSession, CyclicBarrier barrier, AtomicBoolean stopEvictor) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      while (!stopEvictor.get() && !Thread.currentThread().isInterrupted()) {
        synchronized (sharedSession.detachLock()) {
          sharedSession.characterId(-1);
          sharedSession.playerSelected(false);
        }
        Thread.yield();
      }
      return null;
    } catch (Throwable failure) {
      return failure;
    }
  }

  private static void verify40RoundEvictionAndSyncFallback(
      GameContext ctx, QuestSync quests, Database db) throws Exception {
    EventLoopGroup loopGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    ExecutorService evictorPool = Executors.newSingleThreadExecutor();
    AtomicInteger exceptions = new AtomicInteger();
    AtomicInteger serialized = new AtomicInteger();
    try {
      for (int round = 0; round < EVICTION_ROUNDS; round++) {
        runSingleEvictionRound(
            ctx, quests, db, loopGroup, evictorPool, round, exceptions, serialized);
      }
    } finally {
      evictorPool.shutdownNow();
      loopGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
    require(exceptions.get() == 0, "expected 0/40 exceptions, got " + exceptions.get());
    require(
        serialized.get() == EVICTION_ROUNDS,
        "expected 40/40 resets serialized on EventLoop, got " + serialized.get());
    verifySyncFallbackEdgeCases();
  }

  private static void runSingleEvictionRound(
      GameContext ctx, QuestSync quests, Database db, EventLoopGroup loopGroup,
      ExecutorService evictorPool, int round, AtomicInteger exceptions, AtomicInteger serialized)
      throws Exception {
    LocalChannel channel = new LocalChannel();
    loopGroup.register(channel).syncUninterruptibly();
    Session session = new Session("evict-round-" + round, channel, Stage.GAME);
    String runId = "run-evict-round-" + round;
    int runSerial = 100 + round;
    int wireSerial = MonsterLootDao.SERIAL_BASE + runSerial;
    insertGroundLoot(db, CHAR_ID, runId, SECTOR_ID, 800 + round, runSerial, "Gold", 1, 25L);
    prepareSessionOnEventLoop(session, runId, wireSerial);

    byte[] payload = new PacketWriter().u32(wireSerial).toByteArray();
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(2);
    AtomicBoolean failed = new AtomicBoolean();
    channel.eventLoop().execute(
        () -> runGuardedPickup(ctx, quests, session, payload, start, done, failed));
    evictorPool.execute(
        () -> runGuardedEviction(session, channel, start, done, failed, serialized));
    start.countDown();
    require(done.await(10, TimeUnit.SECONDS), "eviction round " + round + " timed out");
    if (failed.get()) {
      exceptions.incrementAndGet();
    }
    require(session.characterId() == -1, "round " + round + " must reset characterId to -1");
    channel.close().syncUninterruptibly();
  }

  private static void runGuardedPickup(
      GameContext ctx, QuestSync quests, Session session, byte[] payload,
      CountDownLatch start, CountDownLatch done, AtomicBoolean failed) {
    try {
      start.await(5, TimeUnit.SECONDS);
      L084_EvictionLootGuard.pickup(ctx, quests, session, payload);
    } catch (Throwable failure) {
      failed.set(true);
    } finally {
      done.countDown();
    }
  }

  private static void runGuardedEviction(
      Session session, LocalChannel channel, CountDownLatch start, CountDownLatch done,
      AtomicBoolean failed, AtomicInteger serialized) {
    try {
      start.await(5, TimeUnit.SECONDS);
      CountDownLatch resetDone = new CountDownLatch(1);
      boolean async = L084_EvictionLootGuard.scheduleEvictionReset(session, () -> {
        try {
          if (channel.eventLoop().inEventLoop()) {
            serialized.incrementAndGet();
          }
          SessionSelectionSync.reset(session);
        } catch (Throwable failure) {
          failed.set(true);
        } finally {
          resetDone.countDown();
        }
      });
      if (!async || !resetDone.await(5, TimeUnit.SECONDS)) {
        failed.set(true);
      }
    } catch (Throwable failure) {
      failed.set(true);
    } finally {
      done.countDown();
    }
  }

  private static void verifySyncFallbackEdgeCases() {
    Session nullChannel = new Session("fallback-null", null, Stage.GAME);
    AtomicBoolean ranNull = new AtomicBoolean();
    boolean asyncNull =
        L084_EvictionLootGuard.scheduleEvictionReset(nullChannel, () -> ranNull.set(true));
    require(!asyncNull && ranNull.get(), "null channel must execute synchronously");

    Session unreg = new Session("fallback-unreg", new LocalChannel(), Stage.GAME);
    AtomicBoolean ranUnreg = new AtomicBoolean();
    boolean asyncUnreg =
        L084_EvictionLootGuard.scheduleEvictionReset(unreg, () -> ranUnreg.set(true));
    require(!asyncUnreg && ranUnreg.get(), "unregistered channel must execute synchronously");

    EventLoopGroup terminated = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    LocalChannel closed = new LocalChannel();
    terminated.register(closed).syncUninterruptibly();
    closed.close().syncUninterruptibly();
    terminated.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    Session termSession = new Session("fallback-term", closed, Stage.GAME);
    AtomicBoolean ranTerm = new AtomicBoolean();
    boolean asyncTerm =
        L084_EvictionLootGuard.scheduleEvictionReset(termSession, () -> ranTerm.set(true));
    require(!asyncTerm && ranTerm.get(), "terminated EventLoop must execute synchronously");
  }

  private static void prepareSessionOnEventLoop(Session session, String runId, int wireSerial)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(1);
    session.channel().eventLoop().execute(() -> {
      session.account("l084ToctouUser");
      session.accountId(1L);
      session.characterId(CHAR_ID);
      session.playerSelected(true);
      session.dungeonRunId(runId);
      session.combatSector(SECTOR_ID);
      session.villageEntry(false);
      session.combatPlayerHp(100.0);
      session.scenePosition(new float[] {10.0f, 0.0f, 10.0f});
      session.markLootActorSent(wireSerial);
      ready.countDown();
    });
    require(ready.await(5, TimeUnit.SECONDS), "failed to initialize session on EventLoop");
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, ItemLevel INTEGER DEFAULT 1, EquipInfo_EquipPart TEXT DEFAULT '', src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value REAL DEFAULT 0.0)",
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power INTEGER DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))",
          "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal), UNIQUE(character_id,run_id,run_serial))",
          "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES monster_ground_loot(id) ON DELETE CASCADE, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, definition_xml TEXT NOT NULL)")) {
        st.execute(sql);
      }
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL', 2, 'SHARED')");
      st.execute("INSERT OR IGNORE INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount, MaxPossessionLimit, Grade, EquipInfo_MaxDurability) VALUES(1, '" + TEST_ITEM + "', 'MATERIAL', 999, 0, 'COMMON', 0.0)");
      st.execute("INSERT OR IGNORE INTO account(id, login, password_hash, cash_point) VALUES(1, 'l084ToctouUser', 'x', 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold) VALUES(1, 1, 0, 'HeroToctou', 1, 10, 0, 100)");
    }
  }

  private static void insertGroundLoot(
      Database db, int charId, String runId, String sectorId,
      int npcSerial, int runSerial, String itemId, int qty, long gold) throws Exception {
    String sql = "INSERT INTO monster_ground_loot(character_id, run_id, sector_id, npc_serial,"
        + " ordinal, run_serial, item_id, quantity, gold, grade, status_xml, x, y, z, npc_rank,"
        + " enhance_level, state) VALUES(?, ?, ?, ?, 0, ?, ?, ?, ?, 'COMMON', '', 10.0, 0.0, 10.0, 1, 0, 'GROUND')";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setString(3, sectorId);
      ps.setInt(4, npcSerial);
      ps.setInt(5, runSerial);
      ps.setString(6, itemId);
      ps.setInt(7, qty);
      ps.setLong(8, gold);
      ps.executeUpdate();
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), resourceRoot,
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
