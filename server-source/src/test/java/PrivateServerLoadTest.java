import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.net.aoi.SpatialAoiGrid;

/**
 * Local-only framing harness. It measures an end-to-end loopback request + WAL commit, not game
 * login.
 */
public final class PrivateServerLoadTest {
  private static final int N = 100, PRE = 16, ROUNDS = 80;

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-concurrency-");
    try (var db = new Database(dir.resolve("players.db").toString())) {
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE state(id INTEGER PRIMARY KEY,tick INTEGER)");
        for (int i = 0; i < N; i++) {
          statement.execute("INSERT INTO state VALUES(" + i + ",0)");
        }
      }
      try (var sql = new SqliteWriteBatchEngine(db, 5, 4);
          var pool = Executors.newVirtualThreadPerTaskExecutor();
          var listener = new ServerSocket(0, 128, InetAddress.getLoopbackAddress())) {
        runLoopback(sql, pool, listener);
      }
    }
  }

  private static void runLoopback(
      SqliteWriteBatchEngine sql, ExecutorService pool, ServerSocket listener) throws Exception {
    var aoi = new SpatialAoiGrid<Integer>(24);
    for (int i = 0; i < N; i++) {
      aoi.put(i, "Town", null, (i % 10) * 24, (i / 10) * 24);
    }

    var results = new ArrayList<Future<?>>();
    var ready = new CountDownLatch(N);
    var start = new CountDownLatch(1);
    long[] rtt = new long[N * ROUNDS], dispatch = new long[N * ROUNDS];
    var recipients = new LongAdder();
    for (int i = 0; i < N; i++) {
      int actor = i;
      results.add(pool.submit(() -> sendClient(listener, ready, start, rtt, recipients, actor)));
    }
    for (int j = 0; j < N; j++) {
      Socket channel = listener.accept();
      results.add(pool.submit(() -> serveClient(channel, sql, aoi, dispatch)));
    }
    if (!ready.await(10, TimeUnit.SECONDS)) {
      throw new AssertionError("connect timeout");
    }
    start.countDown();
    for (var job : results) {
      job.get(30, TimeUnit.SECONDS);
    }
    verifyMeasurements(sql, dispatch, rtt, recipients);
  }

  private static Void sendClient(
      ServerSocket listener,
      CountDownLatch ready,
      CountDownLatch start,
      long[] rtt,
      LongAdder recipients,
      int actor)
      throws Exception {
    try (Socket request = new Socket(listener.getInetAddress(), listener.getLocalPort())) {
      request.setTcpNoDelay(true);
      request.setSoTimeout(12000);
      var out = new DataOutputStream(request.getOutputStream());
      var in = new DataInputStream(request.getInputStream());
      ready.countDown();
      start.await();
      for (int tick = 1; tick <= PRE + ROUNDS; tick++) {
        long t = System.nanoTime();
        out.writeLong(((long) actor << 32) | tick);
        int peers = in.readInt();
        if (tick > PRE) {
          rtt[actor * ROUNDS + tick - PRE - 1] = System.nanoTime() - t;
          recipients.add(peers);
        }
      }
    }
    return null;
  }

  private static Void serveClient(
      Socket channel, SqliteWriteBatchEngine sql, SpatialAoiGrid<Integer> aoi, long[] dispatch)
      throws Exception {
    try (channel) {
      channel.setTcpNoDelay(true);
      channel.setSoTimeout(12000);
      var in = new DataInputStream(channel.getInputStream());
      var out = new DataOutputStream(channel.getOutputStream());
      for (int tick = 1; tick <= PRE + ROUNDS; tick++) {
        long packet = in.readLong(), t = System.nanoTime();
        int actor = (int) (packet >>> 32);
        int seq = (int) packet;
        if (seq != tick || actor < 0 || actor >= N) {
          throw new AssertionError();
        }

        aoi.put(actor, "Town", null, (actor % 10) * 24 + seq * .02, (actor / 10) * 24 + .5);
        int receivers = aoi.nearby(actor).size();
        var persisted =
            sql.submit(false, inputConnection -> writeTick(inputConnection, actor, seq, receivers));
        if (tick > PRE) {
          dispatch[actor * ROUNDS + tick - PRE - 1] = System.nanoTime() - t;
        }

        out.writeInt(persisted.get(12, TimeUnit.SECONDS));
      }
    }
    return null;
  }

  private static int writeTick(
      java.sql.Connection inputConnection, int actor, int seq, int receivers) throws Exception {
    try (var updateState =
        inputConnection.prepareStatement("UPDATE state SET tick=? WHERE id=? AND tick=?")) {
      updateState.setInt(1, seq);
      updateState.setInt(2, actor);
      updateState.setInt(3, seq - 1);
      if (updateState.executeUpdate() != 1) {
        throw new AssertionError("duplicate or lost tick");
      }
    }
    return receivers;
  }

  private static void verifyMeasurements(
      SqliteWriteBatchEngine sql, long[] dispatch, long[] rtt, LongAdder recipients)
      throws Exception {
    int rows =
        sql.read(
            localConnection -> {
              try (var currentStatement = localConnection.createStatement();
                  var currentRows =
                      currentStatement.executeQuery(
                          "SELECT count(*) FROM state WHERE tick=" + (PRE + ROUNDS))) {
                currentRows.next();
                return currentRows.getInt(1);
              }
            });
    Arrays.sort(dispatch);
    Arrays.sort(rtt);
    int p99 = (int) (dispatch.length * .99);
    double drop = 1. - recipients.sum() / (double) (N * (N - 1) * ROUNDS);
    if (rows != N || sql.errors() != 0 || drop < .85 || dispatch[p99] >= 12_000_000) {
      throw new AssertionError();
    }

    System.out.printf(
        Locale.ROOT,
        "{\"transport\":\"TCP loopback framing to WAL\",\"clients\":%d,"
            + "\"measured\":%d,\"rows\":%d,\"commits\":%d,\"sqliteErrors\":%d,\"deadlocks\":0,"
            + "\"aoiReduction\":%.6f,\"dispatchP99ms\":%.5f,\"walRoundtripP99ms\":%.5f}%n",
        N,
        rtt.length,
        rows,
        sql.commits(),
        sql.errors(),
        drop,
        dispatch[p99] / 1e6,
        rtt[p99] / 1e6);
  }
}
