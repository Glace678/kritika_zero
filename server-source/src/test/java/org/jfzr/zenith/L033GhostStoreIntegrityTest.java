/* 【模块职责】验证 L033 PracticeGhostStore 的 DLR1 深度校验、投影一致性核验、元数据防篡改绑定与并发容量事务边界。
 * 【上游入口与下游输出】直接调用 PracticeTimebox 生成合法磁带，并通过反射驱动 PracticeGhostStore 与 SQLite 落盘验证。
 * 【线程模型与不变量】所有测试在独立临时目录运行并在结束时清理，并发容量用例使用独立连接模拟多写者竞争。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅测试公开契约与防御边界；严禁放松断言以掩盖校验缺口。
 */
package org.jfzr.zenith;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import org.jfzr.pvp.arena.DuelTimeline;
import org.jfzr.pvp.arena.PracticeDlrTape;
import org.jfzr.pvp.arena.PracticeTimebox;

public final class L033GhostStoreIntegrityTest {
  private static final int APP_ID = 0x50314748;
  private static final int DUEL_FRAME_OFFSET = 32;
  private static final int LEFT_ACTOR_OFFSET = 48;

  private L033GhostStoreIntegrityTest() {}

  private static final class StoreHandle implements AutoCloseable {
    private static final Class<?> STORE_CLASS;
    private static final Constructor<?> CTOR;
    private static final Method SAVE;
    private static final Method LOAD;
    private static final Method CLOSE;
    private static final Field DB_FIELD;

    static {
      try {
        STORE_CLASS = Class.forName("org.jfzr.feature.dojo.PracticeGhostStore");
        CTOR = STORE_CLASS.getDeclaredConstructor(Path.class);
        CTOR.setAccessible(true);
        SAVE = STORE_CLASS.getDeclaredMethod("save", String.class, PracticeDlrTape.class);
        SAVE.setAccessible(true);
        LOAD = STORE_CLASS.getDeclaredMethod("load", String.class);
        LOAD.setAccessible(true);
        CLOSE = STORE_CLASS.getDeclaredMethod("close");
        CLOSE.setAccessible(true);
        DB_FIELD = STORE_CLASS.getDeclaredField("db");
        DB_FIELD.setAccessible(true);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }

    private final Object instance;

    StoreHandle(Path dir) throws Exception {
      try {
        this.instance = CTOR.newInstance(dir);
      } catch (InvocationTargetException e) {
        if (e.getCause() instanceof Exception cause) {
          throw cause;
        }
        throw e;
      }
    }

    String save(String name, PracticeDlrTape tape) throws SQLException {
      try {
        return (String) SAVE.invoke(instance, name, tape);
      } catch (InvocationTargetException e) {
        if (e.getCause() instanceof SQLException sql) {
          throw sql;
        }
        if (e.getCause() instanceof RuntimeException rt) {
          throw rt;
        }
        throw new IllegalStateException("unexpected save failure", e.getCause());
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("reflection invoke save failed", e);
      }
    }

    PracticeDlrTape load(String name) throws SQLException {
      try {
        return (PracticeDlrTape) LOAD.invoke(instance, name);
      } catch (InvocationTargetException e) {
        if (e.getCause() instanceof SQLException sql) {
          throw sql;
        }
        if (e.getCause() instanceof RuntimeException rt) {
          throw rt;
        }
        throw new IllegalStateException("unexpected load failure", e.getCause());
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("reflection invoke load failed", e);
      }
    }

    Connection db() throws IllegalAccessException {
      return (Connection) DB_FIELD.get(instance);
    }

    @Override
    public void close() throws Exception {
      try {
        CLOSE.invoke(instance);
      } catch (InvocationTargetException e) {
        if (e.getCause() instanceof Exception cause) {
          throw cause;
        }
        throw e;
      }
    }
  }

