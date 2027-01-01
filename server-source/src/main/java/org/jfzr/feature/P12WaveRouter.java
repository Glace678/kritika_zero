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
import org.jfzr.handler.OpcodeCatalog;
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
  private static final Set<Integer> DIRECT_OWNED_OVERLAP =
      Set.of(
          0x082F, 0x22E3, 0x327F, 0x4063, 0x4247, 0x4350, 0x6ED8, 0x6FCB,
          0x77D2, 0x8192, 0x8674, 0x8712, 0xA12B, 0xC01A, 0xC3A1, 0xEA01,
          0xF0B6, 0x67B6, 0xA84E, 0xFE79);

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

  public static boolean isDirectOwnedOverlap(int opcode) {
    return DIRECT_OWNED_OVERLAP.contains(opcode);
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
    if (!isEnabled()
        || context == null
        || clientSession == null
        || packet == null
        || clientSession.isRevoked()
        || !context.sessions().isActiveAccountOwner(clientSession)
        || (clientSession.gate() != null && clientSession.gate().isOpen())) {
      return false;
    }
    int opcode = packet.opcode();
    if (clientSession.characterId() <= 0 && !isPreCharacterBinaryAllowed(clientSession, opcode)) {
      return false;
    }
    P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(opcode);
    if (isRedlineOpcode(opcode) || isDirectOwnedOverlap(opcode) || routeSchema == null) {
      return false;
    }
    if (!isSceneAllowed(routeSchema, clientSession)) {
      rejectWrongScene(
          routeSchema, clientSession, reply -> context.sendPacket(clientSession, reply));
      return true;
    }
    if (P12RaidQueries.supports(opcode)) {
      respondRaidQuery(
          context.database(), routeSchema, reply -> context.sendPacket(clientSession, reply));
      return true;
    }
    Channel channel = clientSession.channel();
    SqliteWriteBatchEngine batchEngine = resolveSharedBatchEngine(context.database(), channel);
    boolean canBatch =
        channel != null && channel.eventLoop() != null && channel.eventLoop().inEventLoop();
    P12StockSyncSender.PostCommitSync postSync = new P12StockSyncSender.PostCommitSync();
    if (canBatch) {
      try (WriteBatchScope ignored = context.writeBatch(clientSession)) {
        return dispatchAndSync(context, batchEngine, clientSession, packet, postSync);
      }
    }
    return dispatchAndSync(context, batchEngine, clientSession, packet, postSync);
  }

  private static boolean dispatchAndSync(
      GameContext context,
      SqliteWriteBatchEngine batchEngine,
      Session clientSession,
      Packet packet,
      P12StockSyncSender.PostCommitSync postSync) {
    AtomicReference<AutoBattleRooms.OpponentEndPush> opponentPush = new AtomicReference<>();
    List<Packet> pendingReplies = new ArrayList<>();
    boolean handled =
        dispatchInternal(
            context,
            context.database(),
            batchEngine,
            clientSession,
            packet,
            pendingReplies::add,
            postSync,
            opponentPush);
    postSync.flush(context, clientSession);
    for (Packet reply : pendingReplies) {
      context.sendPacket(clientSession, reply);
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
        null, database, explicitBatchEngine, clientSession, packet, replySink, null, null);
  }

  private static boolean dispatchInternal(
      GameContext context,
      Database database,
      SqliteWriteBatchEngine explicitBatchEngine,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink,
      P12StockSyncSender.PostCommitSync postSync,
      AtomicReference<AutoBattleRooms.OpponentEndPush> opponentPush) {
    if (!isEnabled() || database == null || clientSession == null || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (isRedlineOpcode(opcode) || isDirectOwnedOverlap(opcode)) {
      return false;
    }
    P12BinaryWireCodec.RouteSchema routeSchema = resolveRouteSchema(clientSession, packet);
    if (routeSchema == null
        || (clientSession.characterId() <= 0
            && !isPreCharacterDispatchAllowed(clientSession, opcode))) {
      return false;
    }
    if (clientSession.channel() != null && !isSceneAllowed(routeSchema, clientSession)) {
      rejectWrongScene(routeSchema, clientSession, replySink);
      return true;
    }
    if (P12RaidQueries.supports(opcode)) {
      respondRaidQuery(database, routeSchema, replySink);
      return true;
    }
    P12WaveStateDao stateDao =
        resolveStateDao(database, explicitBatchEngine, clientSession.channel());
    int characterId = clientSession.characterId();
    int auditCharacterId = Math.max(0, characterId);
    Map<String, Object> overrides =
        P12WaveHandlers.applyBusinessLogic(context, stateDao, clientSession, routeSchema, packet);
    Object rawPush = overrides.remove(AutoBattleRooms.OPPONENT_END_PUSH_KEY);
    if (opponentPush != null && rawPush instanceof AutoBattleRooms.OpponentEndPush push) {
      opponentPush.set(push);
    }
    if (postSync != null) {
      postSync.collect(overrides);
    }
    stateDao.recordHit(
        auditCharacterId,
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
    emitPushPackets(clientSession, overrides, replySink);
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
  private static final String[] TOWN_PUSH_KEYS = {
    P12TownParcelSupportService.SUMMON_NPC_PUSH_KEY,
    P12TownParcelSupportService.EXP_SUPPORT_COUNT_PUSH_KEY,
    P12TownParcelSupportService.EXP_SUPPORT_SYNC_PUSH_KEY
  };

  private static P12BinaryWireCodec.RouteSchema resolveRouteSchema(
      Session clientSession, Packet packet) {
    int opcode = packet.opcode();
    if (opcode == P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO
        && ReforgeDiceService.matchesReforgePayload(clientSession, packet)) {
      P12BinaryWireCodec.RouteSchema reforgeSchema =
          P12BinaryWireCodec.route(P12InventoryTransformService.OP_REFORGE_DICE);
      if (reforgeSchema != null) {
        return reforgeSchema;
      }
    }
    return P12BinaryWireCodec.route(opcode);
  }

  private static void emitPushPackets(
      Session clientSession, Map<String, Object> overrides, Consumer<Packet> replySink) {
    if (replySink == null || clientSession.channel() == null || overrides == null) {
      return;
    }
    Object raw = overrides.get(org.jfzr.world.zenithboss.WorldBossQueries.PUSH_PACKETS_KEY);
    if (raw instanceof List<?> packets) {
      for (Object item : packets) {
        if (item instanceof Packet pushPacket) {
          replySink.accept(pushPacket);
        }
      }
    }
    for (String key : TOWN_PUSH_KEYS) {
      if (overrides.get(key) instanceof Packet pushPacket) {
        replySink.accept(pushPacket);
      }
    }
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

  private static boolean isPreCharacterBinaryAllowed(Session clientSession, int opcode) {
    return OpcodeCatalog.isPreCharacterBinaryAllowed(opcode) && clientSession.accountId() > 0L;
  }

  private static boolean isPreCharacterDispatchAllowed(Session clientSession, int opcode) {
    return (OpcodeCatalog.isPreCharacterBinaryAllowed(opcode)
            || opcode == P12EventSessionService.OP_CREATE_SECURITY_KB)
        && clientSession.accountId() > 0L;
  }

  private static boolean isSceneAllowed(
      P12BinaryWireCodec.RouteSchema schema, Session clientSession) {
    if (schema.wave() == 1) {
      return !clientSession.villageEntry();
    }
    if (schema.wave() == 2 && isTownOnlyWave2System(schema.systemName())) {
      return clientSession.villageEntry();
    }
    return true;
  }

  private static boolean isTownOnlyWave2System(String systemName) {
    return switch (systemName) {
      case "BankSystem",
          "BettingSystem",
          "CashExchangeSystem",
          "CashShopSystem",
          "ItemTransformSystem",
          "LuckyNumbersSystem",
          "ShopSystem" -> true;
      default -> false;
    };
  }

  private static void rejectWrongScene(
      P12BinaryWireCodec.RouteSchema schema, Session clientSession, Consumer<Packet> replySink) {
    log.warn(
        "[p12] blocked wrong-scene w{} {} op=0x{} inTown={} char={}",
        schema.wave(),
        schema.systemName(),
        Integer.toHexString(schema.c2sOpcode()).toUpperCase(),
        clientSession.villageEntry(),
        clientSession.characterId());
    if (replySink != null && schema.emitsReply() && hasResultField(schema)) {
      replySink.accept(P12BinaryWireCodec.encodeReply(schema, Map.of("Result", 1)));
    }
  }

  private static boolean hasResultField(P12BinaryWireCodec.RouteSchema schema) {
    for (P12BinaryWireCodec.FieldSpec field : schema.fields()) {
      if ("Result".equals(field.name())) {
        return true;
      }
    }
    return false;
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
