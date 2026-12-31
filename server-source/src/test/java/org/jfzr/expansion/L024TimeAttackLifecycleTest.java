/* 【模块职责】端到端验证 L024 特殊竞速 0x2EB7/0x2B70 逐字节编解码、登录快照、定时过期与 5 级轮转。
 * 【上游入口与下游输出】独立 main 入口驱动 org.jfzr.expansion.l024 全链路与 RoleDynamicNativeCodec 往返断言。
 * 【线程模型与不变量】使用确定性可变时钟与临时 SQLite 目录；结束时优雅关闭后台调度器并校验零线程泄漏。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.expansion.L024TimeAttackLifecycleTest 校验全部场景。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.expansion.l024.L024RoleMissionSnapshotBuilder;
import org.jfzr.expansion.l024.L024RoleMissionSnapshotBuilder.MissionSnapshot;
import org.jfzr.expansion.l024.L024SpecialTimeAttackCodec;
import org.jfzr.expansion.l024.L024SpecialTimeAttackCodec.ChangeEvent;
import org.jfzr.expansion.l024.L024SpecialTimeAttackCodec.RewardResult;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore_PR1065;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore_PR1065.MissionRecord;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore_PR1065.Status;
import org.jfzr.expansion.l024.L024TimeAttackExpiryScheduler;
import org.jfzr.expansion.l024.L024TimeAttackExpiryScheduler.SweepSummary;
import org.jfzr.expansion.l024.L024TimeAttackExpiryScheduler.TransitionOutcome;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Condition;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Mission;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/** Comprehensive lifecycle verification for the isolated L024 special time attack package. */
public final class L024TimeAttackLifecycleTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static int assertions;

  private L024TimeAttackLifecycleTest() {}

  private static final class MutableClock extends Clock {
    private final AtomicLong millis;

    MutableClock(long initialMillis) {
      this.millis = new AtomicLong(initialMillis);
    }

    void advanceMillis(long delta) {
      millis.addAndGet(delta);
    }

    void setMillis(long epochMillis) {
      millis.set(epochMillis);
    }

    @Override
    public ZoneId getZone() {
      return CST;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis.get());
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L024TimeAttackLifecycleTest failed: " + label);
    }
  }

  private static long cstMillis(int year, int month, int day, int hour, int minute, int second) {
    return ZonedDateTime.of(year, month, day, hour, minute, second, 0, CST)
        .toInstant()
        .toEpochMilli();
  }

  private static Rule makeRule(
      String id, int tier, int hours, int spentFatigue, int minLv, int maxLv, List<String> next) {
    Condition cond =
        new Condition(Mission.FATIGUE, List.of(), List.of(), spentFatigue, hours, tier, minLv, maxLv);
    return new Rule(
        id, id + "_Name", id + "_Desc", "GROUP_A", next, cond, List.of(), List.of(new Award("Gold", 1)));
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "wstring NUL terminated");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void verifyWireCodecByteForByte() {
    Packet rewardPacket = L024SpecialTimeAttackCodec.encodeRewardResult(0);
    check(rewardPacket.opcode() == 0x2B70, "0x2B70 opcode exact");
    check(rewardPacket.bodyLength() == 4, "0x2B70 body is 4 bytes (i32)");
    RewardResult decodedReward = L024SpecialTimeAttackCodec.decodeRewardResult(rewardPacket);
    check(decodedReward.result() == 0, "0x2B70 Result=0 round-trip");

    Packet failReward = L024SpecialTimeAttackCodec.encodeRewardResult(1);
    check(L024SpecialTimeAttackCodec.decodeRewardResult(failReward).result() == 1, "0x2B70 Result=1");

    long endMs = cstMillis(2026, 12, 30, 14, 30, 0);
    long completedMs = cstMillis(2026, 12, 30, 13, 45, 12);
    long endMicros = L024SpecialTimeAttackCodec.toAppleDateTimeMicros(endMs);
    long completedMicros = L024SpecialTimeAttackCodec.toAppleDateTimeMicros(completedMs);
    check(
        L024SpecialTimeAttackCodec.fromAppleDateTimeMicros(endMicros) == endMs,
        "Apple::DateTime micros round-trip exact");
    check(L024SpecialTimeAttackCodec.toAppleDateTimeMicros(0L) == 0L, "unset time encodes as 0L");

    long largeU32Fatigue = 0x8000_002AL;
    ChangeEvent event =
        new ChangeEvent(
            "TA_TIER_1",
            L024SpecialTimeAttackCodec.CHANGE_COMPLETE,
            largeU32Fatigue,
            true,
            false,
            endMicros,
            completedMicros);
    Packet changePacket = L024SpecialTimeAttackCodec.encodeOnChange(event);
    check(changePacket.opcode() == 0x2EB7, "0x2EB7 opcode exact");

    // Manual byte-by-byte verification against p12_s2c_catalog.tsv:610
    PacketReader reader = new PacketReader(changePacket.body());
    check("TA_TIER_1".equals(readWideString(reader)), "raw wire field 1: TimeAttackId|wstring");
    check(
        (int) reader.u32() == L024SpecialTimeAttackCodec.CHANGE_COMPLETE,
        "raw wire field 2: ChangeType|i32");
    check(reader.u32() == largeU32Fatigue, "raw wire field 3: SpentFatigue|u32");
    check(reader.u8() == 1, "raw wire field 4: IsComplete|bool");
    check(reader.u8() == 0, "raw wire field 5: IsReward|bool");
    check(reader.u16() == 21771, "raw wire field 6 tag: EndTime=21771");
    check(reader.u16() == 30425, "raw wire field 6 type: Apple::DateTime=30425");
    check(reader.u64() == endMicros, "raw wire field 6 value: EndTime micros");
    check(reader.u16() == 46619, "raw wire field 7 tag: CompletedTime=46619");
    check(reader.u16() == 30425, "raw wire field 7 type: Apple::DateTime=30425");
    check(reader.u64() == completedMicros, "raw wire field 7 value: CompletedTime micros");
    check(reader.remaining() == 0, "0x2EB7 has zero trailing unread bytes");

    ChangeEvent decodedEvent = L024SpecialTimeAttackCodec.decodeOnChange(changePacket);
    check(event.equals(decodedEvent), "0x2EB7 typed round-trip matches all 7 fields");
  }

  @SuppressWarnings("unchecked")
  private static void verifyLoginSnapshotAndRoleDynamicCodec() {
    L024SpecialTimeAttackStore_PR1065 store = L024SpecialTimeAttackStore_PR1065.inMemory();
    long nowMs = cstMillis(2026, 12, 30, 10, 0, 0);
    long endMs = nowMs + TimeUnit.HOURS.toMillis(2);
    long completedMs = nowMs + TimeUnit.MINUTES.toMillis(25);

    MissionSnapshot emptySnap = L024RoleMissionSnapshotBuilder.buildSnapshot(store, 1001, nowMs);
    check(emptySnap.equals(MissionSnapshot.empty()), "missing record builds empty 6-field snapshot");

    MissionRecord persisted =
        new MissionRecord(
            1001,
            "2026-12-30",
            "TA_STAGE_02",
            42,
            true,
            false,
            Status.COMPLETED,
            nowMs,
            endMs,
            completedMs,
            2,
            List.of("TA_STAGE_01", "TA_STAGE_02"));
    store.save(persisted);

    Map<String, Object> dynamicInfo = RoleProtocolDefaults.dynamic();
    MissionSnapshot applied =
        L024RoleMissionSnapshotBuilder.applyToDynamicInfo(dynamicInfo, store, 1001, nowMs);
    check("TA_STAGE_02".equals(applied.timeAttackId()), "snapshot TimeAttackId matches store");
    check(applied.spentFatigue() == 42, "snapshot SpentFatigue matches store");
    check(applied.isComplete() && !applied.isReward(), "snapshot completion/reward flags match");

    Map<String, Object> root = new LinkedHashMap<>();
    root.put("AccountId", "acc_l024");
    root.put("PlayerId", "HeroL024");
    root.put("DynamicInfo", dynamicInfo);

    byte[] encodedRole = RoleDynamicNativeCodec.encode(root);
    NativeWireCodec.Decoded decodedRole = RoleDynamicNativeCodec.decode(encodedRole);
    Map<String, Object> decodedDynamic = (Map<String, Object>) decodedRole.values().get("DynamicInfo");
    Map<String, Object> mission =
        (Map<String, Object>) decodedDynamic.get(L024RoleMissionSnapshotBuilder.MISSION_FIELD_KEY);

    check("TA_STAGE_02".equals(mission.get("TimeAttackId")), "wire SpecialTimeAttackMission.TimeAttackId");
    check(((Number) mission.get("SpentFatigue")).intValue() == 42, "wire SpentFatigue");
    check(((Number) mission.get("IsComplete")).longValue() == 1L, "wire IsComplete=1");
    check(((Number) mission.get("IsReward")).longValue() == 0L, "wire IsReward=0");
    check(
        ((Number) mission.get("EndTime")).longValue()
            == L024SpecialTimeAttackCodec.toAppleDateTimeMicros(endMs),
        "wire EndTime micros match");
    check(
        ((Number) mission.get("CompletedTime")).longValue()
            == L024SpecialTimeAttackCodec.toAppleDateTimeMicros(completedMs),
        "wire CompletedTime micros match");

    // Next business day after 06:00 CST must fall back to empty default snapshot
    long nextDayMs = cstMillis(2026, 12, 31, 6, 0, 1);
    MissionSnapshot nextDaySnap = L024RoleMissionSnapshotBuilder.buildSnapshot(store, 1001, nextDayMs);
    check(nextDaySnap.equals(MissionSnapshot.empty()), "stale business day snapshot falls back to empty");
  }

  private static void verifyProgressCompleteRewardAndRotation() {
    Map<String, Rule> rules = new LinkedHashMap<>();
    rules.put("TA_1", makeRule("TA_1", 1, 1, 20, 1, 70, List.of("TA_2")));
    rules.put("TA_2", makeRule("TA_2", 2, 2, 30, 1, 70, List.of()));

    L024SpecialTimeAttackStore_PR1065 store = L024SpecialTimeAttackStore_PR1065.inMemory();
    MutableClock clock = new MutableClock(cstMillis(2026, 12, 30, 10, 0, 0));
    List<Packet> pushed = new ArrayList<>();

    try (L024TimeAttackExpiryScheduler scheduler =
        new L024TimeAttackExpiryScheduler(
            store, rules, clock, (cid, pkt) -> pushed.add(pkt), cid -> 50, () -> Set.of(2001))) {
      scheduler.startMission(2001, "TA_1");
      check(pushed.size() == 1, "startMission pushes 1 0x2EB7");
      ChangeEvent startEvt = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(0));
      check(
          "TA_1".equals(startEvt.timeAttackId())
              && startEvt.changeType() == L024SpecialTimeAttackCodec.CHANGE_START,
          "start 0x2EB7 payload matches");

      scheduler.recordFatigueProgress(2001, 12);
      ChangeEvent progEvt = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(1));
      check(
          progEvt.spentFatigue() == 12L
              && !progEvt.complete()
              && progEvt.changeType() == L024SpecialTimeAttackCodec.CHANGE_PROGRESS,
          "partial progress pushes CHANGE_PROGRESS");

      clock.advanceMillis(60_000L);
      scheduler.recordFatigueProgress(2001, 10);
      ChangeEvent compEvt = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(2));
      check(
          compEvt.spentFatigue() == 22L
              && compEvt.complete()
              && compEvt.completedTimeMicros() > 0L
              && compEvt.changeType() == L024SpecialTimeAttackCodec.CHANGE_COMPLETE,
          "reaching fatigue threshold pushes CHANGE_COMPLETE");

      TransitionOutcome rewardOutcome = scheduler.markRewardClaimedAndRotate(2001);
      check(rewardOutcome.changed() && rewardOutcome.rotatedNext(), "reward rotates to TA_2");
      check("TA_2".equals(rewardOutcome.currentRecord().timeAttackId()), "active mission is now TA_2");
      check(pushed.size() == 5, "reward emits CHANGE_REWARD + CHANGE_START for successor");
      check(
          L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(3)).reward(),
          "first reward push has IsReward=true");
      check(
          "TA_2".equals(L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(4)).timeAttackId()),
          "second push starts TA_2");
    }
  }

  private static void verifyFiveTierChainCycleProtectionAndIdempotentExpire() {
    Map<String, Rule> rules = new LinkedHashMap<>();
    // Level-gated branch on TA_1: TA_2_LOCKED requires lv 65+, character is lv 50 -> picks TA_2
    rules.put("TA_1", makeRule("TA_1", 1, 1, 10, 1, 70, List.of("TA_2_LOCKED", "TA_2")));
    rules.put("TA_2_LOCKED", makeRule("TA_2_LOCKED", 2, 1, 10, 65, 70, List.of()));
    rules.put("TA_2", makeRule("TA_2", 2, 1, 10, 1, 70, List.of("TA_3")));
    rules.put("TA_3", makeRule("TA_3", 3, 1, 10, 1, 70, List.of("TA_4")));
    rules.put("TA_4", makeRule("TA_4", 4, 1, 10, 1, 70, List.of("TA_5")));
    rules.put("TA_5", makeRule("TA_5", 5, 1, 10, 1, 70, List.of("TA_6")));
    rules.put("TA_6", makeRule("TA_6", 6, 1, 10, 1, 70, List.of()));

    // Cyclic graph to verify visited-set anti-loop protection
    rules.put("CYC_1", makeRule("CYC_1", 1, 1, 10, 1, 70, List.of("CYC_2")));
    rules.put("CYC_2", makeRule("CYC_2", 2, 1, 10, 1, 70, List.of("CYC_1")));

    L024SpecialTimeAttackStore_PR1065 store = L024SpecialTimeAttackStore_PR1065.inMemory();
    MutableClock clock = new MutableClock(cstMillis(2026, 12, 30, 8, 0, 0));
    List<Packet> pushed = new ArrayList<>();

    try (L024TimeAttackExpiryScheduler scheduler =
        new L024TimeAttackExpiryScheduler(
            store, rules, clock, (cid, pkt) -> pushed.add(pkt), cid -> 50, () -> Set.of(3001, 3002))) {
      scheduler.startMission(3001, "TA_1");

      // Premature client 0xE2DB before EndTime must be ignored (server clock authoritative)
      int beforeCount = pushed.size();
      TransitionOutcome premature = scheduler.handleClientExpire(3001);
      check(!premature.changed() && pushed.size() == beforeCount, "premature 0xE2DB is no-op");

      // Advance 1 hour -> client 0xE2DB expires TA_1 and rotates to eligible TA_2 (skips TA_2_LOCKED)
      clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
      TransitionOutcome exp1 = scheduler.handleClientExpire(3001);
      check(exp1.expiredCurrent() && exp1.rotatedNext(), "0xE2DB expires TA_1 and rotates");
      check("TA_2".equals(exp1.currentRecord().timeAttackId()), "level-eligible TA_2 chosen");

      // Duplicate 0xE2DB replay immediately after rotation must be strictly idempotent
      int afterFirstExpire = pushed.size();
      TransitionOutcome dup = scheduler.handleClientExpire(3001);
      check(!dup.changed() && pushed.size() == afterFirstExpire, "duplicate 0xE2DB is idempotent");

      // Sweeps rotate TA_2 -> TA_3 -> TA_4 -> TA_5
      for (String expectedNext : List.of("TA_3", "TA_4", "TA_5")) {
        clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
        SweepSummary sum = scheduler.sweepExpiredOnlineCharacters();
        check(sum.expired() == 1 && sum.rotated() == 1, "sweep rotates to " + expectedNext);
        check(
            expectedNext.equals(store.find(3001).orElseThrow().timeAttackId()),
            "current mission is " + expectedNext);
      }

      // 5th tier expires and MUST stop (never enters TA_6)
      clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
      SweepSummary finalSweep = scheduler.sweepExpiredOnlineCharacters();
      check(finalSweep.expired() == 1 && finalSweep.rotated() == 0, "tier 5 stops without TA_6");
      MissionRecord exhausted = store.find(3001).orElseThrow();
      check(exhausted.status() == Status.EXPIRED && exhausted.timeAttackId().isEmpty(), "exhausted state");

      // Duplicate 0xE2DB on exhausted EXPIRED state is idempotent with zero pushes
      int countWhenExhausted = pushed.size();
      TransitionOutcome dupExhausted = scheduler.handleClientExpire(3001);
      check(
          !dupExhausted.changed() && pushed.size() == countWhenExhausted,
          "0xE2DB on exhausted EXPIRED is idempotent");

      // Cycle protection test on character 3002: CYC_1 -> CYC_2 -> stops (no CYC_1 loop)
      scheduler.startMission(3002, "CYC_1");
      clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
      scheduler.handleClientExpire(3002);
      check("CYC_2".equals(store.find(3002).orElseThrow().timeAttackId()), "CYC_1 rotates to CYC_2");
      clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
      TransitionOutcome cycStop = scheduler.handleClientExpire(3002);
      check(cycStop.expiredCurrent() && !cycStop.rotatedNext(), "cycle guard blocks CYC_2 -> CYC_1");
      check(store.find(3002).orElseThrow().status() == Status.EXPIRED, "cyclic chain terminates cleanly");
    }
  }

  private static void verifyDailyResetAt0600Cst() {
    Map<String, Rule> rules = new LinkedHashMap<>();
    rules.put("ROOT_1", makeRule("ROOT_1", 1, 1, 10, 1, 70, List.of()));

    L024SpecialTimeAttackStore_PR1065 store = L024SpecialTimeAttackStore_PR1065.inMemory();
    MutableClock clock = new MutableClock(cstMillis(2026, 12, 30, 4, 30, 0));
    List<Packet> pushed = new ArrayList<>();

    try (L024TimeAttackExpiryScheduler scheduler =
        new L024TimeAttackExpiryScheduler(
            store, rules, clock, (cid, pkt) -> pushed.add(pkt), cid -> 50, () -> Set.of(4001))) {
      scheduler.startMission(4001, "ROOT_1");
      // Expire at 05:59:59 CST (still 2026-12-29 business day)
      clock.setMillis(cstMillis(2026, 12, 30, 5, 59, 59));
      SweepSummary beforeCut = scheduler.sweepExpiredOnlineCharacters();
      check(beforeCut.expired() == 1 && beforeCut.dailyReset() == 0, "05:59:59 CST is same business day");
      check(store.find(4001).orElseThrow().status() == Status.EXPIRED, "expired before 06:00 CST");

      // Advance 1 second to 06:00:00 CST -> new business day triggers reset & fresh ROOT_1 window
      clock.setMillis(cstMillis(2026, 12, 30, 6, 0, 0));
      SweepSummary afterCut = scheduler.sweepExpiredOnlineCharacters();
      check(afterCut.dailyReset() == 1 && afterCut.rotated() == 1, "06:00:00 CST triggers daily reset");
      MissionRecord resetRec = store.find(4001).orElseThrow();
      check(
          "2026-12-30".equals(resetRec.businessDayCst())
              && resetRec.status() == Status.ACTIVE
              && "ROOT_1".equals(resetRec.timeAttackId())
              && resetRec.tierDepth() == 1,
          "daily reset activates fresh tier-1 ROOT_1");
      ChangeEvent lastEvent = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(pushed.size() - 1));
      check(
          lastEvent.changeType() == L024SpecialTimeAttackCodec.CHANGE_DAILY_RESET,
          "daily reset emits CHANGE_DAILY_RESET");
    }
  }

  private static void verifyBackgroundSchedulerAndShutdown() throws Exception {
    Map<String, Rule> rules = new LinkedHashMap<>();
    rules.put("BG_1", makeRule("BG_1", 1, 1, 10, 1, 70, List.of("BG_2")));
    rules.put("BG_2", makeRule("BG_2", 2, 1, 10, 1, 70, List.of()));

    L024SpecialTimeAttackStore_PR1065 store = L024SpecialTimeAttackStore_PR1065.inMemory();
    MutableClock clock = new MutableClock(cstMillis(2026, 12, 30, 12, 0, 0));
    CopyOnWriteArrayList<Packet> pushed = new CopyOnWriteArrayList<>();
    CountDownLatch rotatedLatch = new CountDownLatch(1);

    L024TimeAttackExpiryScheduler scheduler =
        new L024TimeAttackExpiryScheduler(
            store,
            rules,
            clock,
            (cid, pkt) -> {
              pushed.add(pkt);
              ChangeEvent ev = L024SpecialTimeAttackCodec.decodeOnChange(pkt);
              if ("BG_2".equals(ev.timeAttackId())) {
                rotatedLatch.countDown();
              }
            },
            cid -> 50,
            () -> Set.of(5001));

    try {
      scheduler.startMission(5001, "BG_1");
      scheduler.start(5L, 10L);
      clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
      check(rotatedLatch.await(2L, TimeUnit.SECONDS), "background scheduler sweeps & rotates to BG_2");
      check("BG_2".equals(store.find(5001).orElseThrow().timeAttackId()), "store updated by background tick");
    } finally {
      scheduler.close();
    }

    check(scheduler.isTerminated(), "scheduler executor terminated cleanly on close()");
    boolean leakedThread =
        Thread.getAllStackTraces().keySet().stream()
            .anyMatch(t -> "l024-time-attack-expiry-scheduler".equals(t.getName()) && t.isAlive());
    check(!leakedThread, "no l024-time-attack-expiry-scheduler thread leaked");
  }

  private static void verifySqliteStorePersistence() throws Exception {
    Path tempDir = Files.createTempDirectory("l024-ta-store-");
    Path dbFile = tempDir.resolve("l024.db");
    try (Database db = new Database(dbFile.toString())) {
      L024SpecialTimeAttackStore_PR1065 writer = L024SpecialTimeAttackStore_PR1065.sqlite(db);
      long nowMs = cstMillis(2026, 12, 30, 15, 0, 0);
      MissionRecord original =
          new MissionRecord(
              6001,
              "2026-12-30",
              "TA_SQLITE_3",
              18,
              true,
              false,
              Status.COMPLETED,
              nowMs,
              nowMs + 3_600_000L,
              nowMs + 600_000L,
              3,
              List.of("TA_SQLITE_1", "TA_SQLITE_2", "TA_SQLITE_3"));
      writer.save(original);

      // Fresh store instance (cold cache) must reload identical record from SQLite
      L024SpecialTimeAttackStore_PR1065 reader = L024SpecialTimeAttackStore_PR1065.sqlite(db);
      MissionRecord reloaded = reader.find(6001).orElseThrow();
      check(original.equals(reloaded), "SQLite store cold-cache reload matches original record");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyWireCodecByteForByte();
    verifyLoginSnapshotAndRoleDynamicCodec();
    verifyProgressCompleteRewardAndRotation();
    verifyFiveTierChainCycleProtectionAndIdempotentExpire();
    verifyDailyResetAt0600Cst();
    verifyBackgroundSchedulerAndShutdown();
    verifySqliteStorePersistence();
    System.out.println(
        "L024TimeAttackLifecycleTest PASS (assertions=" + assertions + ")");
  }
}
