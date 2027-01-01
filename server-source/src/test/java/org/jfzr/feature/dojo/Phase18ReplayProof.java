// 【模块职责】在匿名、明确标记为合成的四人五分钟轨迹上测容量，再用真实教学房间独立采样。
// 【上下游】新目录、可信标准 zstd、原表派生 NPC 索引；产生本工程 KD2 与观察指纹。
// 【不变量】合成轨迹不是四人团本，20 Hz 道场不冒称 30 Hz；两种文件从头分别标记。
// 【修改指南】完整通道指纹与道场 HP/坐标投影由源头独立记录，供另一语言的读回器比较。
package org.jfzr.feature.dojo;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.CRC32;
import org.jfzr.feature.replay.MatchReplayArchiveService;
import org.jfzr.pvp.arena.DuelTimeline;
import org.jfzr.pvp.arena.PracticeDlrTape;
import org.jfzr.pvp.arena.PracticeTimebox;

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

  private static long countTempRecordDirs(Path dir) throws IOException {
    try (var entries = Files.list(dir)) {
      return entries
          .filter(p -> p.getFileName().toString().startsWith(".p18-record-"))
          .count();
    }
  }

  private static void verifyArchiveBoundaries(Path root, Path fakeZstd) throws Exception {
    Path fsRoot = root.toAbsolutePath().getRoot();
    try (var ignored =
        new MatchReplayArchiveService(
            fsRoot, fakeZstd, MatchReplayArchiveService.Source.OBSERVED_DOJO, 20, 1)) {
      throw new AssertionError("root path must be rejected");
    } catch (IOException expected) {
      // expected IOException rather than NullPointerException
    }
    Path archiveDir = Files.createDirectory(root.resolve("archive"));
    try (var ignored =
        new MatchReplayArchiveService(
            archiveDir.resolve("bad.kd2"),
            null,
            MatchReplayArchiveService.Source.OBSERVED_DOJO,
            20,
            1)) {
      throw new AssertionError("null compressor must fail");
    } catch (NullPointerException expected) {
      // expected RuntimeException, must clean up .p18-record-*
    }
    if (countTempRecordDirs(archiveDir) != 0) {
      throw new AssertionError("leaked .p18-record-* directory after RuntimeException");
    }
    verifyArchiveFailureState(root, archiveDir);
  }

  private static void verifyArchiveFailureState(Path root, Path archiveDir) throws Exception {
    Path marker = root.resolve("flaky-zstd.once");
    Path flakyZstd = root.resolve("flaky-zstd.sh");
    String script =
        "#!/bin/sh\n"
            + "if [ ! -e \"" + marker + "\" ]; then\n"
            + "  : > \"" + marker + "\"\n"
            + "  exit 1\n"
            + "fi\n"
            + "printf 'ZSTD'\n";
    Files.writeString(flakyZstd, script, StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(flakyZstd, PosixFilePermissions.fromString("rwxr-xr-x"));
    Path failedTarget = archiveDir.resolve("failed.kd2");
    int[][] sample = new int[1][11];
    try (var archive =
        new MatchReplayArchiveService(
            failedTarget, flakyZstd, MatchReplayArchiveService.Source.OBSERVED_DOJO, 20, 1)) {
      for (int i = 0; i < 99; i++) {
        archive.append(sample);
      }
      boolean failedOnSpan = false;
      try {
        archive.append(sample);
      } catch (IOException expected) {
        failedOnSpan = true;
      }
      if (!failedOnSpan) {
        throw new AssertionError("100th frame append must fail when first Zstd run fails");
      }
      try {
        archive.append(sample);
        throw new AssertionError("append after failure must throw IllegalStateException");
      } catch (IllegalStateException expected) {
        // expected IllegalStateException after writeBlock failure
      }
      try {
        archive.seal();
        throw new AssertionError("seal after failure must throw IllegalStateException");
      } catch (IllegalStateException expected) {
        // expected IllegalStateException after writeBlock failure
      }
    }
    if (Files.exists(failedTarget)) {
      throw new AssertionError("failed replay must not publish target .kd2");
    }
    if (countTempRecordDirs(archiveDir) != 0) {
      throw new AssertionError("leaked .p18-record-* directory after writeBlock failure");
    }
  }

  private static int readTrustedSchema(PracticeGhostStore store) throws Exception {
    try (var s = store.db.createStatement();
        var r = s.executeQuery("PRAGMA trusted_schema")) {
      return r.next() ? r.getInt(1) : -1;
    }
  }

  private static void insertRawGhost(
      PracticeGhostStore store, String label, int first, int last, byte[] dlr, byte[] xy)
      throws Exception {
    try (var s =
        store.db.prepareStatement(
            "INSERT INTO"
                + " p18_ghost_tapes(label,first_tick,last_tick,dlr,projection,sha256,projection_sha256)"
                + " VALUES(?,?,?,?,?,?,?)")) {
      s.setString(1, label);
      s.setInt(2, first);
      s.setInt(3, last);
      s.setBytes(4, dlr);
      s.setBytes(5, xy);
      s.setString(6, PracticeGhostStore.hash(dlr));
      s.setString(7, PracticeGhostStore.hash(xy));
      s.executeUpdate();
    }
  }

  private static void expectLoadRejected(PracticeGhostStore store, String label) {
    try {
      store.load(label);
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("expected SQLException loading malformed ghost: " + label);
  }

  private static void expectSaveRejected(
      PracticeGhostStore store, String label, PracticeDlrTape tape) {
    try {
      store.save(label, tape);
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("expected SQLException saving malformed ghost: " + label);
  }

  private static byte[] frameBytes(
      double lx, double lz, double rx, double rz, int lhp, int rhp) {
    return ByteBuffer.allocate(PracticeDlrTape.TRACK_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putDouble(lx)
        .putDouble(lz)
        .putDouble(rx)
        .putDouble(rz)
        .putInt(lhp)
        .putInt(rhp)
        .array();
  }

  private static byte[] patchDlrHeader(byte[] validDlr, int offset, int value, boolean fixCrc) {
    byte[] copy = validDlr.clone();
    ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value);
    if (fixCrc) {
      var crc = new CRC32();
      crc.update(copy, 0, 28);
      crc.update(copy, 32, copy.length - 32);
      ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(28, (int) crc.getValue());
    }
    return copy;
  }

  private static void verifyGhostStoreValidation(PracticeGhostStore store) throws Exception {
    var box = new PracticeTimebox();
    for (int i = 0; i < 5; i++) {
      box.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    PracticeDlrTape multi = box.save(5);
    store.save("valid_multi", multi);
    PracticeDlrTape loaded = store.load("valid_multi");
    if (loaded.first() != multi.first()
        || loaded.last() != multi.last()
        || !Arrays.equals(loaded.dlr(), multi.dlr())
        || !Arrays.equals(loaded.projection(), multi.projection())) {
      throw new AssertionError("valid ghost round-trip mismatch");
    }
    PracticeDlrTape one = box.save(1);
    byte[] zeroDlr = new byte[one.dlr().length];
    byte[] badMagic = patchDlrHeader(one.dlr(), 0, 0x12345678, true);
    byte[] badLen = patchDlrHeader(one.dlr(), 4, one.dlr().length + 4, true);
    byte[] badCrc = patchDlrHeader(one.dlr(), 28, ~ByteBuffer.wrap(one.dlr()).order(ByteOrder.LITTLE_ENDIAN).getInt(28), false);
    byte[] nanProj = frameBytes(Double.NaN, 0.0, 1.0, 1.0, 100, 100);
    byte[] posInfProj = frameBytes(0.0, Double.POSITIVE_INFINITY, 1.0, 1.0, 100, 100);
    byte[] negInfProj = frameBytes(0.0, 0.0, Double.NEGATIVE_INFINITY, 1.0, 100, 100);
    byte[] negHpProj = frameBytes(0.0, 0.0, 1.0, 1.0, -999, -1);
    byte[] badProbeProj = frameBytes(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.5, -999, -1);
    expectSaveRejected(store, "save_null", null);
    expectSaveRejected(store, "save_zero", new PracticeDlrTape(one.first(), one.last(), zeroDlr, one.projection()));
    expectSaveRejected(store, "save_nan", new PracticeDlrTape(one.first(), one.last(), one.dlr(), nanProj));
    expectSaveRejected(store, "save_neghp", new PracticeDlrTape(one.first(), one.last(), one.dlr(), negHpProj));
    insertRawGhost(store, "zero_dlr", one.first(), one.last(), zeroDlr, one.projection());
    insertRawGhost(store, "bad_magic", one.first(), one.last(), badMagic, one.projection());
    insertRawGhost(store, "bad_len", one.first(), one.last(), badLen, one.projection());
    insertRawGhost(store, "bad_crc", one.first(), one.last(), badCrc, one.projection());
    insertRawGhost(store, "nan_proj", one.first(), one.last(), one.dlr(), nanProj);
    insertRawGhost(store, "pos_inf_proj", one.first(), one.last(), one.dlr(), posInfProj);
    insertRawGhost(store, "neg_inf_proj", one.first(), one.last(), one.dlr(), negInfProj);
    insertRawGhost(store, "neg_hp_proj", one.first(), one.last(), one.dlr(), negHpProj);
    insertRawGhost(store, "bad_ghost", one.first(), one.last(), zeroDlr, badProbeProj);
    for (String bad : List.of("zero_dlr", "bad_magic", "bad_len", "bad_crc", "nan_proj", "pos_inf_proj", "neg_inf_proj", "neg_hp_proj", "bad_ghost")) {
      expectLoadRejected(store, bad);
    }
    verifyGhostVelocityAndContinuity(store, multi, one);
  }

  private static byte[] recomputeDlrCrc(byte[] dlr) {
    byte[] copy = dlr.clone();
    var crc = new CRC32();
    crc.update(copy, 0, 28);
    crc.update(copy, 32, copy.length - 32);
    ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(28, (int) crc.getValue());
    return copy;
  }

  private static byte[] patchProjectionFrame(
      byte[] projection, int frameIndex, double lx, double lz, double rx, double rz, int lhp, int rhp) {
    byte[] copy = projection.clone();
    ByteBuffer.wrap(copy, frameIndex * PracticeDlrTape.TRACK_BYTES, PracticeDlrTape.TRACK_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putDouble(lx)
        .putDouble(lz)
        .putDouble(rx)
        .putDouble(rz)
        .putInt(lhp)
        .putInt(rhp);
    return copy;
  }

  private static String ghostMetaDigest(
      String label, int firstTick, int lastTick, String dlrSha, String projSha) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    digest.update("p18_ghost_meta_v1\0".getBytes(StandardCharsets.UTF_8));
    byte[] labelBytes = label.getBytes(StandardCharsets.UTF_8);
    byte[] dlrShaBytes = dlrSha.getBytes(StandardCharsets.UTF_8);
    byte[] projShaBytes = projSha.getBytes(StandardCharsets.UTF_8);
    var intBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
    digest.update(intBuf.clear().putInt(labelBytes.length).array());
    digest.update(labelBytes);
    digest.update(intBuf.clear().putInt(firstTick).array());
    digest.update(intBuf.clear().putInt(lastTick).array());
    digest.update(intBuf.clear().putInt(dlrShaBytes.length).array());
    digest.update(dlrShaBytes);
    digest.update(intBuf.clear().putInt(projShaBytes.length).array());
    digest.update(projShaBytes);
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void assertGhostRejectedBothEnds(
      PracticeGhostStore store, String label, PracticeDlrTape malformed) throws Exception {
    expectSaveRejected(store, label, malformed);
    insertRawGhost(store, label, malformed.first(), malformed.last(), malformed.dlr(), malformed.projection());
    String metaSha =
        ghostMetaDigest(
            label,
            malformed.first(),
            malformed.last(),
            PracticeGhostStore.hash(malformed.dlr()),
            PracticeGhostStore.hash(malformed.projection()));
    try (var s =
        store.db.prepareStatement(
            "INSERT INTO p18_ghost_meta(label,row_sha256) VALUES(?,?)")) {
      s.setString(1, label);
      s.setString(2, metaSha);
      s.executeUpdate();
    }
    expectLoadRejected(store, label);
  }

  private static void verifyGhostVelocityAndContinuity(
      PracticeGhostStore store, PracticeDlrTape multi, PracticeDlrTape one) throws Exception {
    // 1. Frame 1-2 full-arena teleport without burst
    byte[] teleportProj = patchProjectionFrame(multi.projection(), 1, 12.0, 12.0, -12.0, -12.0, 10000, 10000);
    teleportProj = patchProjectionFrame(teleportProj, 2, -12.0, -12.0, 12.0, 12.0, 10000, 10000);
    assertGhostRejectedBothEnds(
        store, "bad_teleport_f12", new PracticeDlrTape(multi.first(), multi.last(), multi.dlr(), teleportProj));

    // 2. Tamper DLR1 anchor vx = vz = 1e100 with valid CRC32 + first-frame teleport
    int history = ByteBuffer.wrap(one.dlr()).order(ByteOrder.LITTLE_ENDIAN).getInt(20);
    int lastLeftActor = 32 + (history - 1) * DuelTimeline.BYTES + 48;
    byte[] hugeHorizVel = one.dlr().clone();
    ByteBuffer.wrap(hugeHorizVel).order(ByteOrder.LITTLE_ENDIAN)
        .putDouble(lastLeftActor + 32, 1e100)
        .putDouble(lastLeftActor + 40, 1e100);
    hugeHorizVel = recomputeDlrCrc(hugeHorizVel);
    byte[] firstFrameTeleport = frameBytes(11.5, 11.5, -11.5, -11.5, 10000, 10000);
    assertGhostRejectedBothEnds(
        store, "bad_vel_vx_vz", new PracticeDlrTape(one.first(), one.last(), hugeHorizVel, firstFrameTeleport));

    // 3. Tamper DLR1 anchor vy = 1e100 with valid CRC32
    byte[] hugeVertVel = one.dlr().clone();
    ByteBuffer.wrap(hugeVertVel).order(ByteOrder.LITTLE_ENDIAN).putDouble(lastLeftActor + 48, 1e100);
    hugeVertVel = recomputeDlrCrc(hugeVertVel);
    assertGhostRejectedBothEnds(
        store, "bad_vel_vy", new PracticeDlrTape(one.first(), one.last(), hugeVertVel, one.projection()));

    // 4. warm = 1 without burst, first frame teleports to (11.9, 11.9)
    var warmBox = new PracticeTimebox();
    for (int i = 0; i < 11; i++) {
      warmBox.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    PracticeDlrTape warmOne = warmBox.save(1);
    int warmCount = ByteBuffer.wrap(warmOne.dlr()).order(ByteOrder.LITTLE_ENDIAN).getInt(24);
    if (warmCount != 1) {
      throw new AssertionError("expected warm == 1 fixture, got " + warmCount);
    }
    byte[] warmTeleport = frameBytes(11.9, 11.9, -11.9, -11.9, 10000, 10000);
    assertGhostRejectedBothEnds(
        store, "bad_warm1_teleport", new PracticeDlrTape(warmOne.first(), warmOne.last(), warmOne.dlr(), warmTeleport));

    // 5. Legitimate BURST escape round-trip must be accepted
    verifyValidBurstRoundTrip(store);
  }

  private static void verifyValidBurstRoundTrip(PracticeGhostStore store) throws Exception {
    var burstBox = new PracticeTimebox();
    int burstTick = -1;
    for (int t = 1; t <= 80; t++) {
      int leftIn = DuelTimeline.input(0, 0, DuelTimeline.SKILL, 0, 0);
      int rightIn = burstTick < 0 && t >= 60 ? DuelTimeline.input(0, 0, DuelTimeline.BURST, 0, 0) : 0;
      burstBox.step(leftIn, rightIn);
      if (burstTick < 0 && rightIn != 0) {
        burstTick = t;
      }
    }
    PracticeDlrTape burstTape = burstBox.save(80);
    boolean sawBurstReset = false;
    for (int i = 1; i < 80; i++) {
      double[] prev = burstTape.at(i - 1);
      double[] cur = burstTape.at(i);
      if (Math.abs(cur[0] - prev[0]) > 1.2 && cur[0] == -2.0 && cur[1] == 0.0
          && cur[2] == 2.0 && cur[3] == 0.0) {
        sawBurstReset = true;
        break;
      }
    }
    if (!sawBurstReset) {
      throw new AssertionError("burst escape fixture did not trigger a real DuelTimeline.escape jump");
    }
    store.save("valid_burst", burstTape);
    PracticeDlrTape loaded = store.load("valid_burst");
    if (!Arrays.equals(loaded.dlr(), burstTape.dlr())
        || !Arrays.equals(loaded.projection(), burstTape.projection())) {
      throw new AssertionError("valid burst ghost round-trip mismatch");
    }
    PracticeDlrTape warmBurstTape = burstBox.save(15);
    store.save("valid_burst_warm", warmBurstTape);
    PracticeDlrTape loadedWarm = store.load("valid_burst_warm");
    if (!Arrays.equals(loadedWarm.dlr(), warmBurstTape.dlr())
        || !Arrays.equals(loadedWarm.projection(), warmBurstTape.projection())) {
      throw new AssertionError("valid warm burst ghost round-trip mismatch");
    }
  }

  private static void verifyGhostConsoleRejectsBadRecord(Path dir) throws Exception {
    InputStream prevIn = System.in;
    PrintStream prevOut = System.out;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setIn(new ByteArrayInputStream("ghost play bad_ghost\n".getBytes(StandardCharsets.UTF_8)));
    System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try {
      PracticeTimeConsole.main(new String[] {dir.toString()});
    } finally {
      System.setIn(prevIn);
      System.setOut(prevOut);
    }
    String out = captured.toString(StandardCharsets.UTF_8).trim();
    if (!out.contains("\"ok\":false") || out.contains("NaN") || out.contains("Infinity")) {
      throw new AssertionError("bad_ghost must fail cleanly without non-finite JSON: " + out);
    }
  }

  private static void verifyGhostStoreBoundaries(Path root) throws Exception {
    Path trickyDir = Files.createDirectory(root.resolve("ghost?dir#1"));
    try (var created = new PracticeGhostStore(trickyDir)) {
      if (readTrustedSchema(created) != 0) {
        throw new AssertionError("trusted_schema must be OFF on create");
      }
    }
    if (!Files.isRegularFile(trickyDir.resolve("p18_practice_ghosts.sqlite"))) {
      throw new AssertionError("ghost database was not created inside ? directory");
    }
    try (var reopened = new PracticeGhostStore(trickyDir)) {
      if (readTrustedSchema(reopened) != 0) {
        throw new AssertionError("trusted_schema must be OFF on reopen");
      }
      verifyGhostStoreValidation(reopened);
    }
    verifyGhostConsoleRejectsBadRecord(trickyDir);
  }

  private static void verifyPracticeConsoleBoundaries(Path root) throws Exception {
    Path consoleDir = Files.createDirectory(root.resolve("console?dir"));
    try (var svc = new PracticeTimeConsole(consoleDir)) {
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      svc.clock.submit(
          () -> {
            entered.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      if (!entered.await(2, TimeUnit.SECONDS)) {
        throw new AssertionError("clock blocker did not start");
      }
      boolean timedOut = false;
      try {
        svc.call("view");
      } catch (TimeoutException expected) {
        timedOut = true;
      } finally {
        release.countDown();
      }
      if (!timedOut) {
        throw new AssertionError("expected TimeoutException from PracticeTimeConsole.call");
      }
      if (svc.call("view") == null) {
        throw new AssertionError("console did not recover after timeout");
      }
    }
    verifyPracticeConsoleMainLoop(consoleDir);
  }

  private static void verifyPracticeConsoleMainLoop(Path consoleDir) throws Exception {
    InputStream prevIn = System.in;
    PrintStream prevOut = System.out;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    String script = "unknown-cmd\nrewind 1\nview\n";
    System.setIn(new ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)));
    System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try {
      PracticeTimeConsole.main(new String[] {consoleDir.toString()});
    } finally {
      System.setIn(prevIn);
      System.setOut(prevOut);
    }
    String[] lines = captured.toString(StandardCharsets.UTF_8).trim().split("\\R");
    if (lines.length != 3
        || !lines[0].contains("\"ok\":false")
        || !lines[1].contains("\"ok\":false")
        || !lines[2].contains("\"ok\":true")) {
      throw new AssertionError(
          "unexpected PracticeTimeConsole.main output: " + Arrays.toString(lines));
    }
  }

  private static boolean hasRawBlock(Path dir) throws IOException {
    try (var entries = Files.list(dir)) {
      return entries
          .filter(p -> p.getFileName().toString().startsWith(".p18-record-"))
          .anyMatch(p -> Files.exists(p.resolve("block.raw")));
    }
  }

  private static void verifyDojoAbortCleanup(Path root, Path slowZstd) throws Exception {
    Path replayDir = Files.createDirectory(root.resolve("replay-abort"));
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    var capture = new DojoReplayCapture(room, replayDir.resolve("abort.kd2"), slowZstd);
    for (int i = 0; i < 105; i++) {
      room.advance();
      capture.observe(room);
    }
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline && !hasRawBlock(replayDir)) {
      Thread.sleep(10);
    }
    if (!hasRawBlock(replayDir)) {
      throw new AssertionError("worker did not reach compression before abort()");
    }
    long startNanos = System.nanoTime();
    capture.abort();
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    capture.abort();
    if (capture.worker.isAlive()) {
      throw new AssertionError("p18-replay-zstd worker still alive after abort()");
    }
    if (elapsedMs > 2_500) {
      throw new AssertionError("abort() exceeded bounded wait: " + elapsedMs + "ms");
    }
    if (countTempRecordDirs(replayDir) != 0) {
      throw new AssertionError("leaked .p18-record-* directory after DojoReplayCapture.abort()");
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void verifyDefensiveBoundaries() throws Exception {
    Path root = Files.createTempDirectory("p18-defensive-boundaries-");
    try {
      Path slowZstd = root.resolve("fake-zstd.sh");
      Files.writeString(slowZstd, "#!/bin/sh\nexec sleep 30\n", StandardCharsets.UTF_8);
      Files.setPosixFilePermissions(slowZstd, PosixFilePermissions.fromString("rwxr-xr-x"));
      verifyArchiveBoundaries(root, slowZstd);
      verifyGhostStoreBoundaries(root);
      verifyPracticeConsoleBoundaries(root);
      verifyDojoAbortCleanup(root, slowZstd);
      System.out.println("DEFENSIVE_BOUNDARIES_OK");
    } finally {
      deleteTree(root);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && "--defensive-boundaries".equals(args[0])) {
      verifyDefensiveBoundaries();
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
