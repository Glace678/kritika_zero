/* 【模块职责】验证 L010ConnectionTimeService 防变速齿轮、高频发包、重连续计、墙钟跳变与 06:00 CST 日切。
 * 【上游入口与下游输出】直接调用 org.jfzr.expansion.l010.L010ConnectionTimeService 与临时 SQLite 库校验落盘结果。
 * 【线程模型与不变量】使用可控虚拟单调时钟与虚拟墙钟单线程确定性复现全部场景，测试结束清理临时目录。
 * 【安全修改指南】保留五项核心验收用例与单日 86400 秒封顶检查，不以放宽断言掩盖计费偏差。
 */

package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.expansion.l010.L010ConnectionTimeService;
import org.jfzr.expansion.l010.L010ConnectionTimeService.SaveResult;
import org.jfzr.protocol.Packet;

public final class L010ConnectionTimeAntiCheatTest {
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final long NANOS_PER_MILLI = 1_000_000L;
  private static final Instant MIDDAY_CST = Instant.parse("2026-12-23T04:00:00Z"); // 12:00 CST

  private L010ConnectionTimeAntiCheatTest() {}

  private static final class MutableNanoClock {
    private long nanos = 1_000_000_000_000L;

    long get() {
      return nanos;
    }

    void advanceSeconds(long seconds) {
      nanos += seconds * NANOS_PER_SECOND;
    }

    void advanceMillis(long millis) {
      nanos += millis * NANOS_PER_MILLI;
    }
  }

  private static final class MutableWallClock extends Clock {
    private Instant current;

    MutableWallClock(Instant initial) {
      this.current = initial;
    }

    void set(Instant next) {
      this.current = next;
    }

    void advanceSeconds(long seconds) {
      this.current = this.current.plusSeconds(seconds);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current;
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l010-connection-time-");
    try (Database database = new Database(tempDir.resolve("l010.db").toString())) {
      verifySpeedhack10xClamped(database);
      verifyHighFrequency50HzNoDrift(database);
      verifyDisconnectReconnectOfflineZero(database);
      verifyWallClockJumpInvariant(database);
      verifyCst0600DayRollover(database);
      verifyDailyCap86400AndNoReply(database);
      System.out.println("L010ConnectionTimeAntiCheatTest: ALL 6 SCENARIOS PASSED");
    } finally {
      deleteDirectory(tempDir);
    }
  }

  private static void verifySpeedhack10xClamped(Database database) {
    MutableNanoClock nanoClock = new MutableNanoClock();
    MutableWallClock wallClock = new MutableWallClock(MIDDAY_CST);
    L010ConnectionTimeService service =
        new L010ConnectionTimeService(database, nanoClock::get, wallClock);
    int characterId = 1001;

    service.onSessionLogin(characterId);
    long totalAccepted = 0L;
    for (int step = 0; step < 60; step++) {
      nanoClock.advanceSeconds(1);
      wallClock.advanceSeconds(1);
      SaveResult result = service.handleConnectionTimeSave(characterId, deltaPacket(10));
      assertTrue(result.noReply(), "0x28CC must preserve no-reply disposition=0");
      totalAccepted += result.acceptedSeconds();
    }

    assertEquals(60L, totalAccepted, "10x speedhack accepted sum over 60 real seconds");
    assertEquals(60L, service.queryDailyOnlineSeconds(characterId), "10x speedhack persisted daily");
    assertEquals(60L, service.queryTotalOnlineSeconds(characterId), "10x speedhack persisted total");
  }

  private static void verifyHighFrequency50HzNoDrift(Database database) {
    MutableNanoClock nanoClock = new MutableNanoClock();
    MutableWallClock wallClock = new MutableWallClock(MIDDAY_CST);
    L010ConnectionTimeService service =
        new L010ConnectionTimeService(database, nanoClock::get, wallClock);
    int characterId = 1002;

    service.onSessionLogin(characterId);
    long totalAccepted = 0L;
    for (int step = 0; step < 500; step++) {
      nanoClock.advanceMillis(20);
      if ((step + 1) % 50 == 0) {
        wallClock.advanceSeconds(1);
      }
      SaveResult result = service.handleConnectionTimeSave(characterId, deltaPacket(1));
      totalAccepted += result.acceptedSeconds();
    }

    assertEquals(10L, totalAccepted, "50Hz burst for 10s accepted seconds");
    assertEquals(10L, service.queryDailyOnlineSeconds(characterId), "50Hz burst persisted daily");
    assertEquals(10L, service.queryTotalOnlineSeconds(characterId), "50Hz burst persisted total");
  }

  private static void verifyDisconnectReconnectOfflineZero(Database database) {
    MutableNanoClock nanoClock = new MutableNanoClock();
    MutableWallClock wallClock = new MutableWallClock(MIDDAY_CST);
    L010ConnectionTimeService service =
        new L010ConnectionTimeService(database, nanoClock::get, wallClock);
    int characterId = 1003;

    for (int sessionIndex = 0; sessionIndex < 3; sessionIndex++) {
      service.onSessionLogin(characterId);
      nanoClock.advanceSeconds(30);
      wallClock.advanceSeconds(30);
      service.handleConnectionTimeSave(characterId, emptyPacket());
      nanoClock.advanceSeconds(15);
      wallClock.advanceSeconds(15);
      service.onSessionDisconnect(characterId);

      // Simulate 2 hours offline between sessions (7200s)
      nanoClock.advanceSeconds(7_200);
      wallClock.advanceSeconds(7_200);
    }

    assertEquals(135L, service.queryDailyOnlineSeconds(characterId), "3 sessions * 45s daily");
    assertEquals(135L, service.queryTotalOnlineSeconds(characterId), "3 sessions * 45s total");
  }

