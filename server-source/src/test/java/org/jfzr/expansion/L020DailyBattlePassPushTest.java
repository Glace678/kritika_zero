/* 【模块职责】验证 L020 扩展模块的 0x0E58 逐字节编解码、0xF95E 实时只读同步与 10 连待办短窗口合帧不变量。
 * 【上游入口与下游输出】创建隔离临时 SQLite 数据库与可控时钟，测试 ActiveDailyTodoCodec、SocialBadgePushDispatcher_PR888 与 L020DailyBattlePassPushModule。
 * 【线程模型与不变量】确定性单线程可控时钟驱动，无 sleep 竞态；结束时清理临时库，不触碰真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行 org.jfzr.expansion.L020DailyBattlePassPushTest。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l020.ActiveDailyTodoCodec;
import org.jfzr.expansion.l020.L020DailyBattlePassPushModule;
import org.jfzr.expansion.l020.L020FramePrivacyGuard;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class L020DailyBattlePassPushTest {
  private static final int CHAR_ID = 201;
  private static final int CHAR_ID_B = 202;
  private static final String PLAYER_NAME = "L020Hero";
  private static final Instant BASE_TIME = Instant.parse("2026-12-30T08:00:00Z");

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private L020DailyBattlePassPushTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, "
              + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, "
              + "PRIMARY KEY(owner, mission, period))");
      insertCharacter(st, CHAR_ID, PLAYER_NAME);
      insertCharacter(st, CHAR_ID_B, "L020Partner");
    }
    this.dao = new P12WaveStateDao(db);
    BattlePassRewardService.configureSeason(dao, BattlePassRewardService.DEFAULT_SEASON, true, 50, 2);
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l020-daily-bp-push-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L020DailyBattlePassPushTest suite = new L020DailyBattlePassPushTest(database);
      suite.runAll();
      System.out.println("L020DailyBattlePassPushTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    test0x0E58CatalogAndByteParity();
    testStageClearRealTimePushAndOrder();
    testBatchTenTodosCoalescingAndOrderInvariant();
    testFourFramePipelineAndMultiSessionIsolation();
    testConcurrentEnqueueAndFlushZeroLostFrames();
    testPrivacyGuardCharacterSwitchRevokeAndUnbind();
    testNoSqliteBlockingOnFlushDueTimerThread();
    testOnDailyTodoClaimedNeverDuplicates0x5584();
    testPerFrameExceptionIsolation();
  }

  private void test0x0E58CatalogAndByteParity() {
    P12BinaryWireCodec.S2cSchema schema = P12BinaryWireCodec.s2cSchema(0x0E58);
    check(schema != null, "0x0E58 schema must exist in p12_s2c_catalog.tsv");
    check(schema.s2cOpcode() == 3672, "0x0E58 decimal opcode == 3672");
    check("DailyTodoSystem".equals(schema.systemName()), "0x0E58 systemName == DailyTodoSystem");
    check("ActiveDailyTodoChanged".equals(schema.s2cMessage()), "0x0E58 message == ActiveDailyTodoChanged");
    check(schema.fields().size() == 2, "0x0E58 has exactly 2 catalog fields");
    check("PlayerId".equals(schema.fields().get(0).name()), "field[0] == PlayerId");
    check("wstring".equals(schema.fields().get(0).type()), "field[0].type == wstring");
    check("ChangeConditions".equals(schema.fields().get(1).name()), "field[1] == ChangeConditions");
    check(schema.fields().get(1).tag16() == 12906, "ChangeConditions tag16 == 12906");
    check(schema.fields().get(1).type16() == 14652, "ChangeConditions type16 == 14652");

    Packet emptyPacket = L020DailyBattlePassPushModule.encodeActiveDailyTodoChanged(PLAYER_NAME, List.of());
    check(emptyPacket.opcode() == 0x0E58, "empty 0x0E58 opcode");
    Map<String, Object> catalogDecoded = P12BinaryWireCodec.decodeS2c(0x0E58, emptyPacket.body());
    check(PLAYER_NAME.equals(catalogDecoded.get("PlayerId")), "catalog decode PlayerId");
    check(Long.valueOf(0L).equals(catalogDecoded.get("ChangeConditions")), "catalog decode empty count");
    ActiveDailyTodoCodec.DecodedChange decodedEmpty =
        L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(emptyPacket);
    check(PLAYER_NAME.equals(decodedEmpty.playerId()) && decodedEmpty.conditions().isEmpty(),
        "codec decode empty 0x0E58");

    List<DailyMissionService.State> states = List.of(
        new DailyMissionService.State("DailyTodo_Clear_01", false, Map.of("Stage_A", 1)),
        new DailyMissionService.State("DailyTodo_Clear_02", true, Map.of("Stage_B", 0)));
    Packet nonEmpty = L020DailyBattlePassPushModule.encodeActiveDailyTodoChanged(PLAYER_NAME, states);
    byte[] acceptedBody = DailyMissionWire.accepted(states).body();
    byte[] expectedBytes = new PacketWriter()
        .bytes(RoleListBuilder.wstr(PLAYER_NAME))
        .u16(12906)
        .u16(14652)
        .bytes(Arrays.copyOfRange(acceptedBody, 4, acceptedBody.length))
        .toByteArray();
    check(Arrays.equals(expectedBytes, nonEmpty.body()),
        "0x0E58 non-empty payload must match p12_s2c_catalog + ActiveCondition byte-for-byte");

    ActiveDailyTodoCodec.DecodedChange decoded =
        L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(nonEmpty);
    check(PLAYER_NAME.equals(decoded.playerId()), "decoded PlayerId matches");
    check(decoded.conditions().equals(states), "decoded ChangeConditions round-trip exact match");
    expectIllegal(() -> L020DailyBattlePassPushModule.encodeActiveDailyTodoChanged("bad\0id", List.of()),
        "embedded NUL PlayerId rejected");
  }

  private void testStageClearRealTimePushAndOrder() throws Exception {
    MutableClock clock = new MutableClock(BASE_TIME);
    List<EmittedFrame> sent = new ArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session session = testSession("sess-stage", CHAR_ID);
      module.bindSession(session);
      insertClaimedDailyRow(CHAR_ID, "DailyTodo_Stage_01", "2026-12-30", 120);
      List<DailyMissionService.State> changed = List.of(
          new DailyMissionService.State("DailyTodo_Stage_01", true, Map.of("Stage_Forest", 0)));
      module.onDailyProgressChanged(
          session, PLAYER_NAME, changed, List.of("DailyTodo_Stage_01"), clock.instant(), dao, true);
      check(sent.isEmpty(), "frames stay buffered before short window expires");
      clock.advanceMillis(50L);
      int flushed = module.flushDue();
      check(flushed == 3 && sent.size() == 3, "stage clear flushes 3 ordered frames");
      check(sent.get(0).packet().opcode() == 0x0E58, "frame[0] == 0x0E58");
      check(sent.get(1).packet().opcode() == 0x5584, "frame[1] == 0x5584");
      check(sent.get(2).packet().opcode() == 0xF95E, "frame[2] == 0xF95E");

      ActiveDailyTodoCodec.DecodedChange decoded0E58 =
          L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(sent.get(0).packet());
      check(decoded0E58.conditions().equals(changed), "0x0E58 stage state matches");
      List<String> completed = decodeCompleteIds(sent.get(1).packet());
      check(List.of("DailyTodo_Stage_01").equals(completed), "0x5584 CompleteIds matches");
      verifySyncBattlePassWire(sent.get(2).packet().body(), 120L, 1L);
    }
  }

  private void testBatchTenTodosCoalescingAndOrderInvariant() throws Exception {
    MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(60));
    List<EmittedFrame> sent = new ArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session session = testSession("sess-batch10", CHAR_ID_B);
      module.bindSession(session);
      List<String> expectedOrder = new ArrayList<>(10);
      for (int i = 1; i <= 10; i++) {
        String id = String.format("DailyTodo_Batch_%02d", i);
        expectedOrder.add(id);
        DailyMissionService.State mid =
            new DailyMissionService.State(id, false, Map.of("Stage_" + i, 1));
        module.onDailyProgressChanged(session, "L020Partner", List.of(mid), List.of(), clock.instant(), dao, false);
        insertClaimedDailyRow(CHAR_ID_B, id, "2026-12-30", 100);
        DailyMissionService.State done =
            new DailyMissionService.State(id, true, Map.of("Stage_" + i, 0));
        module.onDailyProgressChanged(
            session, "L020Partner", List.of(done), List.of(id, id), clock.instant(), dao, true);
        clock.advanceMillis(3L);
      }
      check(module.flushDue() == 0 && sent.isEmpty(), "10-todo burst within 30ms not yet flushed");
      clock.advanceMillis(25L);
      int count = module.flushDue();
      check(count == 3 && sent.size() == 3, "10-todo burst coalesced into exactly 3 frames");
      check(sent.get(0).packet().opcode() == 0x0E58, "coalesced frame[0] == 0x0E58");
      check(sent.get(1).packet().opcode() == 0x5584, "coalesced frame[1] == 0x5584");
      check(sent.get(2).packet().opcode() == 0xF95E, "coalesced frame[2] == 0xF95E");

      ActiveDailyTodoCodec.DecodedChange decoded0E58 =
          L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(sent.get(0).packet());
      check(decoded0E58.conditions().size() == 10, "coalesced 0x0E58 contains latest state of all 10 todos");
      for (int i = 0; i < 10; i++) {
        DailyMissionService.State st = decoded0E58.conditions().get(i);
        check(expectedOrder.get(i).equals(st.id()) && st.completable(),
            "0x0E58 item[" + i + "] has latest completable=true state");
      }
      List<String> completedIds = decodeCompleteIds(sent.get(1).packet());
      check(expectedOrder.equals(completedIds), "0x5584 preserves all 10 completed IDs in strict order");
      verifySyncBattlePassWire(sent.get(2).packet().body(), 1000L, 1L);
    }
  }

  private void testFourFramePipelineAndMultiSessionIsolation() {
    MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(120));
    List<EmittedFrame> sent = new ArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session sessA = testSession("sess-A", CHAR_ID);
      Session sessB = testSession("sess-B", CHAR_ID_B);
      module.bindSession(sessA);
      module.bindSession(sessB);
      DailyMissionService.State acc =
          new DailyMissionService.State("DailyTodo_Once_001", false, Map.of("Stage_A", 2));
      DailyMissionService.State chg =
          new DailyMissionService.State("DailyTodo_Once_001", true, Map.of("Stage_A", 0));

      module.onDailyAccepted(sessA, List.of(acc));
      module.onDailyProgressChanged(sessA, PLAYER_NAME, List.of(chg), List.of("DailyTodo_Once_001"), clock.instant(), dao, true);
      clock.advanceMillis(30L);
      module.onDailyAccepted(sessB, List.of(acc));
      clock.advanceMillis(20L);

      int flushedA = module.flushDue();
      check(flushedA == 4 && sent.size() == 4, "sess-A flushes all 4 frames at t=50ms");
      check(sent.get(0).sessionId().equals("sess-A") && sent.get(0).packet().opcode() == 0x8F32, "order[0]=0x8F32");
      check(sent.get(1).sessionId().equals("sess-A") && sent.get(1).packet().opcode() == 0x0E58, "order[1]=0x0E58");
      check(sent.get(2).sessionId().equals("sess-A") && sent.get(2).packet().opcode() == 0x5584, "order[2]=0x5584");
      check(sent.get(3).sessionId().equals("sess-A") && sent.get(3).packet().opcode() == 0xF95E, "order[3]=0xF95E");
      check(module.dispatcher().pendingSessionCount() == 1, "sess-B still pending");

      module.clearSession(sessB);
      clock.advanceMillis(100L);
      check(module.flushDue() == 0 && sent.size() == 4, "cleared sess-B emits nothing");
    }
  }

  private void testConcurrentEnqueueAndFlushZeroLostFrames() throws Exception {
    int producers = 8;
    int perProducer = 1250; // 10,000 total enqueues
    List<EmittedFrame> sent = Collections.synchronizedList(new ArrayList<>());
    Packet prebuiltBp = L020DailyBattlePassPushModule.buildBattlePassSyncPacket(dao, CHAR_ID);
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(
            0L, Clock.systemUTC(), (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session session = testSession("sess-stress", CHAR_ID);
      module.bindSession(session);

      ExecutorService pool = Executors.newFixedThreadPool(producers + 2);
      CountDownLatch startGate = new CountDownLatch(1);
      AtomicBoolean producersDone = new AtomicBoolean(false);
      List<Future<?>> producerFutures = new ArrayList<>();
      Set<String> expectedIds = new HashSet<>(producers * perProducer);

      for (int p = 0; p < producers; p++) {
        final int pid = p;
        for (int i = 0; i < perProducer; i++) {
          expectedIds.add("Stress_" + pid + "_" + i);
        }
        producerFutures.add(
            pool.submit(
                () -> {
                  awaitLatch(startGate);
                  for (int i = 0; i < perProducer; i++) {
                    String id = "Stress_" + pid + "_" + i;
                    DailyMissionService.State st =
                        new DailyMissionService.State(id, true, Map.of("Stage_S", 0));
                    if ((i & 7) == 0) {
                      module.onDailyAccepted(session, List.of(st));
                    }
                    module.onDailyProgressChanged(
                        session, PLAYER_NAME, List.of(st), List.of(id), BASE_TIME, prebuiltBp);
                  }
                }));
      }

      List<Future<?>> flusherFutures = new ArrayList<>();
      for (int f = 0; f < 2; f++) {
        final int fid = f;
        flusherFutures.add(
            pool.submit(
                () -> {
                  awaitLatch(startGate);
                  while (!producersDone.get()) {
                    if (fid == 0) {
                      module.flushDue();
                    } else {
                      module.flushSession(session);
                    }
                    Thread.yield();
                  }
                }));
      }

      startGate.countDown();
      for (Future<?> future : producerFutures) {
        future.get(30, TimeUnit.SECONDS);
      }
      producersDone.set(true);
      for (Future<?> future : flusherFutures) {
        future.get(15, TimeUnit.SECONDS);
      }
      pool.shutdownNow();

      module.flushAll();
      check(module.dispatcher().pendingSessionCount() == 0, "stress flushAll empties pending map");

      Set<String> deliveredIds = new HashSet<>(expectedIds.size());
      for (int idx = 0; idx < sent.size(); idx++) {
        int op = sent.get(idx).packet().opcode();
        int rank = opcodeOrderRank(op);
        check(rank >= 0, "stress emitted only valid L020 daily/bp opcodes");
        if (op == 0x5584) {
          check(idx > 0 && sent.get(idx - 1).packet().opcode() == 0x0E58,
              "0x5584 must immediately follow 0x0E58 in batch");
          check(idx + 1 < sent.size() && sent.get(idx + 1).packet().opcode() == 0xF95E,
              "0x5584 must immediately precede 0xF95E in batch");
          deliveredIds.addAll(decodeCompleteIds(sent.get(idx).packet()));
        }
      }
      check(
          expectedIds.equals(deliveredIds),
          "concurrent stress zero lost 0x5584 IDs: expected="
              + expectedIds.size()
              + " delivered="
              + deliveredIds.size());
    }
  }

  private void testPrivacyGuardCharacterSwitchRevokeAndUnbind() {
    MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(300));
    List<EmittedFrame> sent = new ArrayList<>();
    Packet prebuiltBp = L020DailyBattlePassPushModule.buildBattlePassSyncPacket(dao, CHAR_ID);
    DailyMissionService.State state =
        new DailyMissionService.State("DailyTodo_Privacy_01", true, Map.of("Stage_P", 0));

    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      // 1. Unbound session rejected fail-closed at enqueue
      Session unbound = testSession("sess-unbound", CHAR_ID);
      long rejBefore = module.privacyGuard().rejectedCount();
      boolean acceptedUnbound =
          module.onDailyProgressChanged(
              unbound, PLAYER_NAME, List.of(state), List.of("DailyTodo_Privacy_01"), clock.instant(), prebuiltBp);
      check(!acceptedUnbound, "unbound session rejected at enqueue");
      check(module.privacyGuard().rejectedCount() > rejBefore, "unbound rejection increments guard counter");
      clock.advanceMillis(60L);
      check(module.flushDue() == 0 && sent.isEmpty(), "unbound session emits 0 frames");

      // 2. Character switch via bindingEpoch increment within 50ms window intercepts all queued frames
      Session switchSess = testSession("sess-switch-epoch", CHAR_ID);
      module.bindSession(switchSess);
      check(
          module.onDailyProgressChanged(
              switchSess, PLAYER_NAME, List.of(state), List.of("DailyTodo_Privacy_01"), clock.instant(), prebuiltBp),
          "bound Role A enqueue succeeds");
      // Simulate character switch updating privacy guard bindingEpoch before window expires
      switchSess.characterId(CHAR_ID_B);
      module.privacyGuard().bind(switchSess.id(), switchSess.accountId(), CHAR_ID_B);
      long rejBeforeEpoch = module.privacyGuard().rejectedCount();
      clock.advanceMillis(50L);
      check(module.flushDue() == 0 && sent.isEmpty(), "stale Role A batch emits 0 frames after epoch increment");
      check(
          module.privacyGuard().rejectedCount() == rejBeforeEpoch + 3L,
          "all 3 Role A frames rejected by privacy guard on character switch");

      // 3. Direct session.characterId mutation without guard rebind still blocked fail-closed
      Session mutateSess = testSession("sess-mutate-char", CHAR_ID);
      module.bindSession(mutateSess);
      module.onDailyProgressChanged(
          mutateSess, PLAYER_NAME, List.of(state), List.of("DailyTodo_Privacy_01"), clock.instant(), prebuiltBp);
      mutateSess.characterId(CHAR_ID_B);
      long rejBeforeMutate = module.privacyGuard().rejectedCount();
      clock.advanceMillis(50L);
      check(module.flushDue() == 0 && sent.isEmpty(), "mutated characterId emits 0 frames");
      check(
          module.privacyGuard().rejectedCount() == rejBeforeMutate + 3L,
          "mutated characterId increments rejectedCount for all 3 frames");

      // 4. Session revoke within 50ms window blocked fail-closed
      Session revokeSess = testSession("sess-revoke", CHAR_ID);
      module.bindSession(revokeSess);
      module.onDailyProgressChanged(
          revokeSess, PLAYER_NAME, List.of(state), List.of("DailyTodo_Privacy_01"), clock.instant(), prebuiltBp);
      revokeSess.revoke();
      long rejBeforeRevoke = module.privacyGuard().rejectedCount();
      clock.advanceMillis(50L);
      check(module.flushDue() == 0 && sent.isEmpty(), "revoked session emits 0 frames");
      check(
          module.privacyGuard().rejectedCount() == rejBeforeRevoke + 3L,
          "revoked session increments rejectedCount for all 3 frames");

      // 5. Session unbind clears pending batch and emits 0 frames
      Session unbindSess = testSession("sess-unbind", CHAR_ID);
      module.bindSession(unbindSess);
      module.onDailyProgressChanged(
          unbindSess, PLAYER_NAME, List.of(state), List.of("DailyTodo_Privacy_01"), clock.instant(), prebuiltBp);
      module.onSessionUnbind(unbindSess);
      clock.advanceMillis(50L);
      check(module.flushDue() == 0 && sent.isEmpty(), "unbound session emits 0 frames");
    }
  }

  private void testNoSqliteBlockingOnFlushDueTimerThread() throws Exception {
    // Path A: autoSchedule=true timer thread never invokes battlePassBuilder
    List<String> builderThreadsA = new CopyOnWriteArrayList<>();
    CountDownLatch timerDelivered = new CountDownLatch(1);
    List<EmittedFrame> sentA = new CopyOnWriteArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(
            20L,
            Clock.systemUTC(),
            (s, p) -> {
              sentA.add(new EmittedFrame(s.id(), p));
              if (p.opcode() == 0xF95E) {
                timerDelivered.countDown();
              }
            },
            new L020FramePrivacyGuard(),
            true,
            null,
            (stateDao, charId) -> {
              builderThreadsA.add(Thread.currentThread().getName());
              return L020DailyBattlePassPushModule.buildBattlePassSyncPacket(stateDao, charId);
            })) {
      Session session = testSession("sess-timer-check", CHAR_ID);
      module.bindSession(session);
      module.onDailyProgressChanged(
          session, PLAYER_NAME, List.of(), List.of(), Instant.now(), dao, true);
      check(timerDelivered.await(5, TimeUnit.SECONDS), "timer thread flushes pre-built 0xF95E");
      check(builderThreadsA.size() == 1, "battlePassBuilder called once");
      check(
          !"l020-social-badge-push".equals(builderThreadsA.get(0)),
          "battlePassBuilder never runs on flushDue timer thread: " + builderThreadsA.get(0));
    }

    // Path B: dedicated read-only Executor executes battlePassBuilder off flushDue thread
    ExecutorService readOnlyExecutor =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "l020-bp-readonly-reader");
              t.setDaemon(true);
              return t;
            });
    try {
      MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(600));
      List<String> builderThreadsB = new CopyOnWriteArrayList<>();
      CountDownLatch asyncBuilt = new CountDownLatch(1);
      List<EmittedFrame> sentB = new ArrayList<>();
      try (L020DailyBattlePassPushModule module =
          new L020DailyBattlePassPushModule(
              50L,
              clock,
              (s, p) -> sentB.add(new EmittedFrame(s.id(), p)),
              new L020FramePrivacyGuard(),
              false,
              readOnlyExecutor,
              (stateDao, charId) -> {
                builderThreadsB.add(Thread.currentThread().getName());
                Packet pkt =
                    L020DailyBattlePassPushModule.buildBattlePassSyncPacket(stateDao, charId);
                asyncBuilt.countDown();
                return pkt;
              })) {
        Session session = testSession("sess-async-bp", CHAR_ID);
        module.bindSession(session);
        module.onDailyProgressChanged(
            session, PLAYER_NAME, List.of(), List.of(), clock.instant(), dao, true);
        check(asyncBuilt.await(5, TimeUnit.SECONDS), "async read-only executor completes");
        // Wait briefly for enqueueBattlePassPacket after latch countdown
        readOnlyExecutor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        clock.advanceMillis(50L);
        int flushed = module.flushDue();
        check(flushed == 1 && sentB.size() == 1, "async 0xF95E flushed cleanly");
        check(sentB.get(0).packet().opcode() == 0xF95E, "async flushed opcode == 0xF95E");
        check(
            builderThreadsB.size() == 1 && "l020-bp-readonly-reader".equals(builderThreadsB.get(0)),
            "battlePassBuilder ran strictly on dedicated read-only executor");
      }
    } finally {
      readOnlyExecutor.shutdownNow();
    }
  }

  private void testOnDailyTodoClaimedNeverDuplicates0x5584() {
    MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(900));
    List<EmittedFrame> sent = new ArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session session = testSession("sess-claim-nodup", CHAR_ID);
      module.bindSession(session);
      DailyMissionService.State changed =
          new DailyMissionService.State("DailyTodo_Claim_01", true, Map.of("Stage_C", 0));
      module.onDailyTodoClaimed(
          dao, session, PLAYER_NAME, List.of(changed), List.of("DailyTodo_Claim_01"), clock.instant());
      clock.advanceMillis(50L);
      int flushed = module.flushDue();
      check(flushed == 2 && sent.size() == 2, "onDailyTodoClaimed emits only 0x0E58 and 0xF95E");
      check(sent.get(0).packet().opcode() == 0x0E58, "claim frame[0] == 0x0E58");
      check(sent.get(1).packet().opcode() == 0xF95E, "claim frame[1] == 0xF95E");
      boolean any5584 = sent.stream().anyMatch(f -> f.packet().opcode() == 0x5584);
      check(!any5584, "onDailyTodoClaimed must never emit duplicate 0x5584");
    }
  }

  private void testPerFrameExceptionIsolation() {
    MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(1200));
    List<Integer> deliveredOpcodes = new ArrayList<>();
    AtomicInteger calls = new AtomicInteger(0);
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(
            50L,
            clock,
            (s, p) -> {
              if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("simulated transient send failure on frame 1");
              }
              deliveredOpcodes.add(p.opcode());
            },
            false)) {
      Session session = testSession("sess-isolate", CHAR_ID);
      module.bindSession(session);
      DailyMissionService.State st =
          new DailyMissionService.State("DailyTodo_Iso_01", true, Map.of("Stage_I", 0));
      Packet bp = L020DailyBattlePassPushModule.buildBattlePassSyncPacket(dao, CHAR_ID);
      module.onDailyAccepted(session, List.of(st));
      module.onDailyProgressChanged(
          session, PLAYER_NAME, List.of(st), List.of("DailyTodo_Iso_01"), clock.instant(), bp);
      clock.advanceMillis(50L);
      int flushed = module.flushDue();
      check(flushed == 3, "3 subsequent frames still succeed after frame 1 throws");
      check(
          List.of(0x0E58, 0x5584, 0xF95E).equals(deliveredOpcodes),
          "subsequent frames preserve strict order after isolated exception");
    }
  }

  private static int opcodeOrderRank(int opcode) {
    return switch (opcode) {
      case 0x8F32 -> 0;
      case 0x0E58 -> 1;
      case 0x5584 -> 2;
      case 0xF95E -> 3;
      default -> -1;
    };
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", ex);
    }
  }

  private void verifySyncBattlePassWire(byte[] body, long expectedBp, long expectedGrade) {
    PacketReader reader = new PacketReader(body);
    check(reader.u16() == 16655 && reader.u16() == 17110, "0xF95E Info struct_hdr 16655:17110");
    check(reader.u32() == expectedBp, "0xF95E Bp == " + expectedBp);
    check(reader.u32() == expectedGrade, "0xF95E Grade == " + expectedGrade);
    check(reader.u16() == 65431 && reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG,
        "0xF95E RewardedLevel map header");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      reader.u32();
      reader.u32();
    }
    reader.u64(); // RoyalOidPlayer
    check(reader.u16() == 34328 && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "0xF95E SeasonExpiry header");
    check(reader.u64() > 0L, "0xF95E SeasonExpiry > 0");
    check(reader.remaining() == 0, "0xF95E zero unread trailing bytes");
  }

  private List<String> decodeCompleteIds(Packet packet) {
    check(packet.opcode() == 0x5584, "0x5584 opcode check");
    PacketReader reader = new PacketReader(packet.body());
    check(reader.u16() == OpcodeHash.hash16("CompleteIds") && reader.u16() == 14652,
        "0x5584 CompleteIds header");
    int count = (int) reader.u32();
    List<String> ids = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(readWideString(reader));
    }
    check(reader.u16() == OpcodeHash.hash16("CompletedTime") && reader.u16() == 30425,
        "0x5584 CompletedTime header");
    check(reader.u64() > 0L, "0x5584 CompletedTime > 0");
    check(reader.remaining() == 0, "0x5584 zero unread trailing bytes");
    return ids;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Session testSession(String id, int charId) {
    Session session = new Session(id, new EmbeddedChannel(), null);
    session.accountId(charId);
    session.characterId(charId);
    return session;
  }

  private static void insertCharacter(Statement st, int id, String name) throws Exception {
    st.execute("INSERT INTO account(id,login,cash_point) VALUES(" + id + ",'l020_" + id + "',0)");
    st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
        + id + "," + id + ",0,'" + name + "',70,1000)");
  }

  private void insertClaimedDailyRow(int charId, String mission, String period, int points)
      throws Exception {
    String sql =
        "INSERT OR REPLACE INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points)"
            + " VALUES(?,?,?,?,?,?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, mission);
      ps.setString(3, period);
      ps.setLong(4, BASE_TIME.getEpochSecond());
      ps.setLong(5, BASE_TIME.getEpochSecond());
      ps.setInt(6, points);
      ps.executeUpdate();
    }
  }

  private void expectIllegal(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException: " + label);
    } catch (IllegalArgumentException expected) {
      assertions++;
    }
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private record EmittedFrame(String sessionId, Packet packet) {}

  private static final class MutableClock extends Clock {
    private Instant now;

    private MutableClock(Instant initial) {
      this.now = initial;
    }

    private void advanceMillis(long deltaMillis) {
      this.now = this.now.plusMillis(deltaMillis);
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
      return now;
    }
  }
}
