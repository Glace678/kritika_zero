// 【模块职责】执行第十二期兼容路由，区分离线编解码和线上权威回执。
// 【上游入口与下游输出】由 GameHandler 派发，写入 P12WaveStateDao，真实网络只发有依据的业务结果。
// 【线程模型与不变量】事件循环不共享可变包体；拒发仍记审计，不把未知战局改写为胜利。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改消息结算时复测 P12AllWavesRegression 和无结果的在线回包。
package org.jfzr.feature;

import io.netty.channel.Channel;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.internal.ThreadExecutorMap;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feature-flagged dispatcher for Phase 12 Waves 1-5 protocol completion (482 C2S routes).
 *
 * <p>Symbol table:
 * C2S = client-to-server uplink opcode; S2C = server-to-client reply opcode;
 * Rollback flag = {@code -Djfzr.p12.waves=false} restores 100% legacy behavior with zero writes;
 * Stock sync flag = {@code -Djfzr.p12.stockSync=true} enables atomic stock save integration.
 *
 * <p>Runtime persistence: lazily manages a shared per-{@link Database}
 * {@link SqliteWriteBatchEngine} (5 ms WAL coalesce window, 2 read-only WAL readers) and a cached
 * {@link P12WaveStateDao} via a lock-free fast-path registry, attaching Netty event-loop
 * termination + JVM shutdown hooks for clean flush before {@link Database#close}.
 */
public final class P12WaveRouter {
  private static final Logger log = LoggerFactory.getLogger(P12WaveRouter.class);
  private static final String FLAG_KEY = "jfzr.p12.waves";
  private static final int BATCH_WINDOW_MS = 5;
  private static final int BATCH_READER_COUNT = 2;
  private static final int MAX_OPCODE_SLOTS = 65536;
  private static final int[] REDLINE_LIST = {
    0x0019, 0x764E, 0xA528, 0x35DF, 0x38F0, 0xA14C, 0xD9D9, 0xDCE6
  };
  private static final boolean[] REDLINE_TABLE = buildRedlineTable();

  private static final Object BATCH_LOCK = new Object();
  private static final ConcurrentHashMap<Database, SqliteWriteBatchEngine> FAST_ENGINES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Database, P12WaveStateDao> FAST_DAOS =
      new ConcurrentHashMap<>();
  private static final Map<Database, Set<EventExecutorGroup>> HOOKED_GROUPS =
      new ConcurrentHashMap<>();
  private static final AtomicBoolean SHUTDOWN_HOOK_INSTALLED = new AtomicBoolean();

  private P12WaveRouter() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_KEY, "true"));
  }

  public static boolean isRedlineOpcode(int opcode) {
    return opcode >= 0 && opcode < MAX_OPCODE_SLOTS && REDLINE_TABLE[opcode];
  }

  public static SqliteWriteBatchEngine batchEngineFor(Database database) {
    if (database == null) {
      return null;
    }
    SqliteWriteBatchEngine toClose = null;
    SqliteWriteBatchEngine current;
    synchronized (BATCH_LOCK) {
      Set<EventExecutorGroup> groups = HOOKED_GROUPS.get(database);
      if (groups != null && !groups.isEmpty()) {
        groups.removeIf(EventExecutorGroup::isTerminated);
        if (groups.isEmpty()) {
          toClose = FAST_ENGINES.remove(database);
          FAST_DAOS.remove(database);
          HOOKED_GROUPS.remove(database);
        }
      }
      current = FAST_ENGINES.get(database);
    }
    closeQuietly(toClose);
    return current;
  }

  public static void flushBatchEngine(Database database) {
    if (database == null) {
      return;
    }
    P12WaveStateDao dao = FAST_DAOS.get(database);
    if (dao != null) {
      dao.flush();
    }
  }

  public static void shutdownBatchEngine(Database database) {
    if (database == null) {
      return;
    }
    SqliteWriteBatchEngine engine;
    synchronized (BATCH_LOCK) {
      engine = FAST_ENGINES.remove(database);
      FAST_DAOS.remove(database);
      HOOKED_GROUPS.remove(database);
    }
    closeQuietly(engine);
  }

  public static void shutdownAllBatchEngines() {
    List<SqliteWriteBatchEngine> engines;
    synchronized (BATCH_LOCK) {
      if (FAST_ENGINES.isEmpty()) {
        HOOKED_GROUPS.clear();
        FAST_DAOS.clear();
        return;
      }
      engines = new ArrayList<>(FAST_ENGINES.values());
      FAST_ENGINES.clear();
      FAST_DAOS.clear();
      HOOKED_GROUPS.clear();
    }
    for (SqliteWriteBatchEngine engine : engines) {
      closeQuietly(engine);
    }
  }

  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (!isEnabled() || context == null || clientSession == null || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode)) {
      return false;
    }
    if (P12RaidQueries.supports(opcode)) {
      var schema = P12BinaryWireCodec.route(opcode);
      respondRaidQuery(
          context.database(), schema, reply -> context.sendPacket(clientSession, reply));
      return true;
    }
    Channel channel = clientSession.channel();
    SqliteWriteBatchEngine batchEngine = resolveSharedBatchEngine(context.database(), channel);
    boolean canBatch =
        channel != null && channel.eventLoop() != null && channel.eventLoop().inEventLoop();
    AtomicBoolean stockWalletDirty = new AtomicBoolean();
    List<P12StockSaveBridge.InventorySlotSync> stockInventorySync = new ArrayList<>();
    List<FeatureDb.InventoryChange> acquiredItems = new ArrayList<>();
    if (canBatch) {
      try (WriteBatchScope ignored = context.writeBatch(clientSession)) {
        return dispatchAndSync(
            context, batchEngine, clientSession, packet, stockWalletDirty, stockInventorySync, acquiredItems);
      }
    }
    return dispatchAndSync(
        context, batchEngine, clientSession, packet, stockWalletDirty, stockInventorySync, acquiredItems);
  }

  private static boolean dispatchAndSync(
      GameContext context,
      SqliteWriteBatchEngine batchEngine,
      Session clientSession,
      Packet packet,
      AtomicBoolean stockWalletDirty,
      List<P12StockSaveBridge.InventorySlotSync> stockInventorySync,
      List<FeatureDb.InventoryChange> acquiredItems) {
    AtomicReference<AutoBattleRooms.OpponentEndPush> opponentPush = new AtomicReference<>();
    boolean handled =
        dispatchInternal(
            context.database(),
            batchEngine,
            clientSession,
            packet,
            reply -> context.sendPacket(clientSession, reply),
            stockWalletDirty,
            stockInventorySync,
            acquiredItems,
            opponentPush);
    P12StockSyncSender.syncAfterCommit(
        context, clientSession, stockWalletDirty.get(), stockInventorySync);
    if (!acquiredItems.isEmpty()) {
      P12WaveHandlers.syncStockAssets(context, clientSession, false, acquiredItems);
    }
    AutoBattleRooms.OpponentEndPush push = opponentPush.get();
    if (push != null) {
      pushAutoBattleEndToOpponent(context, batchEngine, clientSession, packet.opcode(), push);
    }
    return handled;
  }

  public static boolean dispatch(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    return dispatch(database, null, clientSession, packet, replySink);
  }

  public static boolean dispatch(
      Database database,
      SqliteWriteBatchEngine explicitBatchEngine,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink) {
    return dispatchInternal(
        database, explicitBatchEngine, clientSession, packet, replySink, null, null, null, null);
  }

  private static boolean dispatchInternal(
      Database database,
      SqliteWriteBatchEngine explicitBatchEngine,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink,
      AtomicBoolean stockWalletDirty,
      List<P12StockSaveBridge.InventorySlotSync> stockInventorySync,
      List<FeatureDb.InventoryChange> acquiredItems,
      AtomicReference<AutoBattleRooms.OpponentEndPush> opponentPush) {
    if (!isEnabled() || database == null || clientSession == null || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (isRedlineOpcode(opcode)) {
      return false;
    }
    P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(opcode);
    if (routeSchema == null) {
      return false;
    }
    if (P12RaidQueries.supports(opcode)) {
      respondRaidQuery(database, routeSchema, replySink);
      return true;
    }
    P12WaveStateDao stateDao =
        resolveStateDao(database, explicitBatchEngine, clientSession.channel());
    int characterId = Math.max(0, clientSession.characterId());
    Map<String, Object> overrides =
        P12WaveHandlers.applyBusinessLogic(stateDao, clientSession, routeSchema, packet);
    Object rawPush = overrides.remove(AutoBattleRooms.OPPONENT_END_PUSH_KEY);
    if (opponentPush != null && rawPush instanceof AutoBattleRooms.OpponentEndPush push) {
      opponentPush.set(push);
    }
    P12WaveHandlers.collectStockSync(overrides, stockWalletDirty, acquiredItems);
    if (stockInventorySync != null
        && overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots) {
      for (Object entry : slots) {
        if (entry instanceof P12StockSaveBridge.InventorySlotSync slotSync) {
          stockInventorySync.add(slotSync);
        }
      }
    }
    stateDao.recordHit(
        characterId,
        routeSchema.wave(),
        routeSchema.systemName(),
        routeSchema.c2sOpcode(),
        routeSchema.s2cOpcode(),
        packet.bodyLength());
    // Offline schema inspection serializes even an empty request. A live client must never see
    // unverified outcomes of a match where the native reply has no explicit failure field.
    boolean unresolved = Boolean.TRUE.equals(overrides.get("zenith.suppressUnresolvedReply"));
    if (unresolved && clientSession.channel() != null) {
      return true;
    }
    if (routeSchema.emitsReply() && replySink != null) {
      Packet replyPacket = P12BinaryWireCodec.encodeReply(routeSchema, overrides);
      replySink.accept(replyPacket);
      if (log.isDebugEnabled()) {
        log.debug(
            "[p12-w{}] {} 0x{} -> 0x{} ({}B)",
            new Object[] {
              routeSchema.wave(),
              routeSchema.systemName(),
              Integer.toHexString(routeSchema.c2sOpcode()).toUpperCase(),
              Integer.toHexString(routeSchema.s2cOpcode()).toUpperCase(),
              replyPacket.bodyLength()
            });
      }
    }
    return true;
  }

  private static void pushAutoBattleEndToOpponent(
      GameContext context,
      SqliteWriteBatchEngine batchEngine,
      Session requesterSession,
      int c2sOpcode,
      AutoBattleRooms.OpponentEndPush push) {
    Session opponentSession = findActiveOpponentSession(context, requesterSession, push.characterId());
    if (opponentSession == null) {
      return;
    }
    P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(c2sOpcode);
    if (routeSchema == null || !routeSchema.emitsReply()) {
      return;
    }
    P12WaveStateDao stateDao =
        resolveStateDao(context.database(), batchEngine, opponentSession.channel());
    if (!AutoBattleRooms.consumePendingReceiptForPush(stateDao, push.characterId(), push.battleId())) {
      return;
    }
    Map<String, Object> pushOverrides = new LinkedHashMap<>();
    String account = opponentSession.account() == null ? "" : opponentSession.account();
    pushOverrides.put("Result", 0);
    pushOverrides.put("PlayerSerial", opponentSession.playerSerial());
    pushOverrides.put("RequesterPlayerId", account);
    pushOverrides.put("RequesterAccountId", account);
    pushOverrides.put("OidPlayer", (long) Math.max(0, opponentSession.characterId()));
    pushOverrides.putAll(push.replyFields());
    try {
      Packet pushPacket = P12BinaryWireCodec.encodeReply(routeSchema, pushOverrides);
      context.sendPacket(opponentSession, pushPacket);
      if (push.goldSync()) {
        P12StockSyncSender.syncAfterCommit(context, opponentSession, true, List.of());
      }
    } catch (RuntimeException failure) {
      log.warn(
          "[p12] Failed to push auto-battle end receipt to opponent charId={} battleId={}: {}",
          new Object[] {push.characterId(), push.battleId(), failure.getMessage()},
          failure);
    }
  }

  private static Session findActiveOpponentSession(
      GameContext context, Session requesterSession, int opponentCharacterId) {
    if (context == null || context.sessions() == null || opponentCharacterId <= 0) {
      return null;
    }
    for (Session candidate : context.sessions().all()) {
      if (candidate == null || candidate == requesterSession || candidate.isRevoked()) {
        continue;
      }
      Channel ch = candidate.channel();
      if (candidate.characterId() == opponentCharacterId && ch != null && ch.isActive()) {
        return candidate;
      }
    }
    return null;
  }

  private static P12WaveStateDao resolveStateDao(
      Database database, SqliteWriteBatchEngine explicitEngine, Channel channel) {
    if (explicitEngine != null) {
      SqliteWriteBatchEngine shared = FAST_ENGINES.get(database);
      if (shared == explicitEngine) {
        P12WaveStateDao cached = FAST_DAOS.get(database);
        if (cached != null) {
          return cached;
        }
      }
      return new P12WaveStateDao(database, explicitEngine);
    }
    SqliteWriteBatchEngine shared = resolveSharedBatchEngine(database, channel);
    P12WaveStateDao cached = FAST_DAOS.get(database);
    if (cached != null && shared != null) {
      return cached;
    }
    return new P12WaveStateDao(database, shared);
  }

  private static SqliteWriteBatchEngine resolveSharedBatchEngine(
      Database database, Channel channel) {
    SqliteWriteBatchEngine fast = FAST_ENGINES.get(database);
    EventExecutorGroup owner = resolveOwnerGroup(channel);
    if (fast != null && (owner == null || owner.isTerminated() || isGroupHooked(database, owner))) {
      return fast;
    }
    installJvmShutdownHook();
    synchronized (BATCH_LOCK) {
      SqliteWriteBatchEngine existing = FAST_ENGINES.get(database);
      if (existing != null) {
        attachGroupShutdownLocked(database, channel);
        return existing;
      }
      try {
        SqliteWriteBatchEngine created = createOffLoopBatchEngine(database);
        FAST_ENGINES.put(database, created);
        FAST_DAOS.put(database, new P12WaveStateDao(database, created));
        attachGroupShutdownLocked(database, channel);
        log.info(
            "[p12] Shared SqliteWriteBatchEngine initialized (window={}ms, readers={}, db={})",
            new Object[] {BATCH_WINDOW_MS, BATCH_READER_COUNT, database.file().getFileName()});
        return created;
      } catch (SQLException failure) {
        log.warn("[p12] Could not initialize SqliteWriteBatchEngine: {}", failure.getMessage());
        return null;
      }
    }
  }

  private static boolean isGroupHooked(Database database, EventExecutorGroup owner) {
    Set<EventExecutorGroup> known = HOOKED_GROUPS.get(database);
    return known != null && known.contains(owner);
  }

  private static EventExecutorGroup resolveOwnerGroup(Channel channel) {
    if (channel == null || channel.eventLoop() == null || channel instanceof io.netty.channel.embedded.EmbeddedChannel) {
      return null;
    }
    EventExecutorGroup owner = channel.eventLoop().parent();
    return owner != null ? owner : channel.eventLoop();
  }

  private static SqliteWriteBatchEngine createOffLoopBatchEngine(Database database)
      throws SQLException {
    if (ThreadExecutorMap.currentExecutor() == null) {
      return new SqliteWriteBatchEngine(database, BATCH_WINDOW_MS, BATCH_READER_COUNT);
    }
    AtomicReference<SqliteWriteBatchEngine> created = new AtomicReference<>();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread initThread =
        Thread.ofPlatform()
            .name("p12-wal-init")
            .daemon(true)
            .start(
                () -> {
                  try {
                    created.set(
                        new SqliteWriteBatchEngine(database, BATCH_WINDOW_MS, BATCH_READER_COUNT));
                  } catch (Throwable failure) {
                    error.set(failure);
                  }
                });
    try {
      initThread.join();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new SQLException("Interrupted initializing SqliteWriteBatchEngine", interrupted);
    }
    Throwable failure = error.get();
    if (failure instanceof SQLException sqlEx) {
      throw sqlEx;
    }
    if (failure != null) {
      throw new SQLException("Failed to initialize off-loop SqliteWriteBatchEngine", failure);
    }
    return created.get();
  }

  private static void attachGroupShutdownLocked(Database database, Channel channel) {
    if (!FAST_ENGINES.containsKey(database)) {
      return;
    }
    EventExecutorGroup trackedGroup = resolveOwnerGroup(channel);
    if (trackedGroup == null || trackedGroup.isTerminated()) {
      return;
    }
    Set<EventExecutorGroup> groups =
        HOOKED_GROUPS.computeIfAbsent(database, ignored -> ConcurrentHashMap.newKeySet());
    if (!groups.add(trackedGroup)) {
      return;
    }
    trackedGroup
        .terminationFuture()
        .addListener(ignored -> onGroupTerminated(database, trackedGroup));
  }

  private static void onGroupTerminated(Database database, EventExecutorGroup terminatedGroup) {
    SqliteWriteBatchEngine toClose = null;
    synchronized (BATCH_LOCK) {
      Set<EventExecutorGroup> groups = HOOKED_GROUPS.get(database);
      if (groups != null) {
        groups.remove(terminatedGroup);
        if (groups.isEmpty()) {
          toClose = FAST_ENGINES.remove(database);
          FAST_DAOS.remove(database);
          HOOKED_GROUPS.remove(database);
        }
      }
    }
    closeQuietly(toClose);
  }

  private static void installJvmShutdownHook() {
    if (SHUTDOWN_HOOK_INSTALLED.compareAndSet(false, true)) {
      Runtime.getRuntime()
          .addShutdownHook(new Thread(P12WaveRouter::shutdownAllBatchEngines, "p12-wal-shutdown"));
    }
  }

  private static void respondRaidQuery(
      Database database, P12BinaryWireCodec.RouteSchema schema, Consumer<Packet> replySink) {
    if (replySink == null || schema == null) {
      return;
    }
    try (var conn = database.open()) {
      if (!org.jfzr.pvp.RaidInstanceService.hasRaidTable(conn)) {
        P12RaidQueries.respond(schema, replySink);
        return;
      }
    } catch (SQLException failure) {
      log.warn("[p12] Raid table check failed: {}", failure.getMessage());
      P12RaidQueries.respond(schema, replySink);
      return;
    }
    P12RaidQueries.respond(new P12WaveStateDao(database, null), schema, replySink);
  }

  private static boolean[] buildRedlineTable() {
    boolean[] table = new boolean[MAX_OPCODE_SLOTS];
    for (int opcode : REDLINE_LIST) {
      table[opcode] = true;
    }
    return table;
  }

  private static void closeQuietly(SqliteWriteBatchEngine engine) {
    if (engine == null) {
      return;
    }
    try {
      engine.close();
    } catch (Exception failure) {
      log.debug("[p12] SqliteWriteBatchEngine close ignored: {}", failure.getMessage());
    }
  }
}
