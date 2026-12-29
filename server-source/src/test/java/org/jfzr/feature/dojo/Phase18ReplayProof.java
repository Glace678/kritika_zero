// 【模块职责】在匿名、明确标记为合成的四人五分钟轨迹上测容量，再用真实教学房间独立采样。
// 【上下游】新目录、可信标准 zstd、原表派生 NPC 索引；产生本工程 KD2 与观察指纹。
// 【不变量】合成轨迹不是四人团本，20 Hz 道场不冒称 30 Hz；两种文件从头分别标记。
// 【修改指南】完整通道指纹与道场 HP/坐标投影由源头独立记录，供另一语言的读回器比较。
package org.jfzr.feature.dojo;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.jfzr.feature.replay.MatchReplayArchiveService;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class Phase18ReplayProof {
  private Phase18ReplayProof() {}

  private static int[][] squad(int tick) {
    int[][] rows = new int[4][11];
    for (int t = 0; t < 4; t++) {
      double a = (tick + t * 150) * 0.007;
      int[] v = rows[t];
      v[0] = (int) Math.round(3900 * Math.sin(a) + 500 * t);
      v[1] = (int) Math.round(150 * Math.sin(a * 3 + t));
      v[2] = (int) Math.round(4400 * Math.cos(a * 0.8 + t));
      v[3] = Math.floorMod((int) Math.round(18000 * Math.sin(a * 0.2 + t)), 36000);
      boolean hit = (tick + t * 19) % 83 == 0;
      v[4] = hit ? 100 + t : 0;
      v[5] = Math.max(1, 5800 - ((tick + 14 * t) % 620) * 6);
      v[6] = 950 - (tick * 2 + t * 31) % 690;
      v[7] = 500 - (tick + 20 * t) % 275;
      v[8] = hit ? 35 + (tick * 7) % 165 : 0;
      v[9] = hit && (tick / 83) % 3 == 0 ? 8 : 0;
    }
    for (int t = 0; t < 4; t++) {
      rows[t][10] = rows[(t + 1) % 4][8];
    }
    return rows;
  }

  private static void numbers(MessageDigest hash, int... row) {
    var buf = ByteBuffer.allocate(row.length * 4);
    for (int x : row) {
      buf.putInt(x);
    }
    hash.update(buf.array());
  }

  private static String hex(MessageDigest hash) {
    return HexFormat.of().formatHex(hash.digest());
  }

  private static void fixture(Path dir, Path zstd) throws Exception {
    var accepted = MessageDigest.getInstance("SHA-256");
    try (var out =
        new MatchReplayArchiveService(
            dir.resolve("squad.kd2"),
            zstd,
            MatchReplayArchiveService.Source.CONTROLLED_FIXTURE,
            30,
            4)) {
      for (int i = 0; i < 9000; i++) {
        int[][] r = squad(i);
        out.append(r);
        for (int[] a : r) {
          numbers(accepted, a);
        }
      }
      out.seal();
    }
    try (var out =
        new MatchReplayArchiveService(
            dir.resolve("eight.kd2"),
            zstd,
            MatchReplayArchiveService.Source.CONTROLLED_FIXTURE,
            30,
            4)) {
      for (int i = 0; i < 8; i++) {
        out.append(squad(i));
      }
      out.seal();
    }
    Files.writeString(
        dir.resolve("fixture-source.sha256"), hex(accepted) + "\n", StandardOpenOption.CREATE_NEW);
  }

  private static void observedTrack(MessageDigest sum, Object raw, int hp) {
    List<?> xyz = (List<?>) raw;
    int[] data = new int[4];
    for (int i = 0; i < 3; i++) {
      data[i] = (int) Math.round(((Number) xyz.get(i)).doubleValue() * 1000);
    }
    data[3] = hp;
    numbers(sum, data);
  }

  private static void observedSnapshot(MessageDigest sum, Map<String, Object> state) {
    observedTrack(
        sum, state.get("player_position"), ((Number) state.get("practice_player_hp")).intValue());
    for (Object v : (List<?>) state.get("npcs")) {
      Map<?, ?> npc = (Map<?, ?>) v;
      observedTrack(sum, npc.get("position"), ((Number) npc.get("practice_hp")).intValue());
    }
  }

  private static void dojo(Path dir, Path zstd, StockNpcDecisionBook book) throws Exception {
    var console = new SparringConsole(book);
    console.command("open 70 authored-practice".split(" "));
    console.command("spawn GoblinInfantry front 1.2 0 0".split(" "));
    var room = console.current();
    var hash = MessageDigest.getInstance("SHA-256");
    room.startReplay(dir.resolve("dojo.kd2"), zstd);
    for (int i = 0; i < 160; i++) {
      if (i == 50) {
        room.walk(.6, 0);
      }
      if (i == 85) {
        room.walk(0, 0);
      }
      if (i == 100) {
        room.guard(true);
      }
      if (i == 125) {
        room.guard(false);
      }
      room.advance();
      observedSnapshot(hash, room.snapshot());
    }
    if (room.finishReplay() != 160) {
      throw new AssertionError("lost observed tick");
    }
    Files.writeString(
        dir.resolve("dojo-source.sha256"), hex(hash) + "\n", StandardOpenOption.CREATE_NEW);
  }

  private static StockNpcDecisionBook.Actor withoutFiles(StockNpcDecisionBook.Actor actor) {
    return new StockNpcDecisionBook.Actor(actor.source(), actor.order(), actor.id(), actor.rank(),
        actor.actionList(), actor.defaultAction(), actor.sight(), actor.radius(), actor.height(),
        actor.options(), java.util.List.of());
  }

  private static void verifyRegisteredClock(Path database, StockNpcDecisionBook book, String id)
      throws Exception {
    var actor = book.find(id, null);
    var registration = actor.references().stream().filter(StockNpcDecisionBook.ActionFile::looseExact)
        .map(StockNpcDecisionBook.ActionFile::path).distinct().toList();
    var reference = new org.jfzr.combat.NativeNpcActionClock(database).actions(actor.actionList(), registration);
    if (reference.isEmpty()) {
      throw new AssertionError("stock actor has no registered single-projectile cue: " + id);
    }
    var clock = new org.jfzr.combat.NativeNpcActionClock(database);
    var room = new SparringRoom(70, SparringRoom.Mode.STOCK_OBSERVE);
    var emptyActor = withoutFiles(actor);
    var inputs = java.util.List.of(emptyActor, actor, emptyActor, actor, actor);
    for (int sequence = 0; sequence < inputs.size(); sequence++) {
      var selected = inputs.get(sequence);
      int serial = room.spawn(selected, false, 1 + sequence * 2.0, 0, 0, clock);
      var actual = room.mobs.get(serial - 1).nativeCues;
      var expected = selected == emptyActor ? java.util.Map.of() : reference;
      if (!actual.equals(expected)) {
        throw new AssertionError("stale NPC registration cues for " + id + " at spawn " + sequence);
      }
    }
    System.out.printf("REGISTERED_ACTIONS actor=%s sources=%d cues=%d room_spawns=%d%n",
        id, registration.size(), reference.size(), inputs.size());
  }

  private static Object field(Object object, String name) throws Exception {
    var declared = object.getClass().getDeclaredField(name);
    declared.setAccessible(true);
    return declared.get(object);
  }

  private static int countReturned(ArenaPacketPool pool) {
    var borrowed = new ArrayList<int[][]>();
    for (int i = 0; i < 512; i++) {
      var frame = pool.tryBorrow();
      if (frame != null) {
        borrowed.add(frame);
      }
    }
    borrowed.forEach(pool::release);
    return borrowed.size();
  }

  private static void abortPool(Path dir, Path zstd) throws Exception {
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path partial = dir.resolve("abandoned.kd2");
    room.startReplay(partial, zstd);
    Object capture = field(room, "replay");
    var queue = (java.util.Queue<?>) field(capture, "queue");
    var worker = (Thread) field(capture, "worker");
    var pool = (ArenaPacketPool) field(capture, "framesPool");
    int backlog = 0;
    for (int tick = 0; tick < 1024 && backlog < 128; tick++) {
      room.advance();
      backlog = queue.size();
    }
    if (backlog < 128) {
      room.abortReplay();
      throw new AssertionError("Require a genuine recorder backlog, observed " + backlog);
    }
    room.abortReplay();
    worker.join(8500);
    if (worker.isAlive() || room.isRecording() || Files.exists(partial)) {
      throw new AssertionError("Detached recorder still running or abandoned output published");
    }
    try (var paths = Files.list(dir)) {
      if (paths.anyMatch(path -> path.getFileName().toString().startsWith(".p18-record-"))) {
        throw new AssertionError("Temporary replay blocks not closed");
      }
    }
    int returned = countReturned(pool);

    // Same owner room can immediately start a new real, independently sealed replay.
    Path retry = dir.resolve("retry.kd2");
    room.startReplay(retry, zstd);
    for (int tick = 0; tick < 41; tick++) {
      room.advance();
    }
    if (room.finishReplay() != 41 || !Files.isRegularFile(retry)) {
      throw new AssertionError("Valid recording after abort was not sealed");
    }
    var digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(retry));
    String checksum = HexFormat.of().formatHex(digest);
    System.out.printf("ABORT backlog=%d returned=%d retryFrames=41 retryBytes=%d retrySha=%s%n",
        backlog, returned, Files.size(retry), checksum);
    if (returned != 512) {
      throw new AssertionError("Abandoned recording lost " + (512 - returned) + " borrowed buffers");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--abort-pool".equals(args[0])) {
      abortPool(Path.of(args[1]), Path.of(args[2]));
      return;
    }
    if (args.length == 3 && "--stagger-sight".equals(args[0])) {
      try (var book = new StockNpcDecisionBook(Path.of(args[1]), args[2])) {
        DojoStaggerSightRegression.verify(book);
      }
      return;
    }
    if (args.length == 5 && "--registered-clock".equals(args[0])) {
      try (var book = new StockNpcDecisionBook(Path.of(args[2]), args[3])) {
        verifyRegisteredClock(Path.of(args[1]), book, args[4]);
      }
      return;
    }
    Path dir = Path.of(args[0]);
    Path zstd = Path.of(args[1]);
    fixture(dir, zstd);
    try (var book = new StockNpcDecisionBook(Path.of(args[2]), args[3])) {
      DojoStaggerSightRegression.verify(book);
      dojo(dir, zstd, book);
    }
  }
}
