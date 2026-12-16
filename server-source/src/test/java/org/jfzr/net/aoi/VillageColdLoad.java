// 【模块职责】在三种人群分布中测量原生村庄位置帧与排队时延，用同一服务的真实 SQLite 批写器压测。
// 【上游入口与下游输出】只接受一个全新空目录，生成合成位置和队列、每轮编码字节及逐次计时 CSV。
// 【线程模型与不变量】移动阶段并发，事件循环在同步栅栏后统一推进。内嵌通道不冒充真实网络链路。
// 【安全修改指南（供人类与轻量 AI 阅读）】稠密反例、六字节头、慢帧和无包查询不能删，必须保留两种全量基线。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class VillageColdLoad implements AutoCloseable {
  private static final int HEADER = 6;
  private final SessionManager registry = new SessionManager();
  private final AtomicLong clock = new AtomicLong();
  private final VillagePositionStream stream =
      new VillagePositionStream(registry, this::forward, clock::get, 1.);
  private final String tag;
  private final int columns;
  private final Session[] seats;
  private final float gap;
  private int tick;
  private int packets;
  private int rows;
  private int bytes;
  private final boolean[] used;

  private VillageColdLoad(String tag, int people, int columns, float gap) {
    this.tag = tag;
    this.columns = columns;
    this.gap = gap;
    seats = new Session[people];
    used = new boolean[people];
    for (int index = 0; index < people; index++) {
      seats[index] = create(index);
    }
    for (Session viewer : seats) {
      introduceOthers(viewer);
    }
    baseline();
  }

  private static void require(boolean test, String message) {
    if (!test) {
      throw new AssertionError(message);
    }
  }

  private void introduceOthers(Session viewer) {
    for (Session actor : seats) {
      if (actor != viewer) {
        stream.introduced(viewer, actor, actor.sceneIdentity(), actor.scenePosition(), actor.sceneDirection());
      }
    }
  }

  private static int size(List<Map<String, Object>> members) {
    return HEADER + StageLifecycleNativeCodec.encode(3872, Map.of("Positions", members)).length;
  }

  private void baseline() {
    List<Map<String, Object>> all = new ArrayList<>();
    for (int i = 1; i < seats.length; i++) {
      Session actor = seats[i];
      all.add(VillagePositionStream.entry(actor.playerSerial(), actor.scenePosition(), actor.sceneDirection()));
    }
    int single = size(all.subList(0, 1));
    int paired = size(all.subList(0, 2));
    int full = size(all);
    require(full == single + (seats.length - 2) * (paired - single), "variable-width position");
    System.out.printf(Locale.ROOT, "layout,%s,%d,%d,%d,%d%n", tag, seats.length, single, paired, full);
  }

  private Session create(int index) {
    int serial = index + 1;
    var channel = new EmbeddedChannel();
    channel.freezeTime();
    Session actor = new Session("synthetic-" + serial, channel, Stage.GAME);
    actor.characterId(serial);
    actor.playerSerial(serial);
    actor.villageEntry(true);
    actor.currentStage("Court");
    actor.combatSector("Square");
    actor.identityFrameSent(true);
    actor.villageASent(true);
    float x = (index % columns - columns / 2) * gap;
    float z = (index / columns - seats.length / columns / 2) * gap;
    actor.sceneIdentity(new RoleBusinessFrames.Scene(serial, 1, 1, "town",
        x, 2, z, 0, 0, 1, 1, 1, 1, serial, false, true));
    registry.add(actor);
    return actor;
  }

  private void forward(Session viewer, Packet value) {
    require(value.opcode() == 3872, "wrong frame");
    require(((EmbeddedChannel) viewer.channel()).writeOutbound(value), "no outbound record");
  }

  private static float height(int step) {
    return 2.f + step * .001f;
  }

  private void move(int index, int step) {
    Session seat = seats[index];
    var scene = seat.sceneIdentity();
    float delta = (step % 25 - 12) * .0125f;
    seat.scenePosition(new float[] {scene.x() + delta, height(step), scene.z()});
    stream.changed(seat);
  }

  private void inspect(Session viewer, Packet frame) {
    var nativeFrame = StageLifecycleNativeCodec.decode(3872, frame.body());
    List<?> positions = (List<?>) nativeFrame.values().get("Positions");
    require(!positions.isEmpty(), "empty frame");
    java.util.Arrays.fill(used, false);
    for (Object entry : positions) {
      var value = (Map<?, ?>) ((Map<?, ?>) entry).get("Value");
      int id = ((Number) value.get("Serial")).intValue();
      require(id != viewer.playerSerial() && id > 0 && id <= seats.length && !used[id - 1], "wrong member");
      used[id - 1] = true;
      Map<?, ?> world = (Map<?, ?>) value.get("Position");
      require(((Number) world.get("Y")).floatValue() == height(tick), "not the latest value");
    }
    packets++;
    bytes += HEADER + frame.bodyLength();
    rows += positions.size();
  }

  private long runOne(Session seat, long interval) {
    var channel = (EmbeddedChannel) seat.channel();
    long start = System.nanoTime();
    channel.advanceTimeBy(interval, TimeUnit.NANOSECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
    channel.checkException();
    Packet frame = channel.readOutbound();
    long elapsed = System.nanoTime() - start;
    require(channel.readOutbound() == null, "more than one mixed packet");
    if (frame != null) {
      inspect(seat, frame);
    }
    return elapsed;
  }

  private void advance() {
    tick++;
    long next = (tick * 1_000_000_000L + 59) / 60;
    long interval = next - clock.getAndSet(next);
    packets = 0;
    bytes = 0;
    rows = 0;
    long elapsed = 0;
    for (Session seat : seats) {
      elapsed += runOne(seat, interval);
    }
    System.out.printf(Locale.ROOT, "emit,%s,%d,%d,%d,%d,%d%n", tag, tick, elapsed, packets, rows, bytes);
  }

  private void simulate(int steps) {
    for (int step = 1; step <= steps; step++) {
      for (int i = 0; i < seats.length; i++) {
        move(i, step);
      }
      advance();
    }
  }

  private long[] queue(int index, int step, SqliteWriteBatchEngine database) throws Exception {
    long start = System.nanoTime();
    move(index, step);
    long moved = System.nanoTime();
    var flush = database.submit(false, connection -> {
      try (var insert = connection.prepareStatement("INSERT INTO ticks(actor,clock) VALUES(?,?)")) {
        insert.setInt(1, index);
        insert.setInt(2, step);
        return insert.executeUpdate();
      }
    });
    long queued = System.nanoTime();
    require(flush.get(15, TimeUnit.SECONDS) == 1, "write rejected");
    return new long[] {moved - start, queued - start, System.nanoTime() - start};
  }

  private void wave(ExecutorService pool, SqliteWriteBatchEngine db, int step) throws Exception {
    var ready = new CountDownLatch(seats.length);
    var start = new CountDownLatch(1);
    var jobs = new ArrayList<Future<long[]>>();
    for (int i = 0; i < seats.length; i++) {
      int actor = i;
      jobs.add(pool.submit(() -> {
        ready.countDown();
        require(start.await(10, TimeUnit.SECONDS), "release timed out");
        return queue(actor, step, db);
      }));
    }
    require(ready.await(10, TimeUnit.SECONDS), "workers did not reach barrier");
    start.countDown();
    for (int i = 0; i < jobs.size(); i++) {
      long[] t = jobs.get(i).get(25, TimeUnit.SECONDS);
      System.out.printf(Locale.ROOT, "dispatch,%d,%d,%d,%d,%d%n", step, i, t[0], t[1], t[2]);
    }
    advance();
  }

  private void contend(Path directory) throws Exception {
    Path file = directory.resolve("pressure.sqlite");
    try (Database db = new Database(file.toString())) {
      try (var connection = db.open(); var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE ticks(actor INTEGER, clock INTEGER, PRIMARY KEY(actor,clock))");
      }
      try (var engine = new SqliteWriteBatchEngine(db, 5, 2);
          var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        for (int step = 1; step <= 24; step++) {
          wave(pool, engine, step);
        }
        require(engine.queued() == 0 && engine.errors() == 0, "persistence error");
        require(ManagementFactory.getThreadMXBean().findDeadlockedThreads() == null, "platform thread deadlock");
        System.out.printf(Locale.ROOT, "writer,%d,%d%n", engine.commits(), engine.errors());
      }
    }
  }

  @Override
  public void close() {
    for (Session actor : seats) {
      stream.forget(actor);
      require(!((EmbeddedChannel) actor.channel()).finishAndReleaseAll(), "pending delivery");
    }
  }

  public static void main(String[] args) throws Exception {
    require(args.length == 1, "provide a fresh test directory");
    Path root = Path.of(args[0]).toRealPath();
    try (var files = Files.list(root)) {
      require(files.findAny().isEmpty(), "private directory is not empty");
    }
    System.out.printf(Locale.ROOT, "meta,%d%n", ProcessHandle.current().pid());
    try (var normal = new VillageColdLoad("spaced", 100, 10, 24.f)) {
      normal.simulate(120);
    }
    try (var control = new VillageColdLoad("crowded", 100, 10, 1.f)) {
      control.simulate(24);
    }
    try (var concurrent = new VillageColdLoad("concurrent", 200, 20, 24.f)) {
      concurrent.contend(root);
    }
  }
}