  private static String sha256(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static byte[] recomputeDlrCrc(byte[] dlr) {
    byte[] copy = dlr.clone();
    var crc = new CRC32();
    crc.update(copy, 0, 28);
    crc.update(copy, 32, copy.length - 32);
    ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(28, (int) crc.getValue());
    return copy;
  }

  private static byte[] patchInt(byte[] src, int offset, int value) {
    byte[] copy = src.clone();
    ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value);
    return recomputeDlrCrc(copy);
  }

  private static byte[] patchLong(byte[] src, int offset, long value) {
    byte[] copy = src.clone();
    ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putLong(offset, value);
    return recomputeDlrCrc(copy);
  }

  private static byte[] patchDouble(byte[] src, int offset, double value) {
    byte[] copy = src.clone();
    ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putDouble(offset, value);
    return recomputeDlrCrc(copy);
  }

  private static byte[] projectionFrame(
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

  private static void insertRawWithValidHashes(
      Connection db, String label, PracticeDlrTape tape) throws Exception {
    try (var ps =
        db.prepareStatement(
            "INSERT INTO p18_ghost_tapes"
                + "(label,first_tick,last_tick,dlr,projection,sha256,projection_sha256)"
                + " VALUES(?,?,?,?,?,?,?)")) {
      ps.setString(1, label);
      ps.setInt(2, tape.first());
      ps.setInt(3, tape.last());
      ps.setBytes(4, tape.dlr());
      ps.setBytes(5, tape.projection());
      ps.setString(6, sha256(tape.dlr()));
      ps.setString(7, sha256(tape.projection()));
      ps.executeUpdate();
    }
  }

  private static void assertRejectedBothEnds(
      StoreHandle store, String label, PracticeDlrTape malformed) throws Exception {
    boolean saveRejected = false;
    try {
      store.save(label, malformed);
    } catch (SQLException expected) {
      saveRejected = true;
    }
    if (!saveRejected) {
      throw new AssertionError("save() 必须拒收异常磁带: " + label);
    }
    insertRawWithValidHashes(store.db(), label, malformed);
    boolean loadRejected = false;
    try {
      store.load(label);
    } catch (SQLException expected) {
      loadRejected = true;
    }
    if (!loadRejected) {
      throw new AssertionError("load() 必须拒收异常磁带: " + label);
    }
  }

  private static void assertLoadRejected(StoreHandle store, String label, String reason) {
    try {
      store.load(label);
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("load() 必须拒收 (" + reason + "): " + label);
  }

  private static void verifyValidRoundTrips(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("valid"));
    var box = new PracticeTimebox();
    for (int i = 0; i < 45; i++) {
      int leftInput = i % 10 == 0 ? DuelTimeline.input(1, 0, DuelTimeline.SKILL, 0, 0) : DuelTimeline.input(1, 0, 0, 0, 0);
      int rightInput = DuelTimeline.input(-1, 0, 0, 0, 0);
      box.step(leftInput, rightInput);
    }
    PracticeDlrTape warmZero = box.save(45); // first=1, base=0, history=1, warm=0
    PracticeDlrTape warmPositive = box.save(15); // first=31, base=0, history=10, warm=21
    PracticeDlrTape single = box.save(1);

    try (var store = new StoreHandle(dir)) {
      for (var entry : List.of(
          new Object[] {"valid_warm0", warmZero},
          new Object[] {"valid_warmpos", warmPositive},
          new Object[] {"valid_single", single})) {
        String label = (String) entry[0];
        PracticeDlrTape expected = (PracticeDlrTape) entry[1];
        String returnedSha = store.save(label, expected);
        if (!returnedSha.equals(sha256(expected.dlr()))) {
          throw new AssertionError("save() 返回的 sha256 与 hash(dlr) 不一致: " + label);
        }
        PracticeDlrTape actual = store.load(label);
        if (actual.first() != expected.first()
            || actual.last() != expected.last()
            || !Arrays.equals(actual.dlr(), expected.dlr())
            || !Arrays.equals(actual.projection(), expected.projection())) {
          throw new AssertionError("合法磁带回环读写出现偏差: " + label);
        }
        int frames = expected.last() - expected.first() + 1;
        for (int f = 0; f < frames; f++) {
          if (!Arrays.equals(actual.at(f), expected.at(f))) {
            throw new AssertionError("合法磁带逐帧投影偏差: " + label + " frame=" + f);
          }
        }
      }
    }
  }

  private static void verifyProjectionForgeries(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("proj-forge"));
    var box = new PracticeTimebox();
    for (int i = 0; i < 6; i++) {
      box.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    PracticeDlrTape one = box.save(1); // first=6, last=6, history=6, base=0, warm=0
    PracticeDlrTape multi = box.save(5);

    try (var store = new StoreHandle(dir)) {
      // PG-1a: 超场地极限坐标
      byte[] extremeCoord = projectionFrame(12.5, 0.0, 0.65, 0.0, 10000, 10000);
      assertRejectedBothEnds(
          store, "pg1_extreme_x", new PracticeDlrTape(one.first(), one.last(), one.dlr(), extremeCoord));

      byte[] extremeNegZ = projectionFrame(-0.65, -9999.0, 0.65, 0.0, 10000, 10000);
      assertRejectedBothEnds(
          store, "pg1_extreme_z", new PracticeDlrTape(one.first(), one.last(), one.dlr(), extremeNegZ));

      // PG-1b: 超上限血量 (> 10000)
      byte[] overMaxHp = projectionFrame(-0.65, 0.0, 0.65, 0.0, 10001, 10000);
      assertRejectedBothEnds(
          store, "pg1_over_hp", new PracticeDlrTape(one.first(), one.last(), one.dlr(), overMaxHp));

      // PG-1c: 坐标和血量均在合法范围内，但与 DLR1 锚点脱钩 (warm == 0)
      byte[] decoupled = projectionFrame(11.5, 11.5, -11.5, -11.5, 10000, 10000);
      assertRejectedBothEnds(
          store, "pg1_decoupled", new PracticeDlrTape(one.first(), one.last(), one.dlr(), decoupled));

      // PG-1d: 投影帧间非法单帧掉血 (> 600)
      byte[] badDrop = multi.projection().clone();
      ByteBuffer.wrap(badDrop).order(ByteOrder.LITTLE_ENDIAN).putInt(PracticeDlrTape.TRACK_BYTES + 32, 5000);
      assertRejectedBothEnds(
          store, "pg1_hp_jump", new PracticeDlrTape(multi.first(), multi.last(), multi.dlr(), badDrop));
    }
  }

  private static void verifyDlrTimelineAndPayloadForgeries(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("dlr-forge"));
    var box = new PracticeTimebox();
    for (int i = 0; i < 45; i++) {
      box.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    PracticeDlrTape warmZero = box.save(5); // first=41, last=45, base=30, history=10, warm=1
    PracticeDlrTape baseZero = box.save(45); // first=1, last=45, base=0, history=1, warm=0

    try (var store = new StoreHandle(dir)) {
      // PG-2a: base + history + warm != firstTick (篡改 base = 30 导致 30+1+0 != 1)
      byte[] badTimelineSum = patchInt(baseZero.dlr(), 16, 30);
      assertRejectedBothEnds(
          store,
          "pg2_sum_mismatch",
          new PracticeDlrTape(baseZero.first(), baseZero.last(), badTimelineSum, baseZero.projection()));

      // PG-2b: base % 30 != 0 (将 base=30, warm=1 改为 base=31, warm=0 维持和相等但破坏 30 对齐)
      byte[] badBaseMod = warmZero.dlr().clone();
      var bbMod = ByteBuffer.wrap(badBaseMod).order(ByteOrder.LITTLE_ENDIAN);
      int curWarm = bbMod.getInt(24);
      int curBase = bbMod.getInt(16);
      // 仅改 base 为非 30 倍数并同步截掉 warm 保持长度一致
      if (curWarm >= 1 && curBase >= 30) {
        byte[] trimmed = Arrays.copyOf(badBaseMod, badBaseMod.length - 20);
        var tb = ByteBuffer.wrap(trimmed).order(ByteOrder.LITTLE_ENDIAN);
        tb.putInt(4, trimmed.length);
        tb.putInt(16, curBase + 1);
        tb.putInt(24, curWarm - 1);
        trimmed = recomputeDlrCrc(trimmed);
        assertRejectedBothEnds(
            store,
            "pg2_base_mod30",
            new PracticeDlrTape(warmZero.first(), warmZero.last(), trimmed, warmZero.projection()));
      }

      // PG-2c: warm >= 30
      byte[] bigWarm = Arrays.copyOf(baseZero.dlr(), baseZero.dlr().length + 30 * 20);
      var wb = ByteBuffer.wrap(bigWarm).order(ByteOrder.LITTLE_ENDIAN);
      wb.putInt(4, bigWarm.length);
      wb.putInt(8, baseZero.last() + 30);
      wb.putInt(24, 30);
      bigWarm = recomputeDlrCrc(bigWarm);
      assertRejectedBothEnds(
          store,
          "pg2_warm_ge30",
          new PracticeDlrTape(baseZero.first() + 30, baseZero.last() + 30, bigWarm, baseZero.projection()));

      // PG-2d: lastTick > 86400 * 60
      int overDayLast = 86400 * 60 + 1;
      int overDayFirst = overDayLast - 44;
      byte[] overDayDlr = baseZero.dlr().clone();
      ByteBuffer.wrap(overDayDlr).order(ByteOrder.LITTLE_ENDIAN).putInt(8, overDayLast);
      overDayDlr = recomputeDlrCrc(overDayDlr);
      assertRejectedBothEnds(
          store,
          "pg2_over_day",
          new PracticeDlrTape(overDayFirst, overDayLast, overDayDlr, baseZero.projection()));

      // PG-3a: 畸形内嵌 DuelFrame 魔数
      byte[] badFrameMagic = patchInt(baseZero.dlr(), DUEL_FRAME_OFFSET, 0x0badf00d);
      assertRejectedBothEnds(
          store,
          "pg3_bad_magic",
          new PracticeDlrTape(baseZero.first(), baseZero.last(), badFrameMagic, baseZero.projection()));

      // PG-3b: 负 tick
      byte[] negFrameTick = patchLong(baseZero.dlr(), DUEL_FRAME_OFFSET + 4, -1L);
      assertRejectedBothEnds(
          store,
          "pg3_neg_tick",
          new PracticeDlrTape(baseZero.first(), baseZero.last(), negFrameTick, baseZero.projection()));

      // PG-3c: 内嵌 DuelFrame 左席坐标超界
      byte[] badFrameCoord =
          patchDouble(baseZero.dlr(), DUEL_FRAME_OFFSET + LEFT_ACTOR_OFFSET + 8, 99.0);
      assertRejectedBothEnds(
          store,
          "pg3_bad_coord",
          new PracticeDlrTape(baseZero.first(), baseZero.last(), badFrameCoord, baseZero.projection()));

      // PG-3d: 内嵌 DuelFrame 左席 HP 超上限
      byte[] badFrameHp =
          patchInt(baseZero.dlr(), DUEL_FRAME_OFFSET + LEFT_ACTOR_OFFSET + 56, 10001);
      assertRejectedBothEnds(
          store,
          "pg3_bad_hp",
          new PracticeDlrTape(baseZero.first(), baseZero.last(), badFrameHp, baseZero.projection()));

      // PG-3e: 20 字节输入记录负耗时
      int firstInputOffset = DUEL_FRAME_OFFSET + DuelTimeline.BYTES;
      byte[] negElapsed = patchLong(baseZero.dlr(), firstInputOffset + 12, -5L);
      assertRejectedBothEnds(
          store,
          "pg3_neg_elapsed",
          new PracticeDlrTape(baseZero.first(), baseZero.last(), negElapsed, baseZero.projection()));
    }
  }

  private static void verifyMetadataTamperingAndLegacyCompat(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("meta-tamper"));
    var box = new PracticeTimebox();
    for (int i = 0; i < 8; i++) {
      box.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    PracticeDlrTape tape = box.save(8);

    try (var store = new StoreHandle(dir)) {
      store.save("alice", tape);
      if (store.load("alice") == null) {
        throw new AssertionError("正常读取 alice 失败");
      }
      // PG-4a: 离线改写 p18_ghost_tapes.label 调包为 bob
      try (var s = store.db().createStatement()) {
        s.executeUpdate("UPDATE p18_ghost_tapes SET label='bob' WHERE label='alice'");
      }
      assertLoadRejected(store, "bob", "仅篡改主表 label 必须拦截");

      // PG-4b: 攻击者同时改写 p18_ghost_meta.label 为 bob（摘要仍绑定 alice）
      try (var s = store.db().createStatement()) {
        s.executeUpdate("UPDATE p18_ghost_meta SET label='bob' WHERE label='alice'");
      }
      assertLoadRejected(store, "bob", "同步篡改辅助表 label 仍须被摘要绑定拦截");

      // PG-4c: 绕过 save() 直接插入合法行但不写 p18_ghost_meta
      insertRawWithValidHashes(store.db(), "injected_raw", tape);
      assertLoadRejected(store, "injected_raw", "缺少元数据摘要绑定的直插行必须拦截");
    }

    // 旧库无损兼容校验（无 p18_ghost_meta 表）
    Path legacyDir = Files.createDirectory(root.resolve("legacy-db"));
    Path legacyFile = legacyDir.resolve("p18_practice_ghosts.sqlite");
    try (Connection conn =
        DriverManager.getConnection("jdbc:sqlite:" + legacyFile.toAbsolutePath().toUri().toASCIIString());
        var s = conn.createStatement()) {
      s.execute("PRAGMA application_id=" + APP_ID);
      s.execute("PRAGMA user_version=1");
      s.execute(
          "CREATE TABLE p18_ghost_tapes(label TEXT PRIMARY KEY,first_tick INTEGER NOT"
              + " NULL,last_tick INTEGER NOT NULL,dlr BLOB NOT NULL,projection BLOB NOT"
              + " NULL,sha256 TEXT NOT NULL,projection_sha256 TEXT NOT NULL,created_utc TEXT NOT"
              + " NULL DEFAULT CURRENT_TIMESTAMP)");
      insertRawWithValidHashes(conn, "legacy_ok", tape);
    }
    try (var legacyStore = new StoreHandle(legacyDir)) {
      try (var s = legacyStore.db().createStatement();
          var r = s.executeQuery("PRAGMA user_version")) {
        int upgradedVersion = r.next() ? r.getInt(1) : -1;
        if (upgradedVersion != 2) {
          throw new AssertionError("旧库打开时应自动升级至 user_version=2，实际为: " + upgradedVersion);
        }
      }
      PracticeDlrTape loaded = legacyStore.load("legacy_ok");
      if (!Arrays.equals(loaded.dlr(), tape.dlr())) {
        throw new AssertionError("旧库合法记录应无损读取");
      }
      // 写入新记录后保留旧记录可读，同时防篡改生效
      legacyStore.save("after_upgrade", tape);
      legacyStore.load("legacy_ok");
      legacyStore.load("after_upgrade");
      try (var s = legacyStore.db().createStatement()) {
        s.executeUpdate("UPDATE p18_ghost_tapes SET label='stolen_legacy' WHERE label='legacy_ok'");
      }
      assertLoadRejected(legacyStore, "stolen_legacy", "升级后旧记录篡改 label 必须拦截");
    }
  }

  private static void verifyResidualSchemaAndPhysicsGuards(Path root) throws Exception {
    // PG-R1: DROP TABLE p18_ghost_meta 后改写 label，当前连接与重开连接均须拒收
    Path r1Dir = Files.createDirectory(root.resolve("pg-r1-drop-meta"));
    var box = new PracticeTimebox();
    for (int i = 0; i < 45; i++) {
      int leftInput = i % 10 == 0
          ? DuelTimeline.input(1, 0, DuelTimeline.SKILL, 0, 0)
          : DuelTimeline.input(1, 0, 0, 0, 0);
      box.step(leftInput, DuelTimeline.input(-1, 0, 0, 0, 0));
    }
    PracticeDlrTape multi = box.save(8);
    try (var store = new StoreHandle(r1Dir)) {
      try (var s = store.db().createStatement();
          var r = s.executeQuery("PRAGMA user_version")) {
        int createdVersion = r.next() ? r.getInt(1) : -1;
        if (createdVersion != 2) {
          throw new AssertionError("新建库应初始化 user_version=2，实际为: " + createdVersion);
        }
      }
      store.save("orig", multi);
      try (var s = store.db().createStatement()) {
        s.execute("DROP TABLE p18_ghost_meta");
        s.executeUpdate("UPDATE p18_ghost_tapes SET label='forged' WHERE label='orig'");
      }
      assertLoadRejected(store, "forged", "PG-R1: 删除 p18_ghost_meta 后 load() 必须拒收");
      boolean saveRejected = false;
      try {
        store.save("after_drop", multi);
      } catch (SQLException expected) {
        saveRejected = true;
      }
      if (!saveRejected) {
        throw new AssertionError("PG-R1: 删除 p18_ghost_meta 后 save() 必须拒收");
      }
    }
    boolean reopenRejected = false;
    try (var ignored = new StoreHandle(r1Dir)) {
      // expected failure
    } catch (SQLException expected) {
      reopenRejected = true;
    }
    if (!reopenRejected) {
      throw new AssertionError("PG-R1: 缺失 p18_ghost_meta 的 v2 库重开必须拒收");
    }

    // PG-R2 / PG-R3 / PG-R4 与合法 BURST 往返
    Path r234Dir = Files.createDirectory(root.resolve("pg-r234"));
    PracticeDlrTape warmSmall = box.save(5); // first=41, last=45, base=30, history=10, warm=1
    try (var store = new StoreHandle(r234Dir)) {
      // PG-R2: 多帧投影 i>=1 帧间 24m/tick 跨场瞬移
      byte[] teleportProj = multi.projection().clone();
      ByteBuffer tpBuf = ByteBuffer.wrap(teleportProj).order(ByteOrder.LITTLE_ENDIAN);
      tpBuf.putDouble(PracticeDlrTape.TRACK_BYTES, 12.0);
      tpBuf.putDouble(PracticeDlrTape.TRACK_BYTES * 2, -12.0);
      assertRejectedBothEnds(
          store,
          "pgr2_teleport",
          new PracticeDlrTape(multi.first(), multi.last(), multi.dlr(), teleportProj));

      // PG-R3: warm > 0 首帧脱锚瞬移
      byte[] warmDecoupled = warmSmall.projection().clone();
      ByteBuffer wdBuf = ByteBuffer.wrap(warmDecoupled).order(ByteOrder.LITTLE_ENDIAN);
      wdBuf.putDouble(0, 11.5);
      wdBuf.putDouble(16, -11.5);
      assertRejectedBothEnds(
          store,
          "pgr3_warm_decoupled",
          new PracticeDlrTape(warmSmall.first(), warmSmall.last(), warmSmall.dlr(), warmDecoupled));

      // PG-R4: dlr 输入字位域非法 (0xFFFFFFFF)
      int history = ByteBuffer.wrap(multi.dlr()).order(ByteOrder.LITTLE_ENDIAN).getInt(20);
      int firstInputOffset = DUEL_FRAME_OFFSET + history * DuelTimeline.BYTES;
      byte[] badWordDlr = patchInt(multi.dlr(), firstInputOffset, 0xFFFFFFFF);
      assertRejectedBothEnds(
          store,
          "pgr4_bad_word",
          new PracticeDlrTape(multi.first(), multi.last(), badWordDlr, multi.projection()));

      // 合法 BURST 脱身复位帧往返（覆盖 i>=1 与 warm>0）
      PracticeDlrTape burstTape = captureBurstEscapeTape();
      store.save("valid_burst", burstTape);
      PracticeDlrTape loadedBurst = store.load("valid_burst");
      if (!Arrays.equals(loadedBurst.dlr(), burstTape.dlr())
          || !Arrays.equals(loadedBurst.projection(), burstTape.projection())) {
        throw new AssertionError("合法 BURST 脱身磁带回环读写失败");
      }
    }
  }

  private static PracticeDlrTape captureBurstEscapeTape() {
    var box = new PracticeTimebox();
    boolean escaped = false;
    for (int i = 0; i < 120; i++) {
      int leftInput = DuelTimeline.input(1, 0, DuelTimeline.SKILL, 0, 0);
      int rightInput = DuelTimeline.input(-1, 0, DuelTimeline.BURST, 0, 0);
      box.step(leftInput, rightInput);
      if (i >= 40) {
        PracticeDlrTape probe = box.save(2);
        double[] prev = probe.at(0);
        double[] cur = probe.at(1);
        if (Math.abs(cur[0] - prev[0]) > 1.0 && cur[0] == -2.0 && cur[2] == 2.0) {
          escaped = true;
          break;
        }
      }
    }
    if (!escaped) {
      throw new AssertionError("未能构造触发 BURST 脱身复位的合法演练磁带");
    }
    return box.save(12);
  }

  private static void verifyConcurrentCapacityLimit(Path root) throws Exception {
    Path dir = Files.createDirectory(root.resolve("concurrent-cap"));
    var box = new PracticeTimebox();
    for (int i = 0; i < 4; i++) {
      box.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    PracticeDlrTape tape = box.save(4);

    try (var seedStore = new StoreHandle(dir)) {
      for (int i = 0; i < 88; i++) {
        seedStore.save("seed_" + i, tape);
      }
    }

    int workers = 16;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    CountDownLatch ready = new CountDownLatch(workers);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < workers; i++) {
        final String name = "race_" + i;
        futures.add(
            pool.submit(
                () -> {
                  try (var workerStore = new StoreHandle(dir)) {
                    ready.countDown();
                    if (!go.await(5, TimeUnit.SECONDS)) {
                      throw new AssertionError("并发起跑超时");
                    }
                    workerStore.save(name, tape);
                    succeeded.incrementAndGet();
                  } catch (SQLException expected) {
                    if (expected.getMessage() != null
                        && expected.getMessage().contains("local gallery is full")) {
                      rejected.incrementAndGet();
                    } else {
                      throw new RuntimeException("并发写入出现非容量上限 SQL 异常", expected);
                    }
                  } catch (Exception e) {
                    throw new RuntimeException(e);
                  }
                }));
      }
      if (!ready.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("并发线程准备超时");
      }
      go.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    try (var verifyStore = new StoreHandle(dir);
        var s = verifyStore.db().createStatement();
        var r1 = s.executeQuery("SELECT count(*) FROM p18_ghost_tapes")) {
      int totalTapes = r1.next() ? r1.getInt(1) : -1;
      int totalMeta;
      try (var r2 = s.executeQuery("SELECT count(*) FROM p18_ghost_meta")) {
        totalMeta = r2.next() ? r2.getInt(1) : -1;
      }
      if (totalTapes != 96 || totalMeta != 96 || succeeded.get() != 8 || rejected.get() != 8) {
        throw new AssertionError(
            String.format(
                "并发容量事务校验失败: tapes=%d meta=%d ok=%d rejected=%d",
                totalTapes, totalMeta, succeeded.get(), rejected.get()));
      }
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l033-ghost-integrity-");
    try {
      verifyValidRoundTrips(root);
      verifyProjectionForgeries(root);
      verifyDlrTimelineAndPayloadForgeries(root);
      verifyMetadataTamperingAndLegacyCompat(root);
      verifyResidualSchemaAndPhysicsGuards(root);
      verifyConcurrentCapacityLimit(root);
      System.out.println("L033_GHOST_STORE_INTEGRITY_OK");
    } finally {
      deleteTree(root);
    }
  }
}
