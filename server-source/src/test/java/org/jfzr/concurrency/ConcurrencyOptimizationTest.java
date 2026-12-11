package org.jfzr.concurrency;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.KeepAliveScheduler;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketHandler;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

/**
 * End-to-end verification suite for Phase 5 S02 Concurrency, Session Zero-Leak,
 * SQLite WAL Read-Write Separation + Group-Commit Batching, and Netty Low-GC Framing.
 */
public final class ConcurrencyOptimizationTest {
  private static EquipmentSnapshot.Item syntheticItem(
      String slot, String itemId, int enhanceLevel, Map<String, Float> statuses) {
    return new EquipmentSnapshot.Item(
        slot,
        1L,
        1L,
        itemId,
        null,
        itemId.hashCode(),
        1L,
        35,
        "RARE",
        100.0f,
        1,
        statuses,
        Map.of(),
        100.0f,
        enhanceLevel,
        Map.of());
  }

  private static Path resolveResourceRoot(String[] args) {
    if (args.length >= 1 && args[0] != null && !args[0].isBlank()) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    String envRoot = System.getenv("JFZR_RESOURCE_ROOT");
    if (envRoot != null && !envRoot.isBlank()) {
      return Path.of(envRoot).toAbsolutePath().normalize();
    }
    for (Path candidate :
        List.of(
            Path.of("resource-minimal"),
            Path.of("../resource-minimal"),
            Path.of("../../../Resource"),
            Path.of("E:/疾风之刃/Resource"),
            Path.of("/var/tmp/kritika_work/runtime/Resource"))) {
      if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    return Path.of("resource-minimal").toAbsolutePath().normalize();
  }

  private ConcurrencyOptimizationTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceRoot = resolveResourceRoot(args);

    Path tempDir = Files.createTempDirectory("s02-concurrency-test-");
    try {
      verifyLuaStripCommentsAndLocale(resourceRoot);
      verifyLockFreePlayerStatusParity(tempDir.resolve("status_parity.db"), resourceRoot);
      verifyThousandSessionsZeroLeak(tempDir.resolve("session_leak.db"), resourceRoot);
      verifySqliteWalReadWriteAndBatching(tempDir.resolve("wal_rw_batch.db"));
      verifyNettyLowGcFramingAndCoalescing(tempDir.resolve("netty_frame.db"));
      System.out.println(
          "PASS: S02 ConcurrencyOptimizationTest (status lock-free parity, 1000-session 0-leak, SQLite WAL RW+batch, Netty low-GC framing)");
    } finally {
      deleteDirectoryCleanly(tempDir);
    }
  }

  private static void verifyLuaStripCommentsAndLocale(Path resourceRoot) throws Exception {
    Method strip = PlayerStatusCalculator.class.getDeclaredMethod("stripComments", String.class);
    strip.setAccessible(true);
    String sample = "actor:SetInt(\"MaxHp\", 10) -- line comment\nlocal s='x\\\"--y'\n--[=[block\nz]=]\n";
    String cleaned = (String) strip.invoke(null, sample);
    if (cleaned.length() != sample.length()
        || cleaned.contains("line comment")
        || cleaned.contains("block")
        || !cleaned.contains("\"MaxHp\"")
        || !cleaned.contains("x\\\"--y")) {
      throw new AssertionError("stripComments failed inline quote/comment invariants");
    }

    Path formulaDir = resourceRoot.resolve("Common/Script/Formula");
    if (Files.isDirectory(formulaDir)) {
      List<Path> scripts;
      try (var stream = Files.list(formulaDir)) {
        scripts = stream.filter(p -> p.toString().endsWith(".lua")).toList();
      }
      if (scripts.isEmpty()) {
        throw new AssertionError("Expected Lua formula scripts in " + formulaDir);
      }
      for (Path script : scripts) {
        String raw = new String(Files.readAllBytes(script), StandardCharsets.ISO_8859_1);
        String out = (String) strip.invoke(null, raw);
        if (raw.length() != out.length()) {
          throw new AssertionError("Length mismatch after stripComments: " + script);
        }
      }
    }

    Thread asyncLoader = Locale.loadAsync(resourceRoot);
    asyncLoader.join(15_000L);
    if (Files.isRegularFile(resourceRoot.resolve("Common/Database/FontConfig_zh-Hans.txt"))) {
      if (!Locale.isLoaded() || Locale.size() < 100_000) {
        throw new AssertionError("Expected >100k localized entries, got " + Locale.size());
      }
    }
  }