  private static void verifyWallClockJumpInvariant(Database database) {
    MutableNanoClock nanoClock = new MutableNanoClock();
    MutableWallClock wallClock = new MutableWallClock(MIDDAY_CST);
    L010ConnectionTimeService service =
        new L010ConnectionTimeService(database, nanoClock::get, wallClock);
    int characterId = 1004;

    service.onSessionLogin(characterId);
    nanoClock.advanceSeconds(25);
    wallClock.set(MIDDAY_CST.minusSeconds(3 * 3_600L)); // Jump wall clock backward 3h
    SaveResult afterBackward = service.handleConnectionTimeSave(characterId, emptyPacket());
    assertEquals(25L, afterBackward.acceptedSeconds(), "accepted seconds invariant to -3h jump");

    nanoClock.advanceSeconds(35);
    wallClock.set(MIDDAY_CST.plusSeconds(3 * 3_600L)); // Jump wall clock forward 3h
    SaveResult afterForward = service.handleConnectionTimeSave(characterId, emptyPacket());
    assertEquals(35L, afterForward.acceptedSeconds(), "accepted seconds invariant to +3h jump");
    assertEquals(60L, service.queryDailyOnlineSeconds(characterId), "persisted daily after +/-3h");
  }

  private static void verifyCst0600DayRollover(Database database) {
    // 2026-12-23 21:59:00Z == 2026-12-24 05:59:00 CST (business day 2026-12-23)
    Instant beforeCutoff = Instant.parse("2026-12-23T21:59:00Z");
    // 2026-12-23 22:00:00Z == 2026-12-24 06:00:00 CST (business day 2026-12-24)
    Instant atCutoff = Instant.parse("2026-12-23T22:00:00Z");

    MutableNanoClock nanoClock = new MutableNanoClock();
    MutableWallClock wallClock = new MutableWallClock(beforeCutoff);
    L010ConnectionTimeService service =
        new L010ConnectionTimeService(database, nanoClock::get, wallClock);
    int characterId = 1005;

    service.onSessionLogin(characterId);
    nanoClock.advanceSeconds(40);
    wallClock.advanceSeconds(40);
    SaveResult dayOne = service.handleConnectionTimeSave(characterId, emptyPacket());
    assertEquals(LocalDate.of(2026, 12, 23), dayOne.businessDayCst(), "day 1 business day");
    assertEquals(40L, service.queryDailyOnlineSeconds(characterId), "day 1 daily seconds");

    // Cross 06:00 CST boundary
    nanoClock.advanceSeconds(20);
    wallClock.set(atCutoff);
    assertEquals(0L, service.queryDailyOnlineSeconds(characterId), "day 2 daily resets to 0");

    // Accumulate 15s on day 2
    nanoClock.advanceSeconds(15);
    wallClock.set(atCutoff.plusSeconds(15));
    SaveResult dayTwo = service.handleConnectionTimeSave(characterId, emptyPacket());
    assertEquals(LocalDate.of(2026, 12, 24), dayTwo.businessDayCst(), "day 2 business day");
    assertEquals(15L, dayTwo.dailySeconds(), "day 2 daily accumulates from 0");
    assertEquals(55L, dayTwo.totalSeconds(), "total seconds continues across day boundary");
    assertEquals(15L, service.queryDailyOnlineSeconds(characterId), "queried day 2 daily");
    assertEquals(55L, service.queryTotalOnlineSeconds(characterId), "queried total across days");
  }

  private static void verifyDailyCap86400AndNoReply(Database database) {
    MutableNanoClock nanoClock = new MutableNanoClock();
    MutableWallClock wallClock = new MutableWallClock(MIDDAY_CST);
    L010ConnectionTimeService service =
        new L010ConnectionTimeService(database, nanoClock::get, wallClock);
    int characterId = 1006;

    service.onSessionLogin(characterId);
    nanoClock.advanceSeconds(90_000);
    SaveResult capped = service.handleConnectionTimeSave(characterId, emptyPacket());
    assertTrue(capped.noReply(), "capped save must keep no-reply semantics");
    assertEquals(86_400L, capped.dailySeconds(), "daily seconds capped at 86400");
    assertEquals(86_400L, service.queryDailyOnlineSeconds(characterId), "persisted daily cap");
  }

  private static Packet emptyPacket() {
    return new Packet(L010ConnectionTimeService.OP_REQUEST_CONNECTION_TIME_SAVE, new byte[0]);
  }

  private static Packet deltaPacket(int seconds) {
    byte[] body = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(seconds).array();
    return new Packet(L010ConnectionTimeService.OP_REQUEST_CONNECTION_TIME_SAVE, body);
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteDirectory(Path root) throws Exception {
    try (var paths = Files.walk(root)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
