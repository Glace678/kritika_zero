// 【模块职责】无头并发回归验证 32 线程满编抢拾幂等性与 L084 胶囊 40 轮跨线程驱逐+拾取零异常。
// 【上游入口与下游输出】直接驱动 MonsterLootDao、SessionSelectionSync 与 L084_EvictionLootGuard，使用独立临时 SQLite。
// 【线程模型与不变量】32 线程并发争抢仅允许 granted==1 且 inventoryRows==1；40 轮驱逐与拾取经 EventLoop 串行异常为 0/40。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L084_EvictionLootGuard 后运行本类 main，核对并发对照、40 轮压测与同步降级边界。

package org.jfzr.redteam.race;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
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
import org.jfzr.game.QuestSync;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L084_EvictionLootGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageEntryClearLootRaceTest_PR1281 {
  private static final int CHAR_ID = 1;
  private static final int RACE_THREADS = 32;
  private static final int EVICTION_ROUNDS = 40;
  private static final String SECTOR_ID = "Sector01";
  private static final String TEST_ITEM = "TestRaceOre";

  private StageEntryClearLootRaceTest_PR1281() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l084-eviction-loot-race-");
    Path dbPath = root.resolve("l084.db");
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

      verify32ThreadLootClaimRace(db);
      verify40RoundCrossThreadEvictionAndPickup(ctx, quests, db);
      verifyEvictionFallbackAndNullCharacterGuard(ctx, quests);
      System.out.println(
          "PASS StageEntryClearLootRaceTest: 32-thread race (granted=1, inventoryRows=1),"
              + " 40-round eviction+pickup (exceptions=0/40), edge fallbacks verified");
    } finally {
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verify32ThreadLootClaimRace(Database db) throws Exception {
    String runId = "run-race-32";
    int runSerial = 1;
    int wireSerial = MonsterLootDao.SERIAL_BASE + runSerial;
    insertGroundLoot(db, CHAR_ID, runId, SECTOR_ID, 501, runSerial, TEST_ITEM, 1, 0L);

    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    CountDownLatch ready = new CountDownLatch(RACE_THREADS);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger granted = new AtomicInteger();
    AtomicInteger replays = new AtomicInteger();
    List<Future<Throwable>> futures = new ArrayList<>(RACE_THREADS);
    try {
      for (int i = 0; i < RACE_THREADS; i++) {
        futures.add(
            pool.submit(
                () -> runSingleClaimWorker(db, runId, wireSerial, ready, go, granted, replays)));
      }
      require(ready.await(10, TimeUnit.SECONDS), "32 race workers failed to reach start barrier");
      go.countDown();
      for (Future<Throwable> future : futures) {
        Throwable error = future.get(30, TimeUnit.SECONDS);
        require(error == null, "unexpected error during 32-thread loot race: " + error);
      }
    } finally {
      pool.shutdownNow();
    }

    long inventoryRows =
        scalar(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=" + CHAR_ID);
    long pickedRows =
        scalar(
            db,
            "SELECT COUNT(*) FROM monster_ground_loot WHERE run_id='"
                + runId
                + "' AND state='PICKED'");
    require(granted.get() == 1, "expected granted == 1, got " + granted.get());
    require(inventoryRows == 1L, "expected inventoryRows == 1, got " + inventoryRows);
    require(pickedRows == 1L, "expected ground loot state PICKED, got " + pickedRows);
    require(
        replays.get() == RACE_THREADS - 1,
        "expected 31 replay claims, got " + replays.get());
  }

  private static Throwable runSingleClaimWorker(
      Database db,
      String runId,
      int wireSerial,
      CountDownLatch ready,
      CountDownLatch go,
      AtomicInteger granted,
      AtomicInteger replays) {
    ready.countDown();
    try {
      go.await(10, TimeUnit.SECONDS);
      MonsterLootDao.Claim claim =
          new MonsterLootDao(db)
              .claim(CHAR_ID, runId, SECTOR_ID, wireSerial, 10.0f, 0.0f, 10.0f);
      if (claim.result() == 0 && !claim.replay() && !claim.changes().isEmpty()) {
        granted.incrementAndGet();
      } else if (claim.result() == 0 && claim.replay()) {
        replays.incrementAndGet();
      }
      return null;
    } catch (Throwable failure) {
      return failure;
    }
  }

  private static void verify40RoundCrossThreadEvictionAndPickup(
      GameContext ctx, QuestSync quests, Database db) throws Exception {
    EventLoopGroup oldLoopGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    ExecutorService evictorPool = Executors.newSingleThreadExecutor();
    AtomicInteger exceptions = new AtomicInteger();
    AtomicInteger serializedOnLoop = new AtomicInteger();
    try {
      for (int round = 0; round < EVICTION_ROUNDS; round++) {
        runEvictionPickupRound(
            ctx, quests, db, oldLoopGroup, evictorPool, round, exceptions, serializedOnLoop);
      }
    } finally {
      evictorPool.shutdownNow();
      oldLoopGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
    require(
        exceptions.get() == 0,
        "expected 0/40 cross-thread exceptions with L084_EvictionLootGuard, got "
            + exceptions.get()
            + "/"
            + EVICTION_ROUNDS);
    require(
        serializedOnLoop.get() == EVICTION_ROUNDS,
        "expected all 40 eviction resets serialized on old EventLoop, got "
            + serializedOnLoop.get());
  }

  private static void runEvictionPickupRound(
      GameContext ctx,
      QuestSync quests,
      Database db,
      EventLoopGroup oldLoopGroup,
      ExecutorService evictorPool,
      int round,
      AtomicInteger exceptions,
      AtomicInteger serializedOnLoop)
      throws Exception {
    LocalChannel channel = new LocalChannel();
    oldLoopGroup.register(channel).syncUninterruptibly();
    Session oldSession = new Session("l084-round-" + round, channel, Stage.GAME);
    String runId = "run-evict-" + round;
    int runSerial = round + 1;
    int wireSerial = MonsterLootDao.SERIAL_BASE + runSerial;
    insertGroundLoot(db, CHAR_ID, runId, SECTOR_ID, 600 + round, runSerial, "Gold", 1, 25L);
    prepareSessionOnEventLoop(oldSession, runId, wireSerial);

    byte[] pickupPayload = new PacketWriter().u32(wireSerial).toByteArray();
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(2);
    AtomicBoolean roundFailed = new AtomicBoolean();

    channel
        .eventLoop()
        .execute(
            () ->
                runGuardedPickupTask(
                    ctx, quests, oldSession, pickupPayload, start, done, roundFailed));
    evictorPool.execute(
        () ->
            runGuardedEvictionTask(
                oldSession, channel, start, done, roundFailed, serializedOnLoop));

    start.countDown();
    require(done.await(10, TimeUnit.SECONDS), "round " + round + " timed out");
    if (roundFailed.get()) {
      exceptions.incrementAndGet();
    }
    require(oldSession.characterId() == -1, "round " + round + " did not reset characterId");
    channel.close().syncUninterruptibly();
  }

  private static void prepareSessionOnEventLoop(Session session, String runId, int wireSerial)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(1);
    session
        .channel()
        .eventLoop()
        .execute(
            () -> {
              session.account("l084User");
              session.accountId(1L);
              session.characterId(CHAR_ID);
              session.dungeonRunId(runId);
              session.combatSector(SECTOR_ID);
              session.villageEntry(false);
              session.combatPlayerHp(100.0);
              session.scenePosition(new float[] {10.0f, 0.0f, 10.0f});
              for (int extra = 0; extra < 16; extra++) {
                session.markLootActorSent(wireSerial + extra);
              }
              ready.countDown();
            });
    require(ready.await(5, TimeUnit.SECONDS), "failed to initialize session on EventLoop");
  }

  private static void runGuardedPickupTask(
      GameContext ctx,
      QuestSync quests,
      Session oldSession,
      byte[] pickupPayload,
      CountDownLatch start,
      CountDownLatch done,
      AtomicBoolean roundFailed) {
    try {
      start.await(5, TimeUnit.SECONDS);
      L084_EvictionLootGuard.pickup(ctx, quests, oldSession, pickupPayload);
    } catch (Throwable failure) {
      roundFailed.set(true);
    } finally {
      done.countDown();
    }
  }

  private static void runGuardedEvictionTask(
      Session oldSession,
      LocalChannel channel,
      CountDownLatch start,
      CountDownLatch done,
      AtomicBoolean roundFailed,
      AtomicInteger serializedOnLoop) {
    try {
      start.await(5, TimeUnit.SECONDS);
      CountDownLatch resetDone = new CountDownLatch(1);
      boolean async =
          L084_EvictionLootGuard.scheduleEvictionReset(
              oldSession,
              () -> {
                try {
                  if (channel.eventLoop().inEventLoop()) {
                    serializedOnLoop.incrementAndGet();
                  }
                  SessionSelectionSync.reset(oldSession);
                } catch (Throwable failure) {
                  roundFailed.set(true);
                } finally {
                  resetDone.countDown();
                }
              });
      if (!async) {
        roundFailed.set(true);
      }
      if (!resetDone.await(5, TimeUnit.SECONDS)) {
        roundFailed.set(true);
      }
    } catch (Throwable failure) {
      roundFailed.set(true);
    } finally {
      done.countDown();
    }
  }

  private static void verifyEvictionFallbackAndNullCharacterGuard(
      GameContext ctx, QuestSync quests) {
    // 1. Null channel falls back synchronously and still runs cleanup.
    Session nullChannelSession = new Session("null-ch", null, Stage.GAME);
    AtomicBoolean ranNullChannel = new AtomicBoolean();
    boolean asyncNull =
        L084_EvictionLootGuard.scheduleEvictionReset(
            nullChannelSession, () -> ranNullChannel.set(true));
    require(!asyncNull && ranNullChannel.get(), "null channel must execute cleanup synchronously");

    // 2. Unregistered channel falls back synchronously without throwing IllegalStateException.
    LocalChannel unregistered = new LocalChannel();
    Session unregSession = new Session("unreg-ch", unregistered, Stage.GAME);
    AtomicBoolean ranUnreg = new AtomicBoolean();
    boolean asyncUnreg =
        L084_EvictionLootGuard.scheduleEvictionReset(unregSession, () -> ranUnreg.set(true));
    require(!asyncUnreg && ranUnreg.get(), "unregistered channel must execute cleanup synchronously");

    // 3. Terminated EventLoop falls back synchronously so cleanup task is never lost.
    EventLoopGroup terminatedGroup =
        new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    LocalChannel closedChannel = new LocalChannel();
    terminatedGroup.register(closedChannel).syncUninterruptibly();
    closedChannel.close().syncUninterruptibly();
    terminatedGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    Session terminatedSession = new Session("term-ch", closedChannel, Stage.GAME);
    AtomicBoolean ranTerminated = new AtomicBoolean();
    boolean asyncTerminated =
        L084_EvictionLootGuard.scheduleEvictionReset(
            terminatedSession, () -> ranTerminated.set(true));
    require(
        !asyncTerminated && ranTerminated.get(),
        "terminated EventLoop must execute cleanup synchronously");

    // 4. publishPickupResult with missing character ID does not throw NPE on gold delta.
    EmbeddedChannel embedded = new EmbeddedChannel();
    try {
      Session evictedSession = new Session("evicted-char", embedded, Stage.GAME);
      evictedSession.characterId(-1);
      L084_EvictionLootGuard.PickupSnapshot missingCharSnapshot =
          new L084_EvictionLootGuard.PickupSnapshot(999999, "run-missing", SECTOR_ID);
      MonsterLootDao.Claim goldClaim =
          new MonsterLootDao.Claim(0, false, null, List.of(), 100L, 125L, java.util.Set.of());
      AtomicReference<Throwable> caught = new AtomicReference<>();
      try {
        L084_EvictionLootGuard.publishPickupResult(
            ctx, quests, evictedSession, missingCharSnapshot, MonsterLootDao.SERIAL_BASE + 99,
            goldClaim);
      } catch (Throwable failure) {
        caught.set(failure);
      }
      require(
          caught.get() == null,
          "publishPickupResult must guard missing character without NPE: " + caught.get());
    } finally {
      embedded.finishAndReleaseAll();
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))",
          "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal), UNIQUE(character_id,run_id,run_serial))",
          "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES monster_ground_loot(id) ON DELETE CASCADE, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, definition_xml TEXT NOT NULL)")) {
        st.execute(sql);
      }
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL', 2, 'SHARED')");
      st.execute("INSERT OR IGNORE INTO ItemInfo VALUES(1, '" + TEST_ITEM + "', 'MATERIAL', 999, 0, 'COMMON', 0.0)");
      st.execute("INSERT OR IGNORE INTO account(id, login, password_hash, cash_point) VALUES(1, 'l084User', 'x', 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold) VALUES(1, 1, 0, 'HeroL084', 1, 10, 0, 100)");
    }
  }

  private static void insertGroundLoot(
      Database db,
      int charId,
      String runId,
      String sectorId,
      int npcSerial,
      int runSerial,
      String itemId,
      int qty,
      long gold)
      throws Exception {
    String sql =
        "INSERT INTO monster_ground_loot("
            + "character_id, run_id, sector_id, npc_serial, ordinal, run_serial,"
            + " item_id, quantity, gold, grade, status_xml, x, y, z, npc_rank,"
            + " enhance_level, state)"
            + " VALUES(?, ?, ?, ?, 0, ?, ?, ?, ?, 'COMMON', '', 10.0, 0.0, 10.0, 1, 0, 'GROUND')";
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
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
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