  private static void verifyLockFreePlayerStatusParity(Path dbPath, Path resourceRoot)
      throws Exception {
    try (Database db = new Database(dbPath)) {
      db.init();
      SoloGuildProgress.bind(db, resourceRoot);
      SoloGuildProgress.learnSkill(db, 101L, "Guild_Buff_Skill_AttackPower", 3);

      PlayerStatusCalculator calculator = new PlayerStatusCalculator(db, resourceRoot);
      List<EquipmentSnapshot.Item> items =
          List.of(
              syntheticItem("MAIN_WEAPON", "TestBlade_2", 2, Map.of("AttackPower", 125.0f, "CriticalRating", 15.5f)),
              syntheticItem("BODY", "TestArmor_3", 3, Map.of("Armor", 40.0f, "MaxHp", 350.0f)));
      EquipmentSnapshot gear = new EquipmentSnapshot(101L, items, "rev-gear-101", Map.of("MAIN_WEAPON", 0, "BODY", 1));

      PlayerStatusCalculator.Result baseline = calculator.calculate("WARRIOR", 35, gear);
      if (baseline.value("AttackPower") <= 125.0 || baseline.revision().length() != 64) {
        throw new AssertionError("Unexpected baseline status calculation: " + baseline);
      }

      int threads = 16;
      int iterationsPerThread = 120;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch startGate = new CountDownLatch(1);
      List<Future<Void>> futures = new ArrayList<>();

      for (int t = 0; t < threads; t++) {
        final int tid = t;
        futures.add(
            pool.submit(
                () -> {
                  startGate.await();
                  for (int i = 0; i < iterationsPerThread; i++) {
                    PlayerStatusCalculator.Result r = calculator.calculate("WARRIOR", 35, gear);
                    if (!r.revision().equals(baseline.revision())
                        || !r.values().equals(baseline.values())) {
                      throw new AssertionError("Concurrent status parity drift at thread " + tid);
                    }
                    long tempCharId = 10_000L + (tid * 200L) + i;
                    EquipmentSnapshot ephemeral =
                        new EquipmentSnapshot(
                            tempCharId,
                            List.of(
                                syntheticItem(
                                    "MAIN_WEAPON", "TestBlade_4", 4, Map.of("AttackPower", (float) (i + 1)))),
                            "rev-" + tempCharId,
                            Map.of("MAIN_WEAPON", 0));
                    PlayerStatusCalculator.Result er = calculator.calculate("ASSASSIN", 20 + (i % 30), ephemeral);
                    if (er.value("AttackPower") <= 0.0) {
                      throw new AssertionError("Invalid ephemeral AttackPower");
                    }
                    calculator.evictCharacter(tempCharId);
                  }
                  return null;
                }));
      }
      startGate.countDown();
      for (Future<Void> fut : futures) {
        fut.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();
      pool.awaitTermination(10, TimeUnit.SECONDS);

      calculator.evictCharacter(101L);
      if (calculator.cachedCount() != 0) {
        throw new AssertionError(
            "Expected 0 cached entries after character eviction, got " + calculator.cachedCount());
      }
    } finally {
      unlinkSqliteFiles(dbPath);
    }
  }

  private static void verifyThousandSessionsZeroLeak(Path dbPath, Path resourceRoot)
      throws Exception {
    SessionManager manager = new SessionManager("game");
    AccountRegistry registry = new AccountRegistry(60_000L);
    AtomicInteger removeHookCount = new AtomicInteger();
    manager.onRemove(
        removed -> {
          removeHookCount.incrementAndGet();
          QuestAuxiliarySync.reset(removed);
        });

    try (Database db = new Database(dbPath)) {
      db.init();
      SoloGuildProgress.bind(db, resourceRoot);

      int totalCycles = 1000;
      int waveSize = 50;
      for (int base = 0; base < totalCycles; base += waveSize) {
        List<EmbeddedChannel> channels = new ArrayList<>(waveSize);
        List<Session> waveSessions = new ArrayList<>(waveSize);
        for (int offset = 0; offset < waveSize; offset++) {
          int idx = base + offset + 1;
          EmbeddedChannel ch = new EmbeddedChannel();
          Session session = manager.create(ch);
          KeepAliveScheduler.start(ch, 5_000L, session::touch);

          String acct = "leak_acct_" + idx;
          String token = registry.issueTransfer("local-game", acct);
          if (registry.consumeTransfer("local-game", acct, token) == null) {
            throw new AssertionError("Transfer token handoff failed for " + acct);
          }

          session.accountId(idx);
          session.accountLogin(acct);
          session.characterId(idx);
          session.characterName("Role" + idx);
          session.actorStatusValues(Map.of("AttackPower", 500.0, "MaxHp", 3200.0));
          session.putAttribute("custom.combat", Map.of("combo", idx));
          session.enqueueGatedFrame(new Packet(0x9F65, new byte[] {1, 2, 3}));
          QuestAuxiliarySync.markPublished(session, "quest:unlock:" + idx);
          QuestAuxiliarySync.markPublished(session, "quest:title:" + idx);

          if (session.activeCacheEntries() < 4 || !KeepAliveScheduler.isAttached(ch)) {
            throw new AssertionError("Expected populated session state during active lifecycle");
          }
          channels.add(ch);
          waveSessions.add(session);
        }

        for (int i = 0; i < waveSize; i++) {
          EmbeddedChannel ch = channels.get(i);
          Session session = waveSessions.get(i);
          KeepAliveScheduler.stop(ch);
          manager.remove(session);
          ch.finishAndReleaseAll();
          if (!session.isClosed() || session.activeCacheEntries() != 0 || KeepAliveScheduler.isAttached(ch)) {
            throw new AssertionError("Session or KeepAliveScheduler leaked entries after disconnect");
          }
        }
      }

      if (manager.size() != 0
          || manager.totalActiveCacheEntries() != 0
          || registry.pendingCount() != 0
          || removeHookCount.get() != totalCycles) {
        throw new AssertionError(
            "Residual session leak detected: active="
                + manager.size()
                + " cache="
                + manager.totalActiveCacheEntries()
                + " pendingTransfers="
                + registry.pendingCount()
                + " hooks="
                + removeHookCount.get());
      }
    }

    try (Database verifyCloseDb = new Database(dbPath)) {
      SoloGuildProgress.bind(verifyCloseDb, resourceRoot);
      if (verifyCloseDb.attachmentCount() == 0) {
        throw new AssertionError("Expected bound SoloGuildProgress attachment before close");
      }
      verifyCloseDb.close();
      if (verifyCloseDb.attachmentCount() != 0) {
        throw new AssertionError("Database attachment leaked after close()");
      }
    } finally {
      unlinkSqliteFiles(dbPath);
    }
  }

  private static void verifySqliteWalReadWriteAndBatching(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath)) {
      db.withWriteTxn(
          conn -> {
            try (Statement st = conn.createStatement()) {
              st.execute(
                  "CREATE TABLE wal_counter (id INTEGER PRIMARY KEY, cnt INTEGER NOT NULL CHECK(cnt >= 0))");
              for (int i = 1; i <= 16; i++) {
                st.execute("INSERT INTO wal_counter(id, cnt) VALUES(" + i + ", 0)");
              }
            }
            return null;
          });

      int readers = 12;
      int writers = 6;
      ExecutorService pool = Executors.newFixedThreadPool(readers + writers);
      CountDownLatch gate = new CountDownLatch(1);
      List<Callable<Void>> tasks = new ArrayList<>();

      for (int r = 0; r < readers; r++) {
        tasks.add(
            () -> {
              gate.await();
              for (int i = 0; i < 80; i++) {
                try (Connection c = db.open();
                    PreparedStatement ps =
                        c.prepareStatement("SELECT SUM(cnt) FROM wal_counter WHERE id >= ?")) {
                  ps.setInt(1, 1);
                  try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getLong(1) < 0L) {
                      throw new AssertionError("Invalid concurrent WAL read sum");
                    }
                  }
                }
              }
              return null;
            });
      }

      for (int w = 0; w < writers; w++) {
        final int slot = (w % 16) + 1;
        tasks.add(
            () -> {
              gate.await();
              for (int i = 0; i < 25; i++) {
                try (Connection c = db.open();
                    Statement st = c.createStatement()) {
                  st.execute("BEGIN IMMEDIATE");
                  try (PreparedStatement ps =
                      c.prepareStatement("UPDATE wal_counter SET cnt = cnt + 1 WHERE id = ?")) {
                    ps.setInt(1, slot);
                    ps.executeUpdate();
                  }
                  st.execute("COMMIT");
                }
              }
              return null;
            });
      }

      List<Future<Void>> futures = new ArrayList<>();
      for (Callable<Void> task : tasks) {
        futures.add(pool.submit(task));
      }
      gate.countDown();
      for (Future<Void> fut : futures) {
        fut.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();
      pool.awaitTermination(10, TimeUnit.SECONDS);

      List<CompletableFuture<Void>> batchFutures = new ArrayList<>();
      CompletableFuture<Void> failingFuture = null;
      for (int i = 0; i < 40; i++) {
        if (i == 19) {
          failingFuture =
              db.enqueueWrite(
                  conn -> {
                    try (PreparedStatement ps =
                        conn.prepareStatement("UPDATE wal_counter SET cnt = -999 WHERE id = 1")) {
                      ps.executeUpdate();
                    }
                  });
        } else {
          final int rowId = (i % 16) + 1;
          batchFutures.add(
              db.enqueueWrite(
                  conn -> {
                    try (PreparedStatement ps =
                        conn.prepareStatement("UPDATE wal_counter SET cnt = cnt + 1 WHERE id = ?")) {
                      ps.setInt(1, rowId);
                      ps.executeUpdate();
                    }
                  }));
        }
      }

      db.flushWrites(Duration.ofSeconds(10));
      for (CompletableFuture<Void> ok : batchFutures) {
        ok.get(5, TimeUnit.SECONDS);
      }
      if (failingFuture == null || !failingFuture.isCompletedExceptionally()) {
        throw new AssertionError("Expected SAVEPOINT-isolated constraint failure on task #19");
      }

      long totalCount =
          db.withReadOnly(
              conn -> {
                try (PreparedStatement ps = conn.prepareStatement("SELECT SUM(cnt) FROM wal_counter");
                    ResultSet rs = ps.executeQuery()) {
                  return rs.next() ? rs.getLong(1) : -1L;
                }
              });
      long expected = (writers * 25L) + 39L;
      if (totalCount != expected) {
        throw new AssertionError(
            "Expected exact WAL counter sum " + expected + ", got " + totalCount);
      }
    } finally {
      unlinkSqliteFiles(dbPath);
    }
  }

  private static void verifyNettyLowGcFramingAndCoalescing(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath)) {
      db.init();
      SessionManager sessions = new SessionManager("game");
      AtomicInteger receivedPackets = new AtomicInteger();

      PacketHandler handler =
          new PacketHandler() {
            @Override
            public void onConnect(Session session) {}

            @Override
            public void onPacket(Session session, Packet packet) {
              receivedPackets.incrementAndGet();
              byte[] replyBody = new byte[] {0x11, 0x22, 0x33, 0x44};
              WriteBatchScope.writeFrame(
                  session.channel(),
                  ConnectionHandler.STREAM_GAME,
                  packet.opcode() + 1,
                  replyBody,
                  0,
                  replyBody.length,
                  null);
              WriteBatchScope.writeFrame(
                  session.channel(),
                  ConnectionHandler.STREAM_GAME,
                  packet.opcode() + 2,
                  replyBody,
                  0,
                  replyBody.length,
                  null);
            }

            @Override
            public void onDisconnect(Session session) {}
          };

      EmbeddedChannel channel = new EmbeddedChannel(new ConnectionHandler(sessions, handler));
      if (sessions.size() != 1) {
        throw new AssertionError("Expected 1 active session on channelActive");
      }

      ByteBuffer wire = ByteBuffer.allocate(6 + 8 + 8).order(ByteOrder.LITTLE_ENDIAN);
      wire.putShort((short) 6).putShort((short) ConnectionHandler.STREAM_HEARTBEAT).putShort((short) 0x0237);
      wire.putShort((short) 8).putShort((short) ConnectionHandler.STREAM_GAME).putShort((short) 0x1000).putShort((short) 0x55AA);
      wire.putShort((short) 8).putShort((short) ConnectionHandler.STREAM_GAME).putShort((short) 0x2000).putShort((short) 0x66BB);
      byte[] fullStream = wire.array();

      channel.writeInbound(Unpooled.copiedBuffer(fullStream, 0, 9));
      channel.writeInbound(Unpooled.copiedBuffer(fullStream, 9, fullStream.length - 9));

      if (receivedPackets.get() != 2) {
        throw new AssertionError("Expected 2 dispatched game packets (heartbeat bypassed), got " + receivedPackets.get());
      }

      int outboundBuffers = 0;
      int totalOutboundBytes = 0;
      ByteBuf outBuf;
      while ((outBuf = channel.readOutbound()) != null) {
        outboundBuffers++;
        totalOutboundBytes += outBuf.readableBytes();
        outBuf.release();
      }
      if (outboundBuffers != 1 || totalOutboundBytes != 40) {
        throw new AssertionError(
            "Expected 1 coalesced ByteBuf of 40 bytes, got buffers="
                + outboundBuffers
                + " bytes="
                + totalOutboundBytes);
      }

      channel.close().syncUninterruptibly();
      if (sessions.size() != 0) {
        throw new AssertionError("Expected 0 residual sessions after channel.close()");
      }
    } finally {
      unlinkSqliteFiles(dbPath);
    }
  }

  private static void unlinkSqliteFiles(Path dbFile) {
    if (dbFile == null) return;
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      try {
        Files.deleteIfExists(Path.of(dbFile.toString() + suffix));
      } catch (IOException ignored) {
      }
    }
  }

  private static void deleteDirectoryCleanly(Path dir) {
    if (dir == null || !Files.exists(dir)) return;
    try (var walk = Files.walk(dir)) {
      List<Path> paths =
          walk.sorted((a, b) -> Integer.compare(b.getNameCount(), a.getNameCount())).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    } catch (IOException ignored) {
    }
  }
}
