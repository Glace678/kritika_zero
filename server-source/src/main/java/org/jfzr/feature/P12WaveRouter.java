package org.jfzr.feature;

import io.netty.channel.Channel;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.internal.ThreadExecutorMap;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feature-flagged dispatcher for Phase 12 Waves 1-5 protocol completion (482 C2S routes).
 *
 * <p>Symbol table:
 * C2S = client-to-server uplink opcode; S2C = server-to-client reply opcode;
 * Rollback flag = {@code -Djfzr.p12.waves=false} restores 100% legacy behavior with zero writes.
 *
 * <p>Runtime persistence: lazily manages a shared per-{@link Database}
 * {@link SqliteWriteBatchEngine} (5 ms WAL coalesce window, 2 read-only WAL readers) and attaches
 * Netty event-loop termination + JVM shutdown hooks for clean flush before {@link Database#close}.
 *
 * <p>Compliance boundary: SecuritySystem (5 opcodes) and AntiHackingSystem (3 opcodes) are
 * strictly excluded per PROJECT_SPEC.md section 4.2 and rejected prior to route lookup.
 */
public final class P12WaveRouter {
  private static final Logger log = LoggerFactory.getLogger(P12WaveRouter.class);
  private static final String FLAG_KEY = "jfzr.p12.waves";
  private static final int BATCH_WINDOW_MS = 5;
  private static final int BATCH_READER_COUNT = 2;
  private static final Set<Integer> REDLINE_OPCODES =
      Set.of(0x0019, 0x764E, 0xA528, 0x35DF, 0x38F0, 0xA14C, 0xD9D9, 0xDCE6);

  private static final Object BATCH_LOCK = new Object();
  private static final Map<Database, SqliteWriteBatchEngine> SHARED_BATCH_ENGINES =
      new IdentityHashMap<>();
  private static final Map<Database, Set<EventExecutorGroup>> HOOKED_GROUPS =
      new IdentityHashMap<>();
  private static final AtomicBoolean SHUTDOWN_HOOK_INSTALLED = new AtomicBoolean();

  private P12WaveRouter() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_KEY, "true"));
  }

  public static SqliteWriteBatchEngine batchEngineFor(Database database) {
    if (database == null) {
      return null;
    }
    synchronized (BATCH_LOCK) {
      return SHARED_BATCH_ENGINES.get(database);
    }
  }

  public static void shutdownBatchEngine(Database database) {
    if (database == null) {
      return;
    }
    SqliteWriteBatchEngine engine;
    synchronized (BATCH_LOCK) {
      HOOKED_GROUPS.remove(database);
      engine = SHARED_BATCH_ENGINES.remove(database);
    }
    closeQuietly(engine);
  }

  public static void shutdownAllBatchEngines() {
    List<SqliteWriteBatchEngine> engines;
    synchronized (BATCH_LOCK) {
      if (SHARED_BATCH_ENGINES.isEmpty()) {
        HOOKED_GROUPS.clear();
        return;
      }
      engines = new ArrayList<>(SHARED_BATCH_ENGINES.values());
      SHARED_BATCH_ENGINES.clear();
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
    if (REDLINE_OPCODES.contains(opcode) || !P12BinaryWireCodec.supportsC2s(opcode)) {
      return false;
    }
    Channel channel = clientSession.channel();
    SqliteWriteBatchEngine batchEngine = resolveSharedBatchEngine(context.database(), channel);
    boolean canBatch =
        channel != null && channel.eventLoop() != null && channel.eventLoop().inEventLoop();
    if (canBatch) {
      try (WriteBatchScope ignored = context.writeBatch(clientSession)) {
        return dispatch(
            context.database(),
            batchEngine,
            clientSession,
            packet,
            reply -> context.sendPacket(clientSession, reply));
      }
    }
    return dispatch(
        context.database(),
        batchEngine,
        clientSession,
        packet,
        reply -> context.sendPacket(clientSession, reply));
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
    if (!isEnabled() || database == null || clientSession == null || packet == null) {
      return false;
    }
    if (REDLINE_OPCODES.contains(packet.opcode())) {
      return false;
    }
    P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(packet.opcode());
    if (routeSchema == null) {
      return false;
    }
    SqliteWriteBatchEngine effectiveEngine =
        explicitBatchEngine != null
            ? explicitBatchEngine
            : resolveSharedBatchEngine(database, clientSession.channel());
    P12WaveStateDao stateDao = new P12WaveStateDao(database, effectiveEngine);
    int characterId = Math.max(0, clientSession.characterId());
    Map<String, Object> overrides =
        P12WaveHandlers.applyBusinessLogic(stateDao, clientSession, routeSchema, packet);
    stateDao.recordHit(
        characterId,
        routeSchema.wave(),
        routeSchema.systemName(),
        routeSchema.c2sOpcode(),
        routeSchema.s2cOpcode(),
        packet.bodyLength());
    if (routeSchema.emitsReply() && replySink != null) {
      Packet replyPacket = P12BinaryWireCodec.encodeReply(routeSchema, overrides);
      replySink.accept(replyPacket);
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
    return true;
  }

  private static SqliteWriteBatchEngine resolveSharedBatchEngine(
      Database database, Channel channel) {
    installJvmShutdownHook();
    synchronized (BATCH_LOCK) {
      SqliteWriteBatchEngine existing = SHARED_BATCH_ENGINES.get(database);
      if (existing != null) {
        attachGroupShutdown(database, channel);
        return existing;
      }
      try {
        SqliteWriteBatchEngine created = createOffLoopBatchEngine(database);
        SHARED_BATCH_ENGINES.put(database, created);
        attachGroupShutdown(database, channel);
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

  private static void attachGroupShutdown(Database database, Channel channel) {
    if (channel == null || channel.eventLoop() == null) {
      return;
    }
    EventExecutorGroup owner = channel.eventLoop().parent();
    if (owner == null) {
      owner = channel.eventLoop();
    }
    if (owner.isTerminated()) {
      return;
    }
    EventExecutorGroup trackedGroup = owner;
    Set<EventExecutorGroup> groups =
        HOOKED_GROUPS.computeIfAbsent(
            database, ignored -> Collections.newSetFromMap(new IdentityHashMap<>()));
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
          HOOKED_GROUPS.remove(database);
          toClose = SHARED_BATCH_ENGINES.remove(database);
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
