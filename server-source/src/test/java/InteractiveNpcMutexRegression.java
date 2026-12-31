/* 【模块职责】回归验证 InteractiveNpcService 房间在场校验、互斥抢占、服务端时长裁决与超时回收。
 * 【上游入口与下游输出】使用隔离临时 SQLite 库，覆盖 P12WaveRouter 与 InteractiveNpcService 编解码及并发路径。
 * 【线程模型与不变量】多线程并发抢占严格只允许单线程获锁；不读取真实玩家库，结束后清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更机关锁状态机或精准时长区间后运行本回归核对全部断言。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.InteractiveNpcService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;

public final class InteractiveNpcMutexRegression {
  private static final int OP_PRESS = P12ProgressionMiscService.OP_PRESS_INTERACTIVE_NPC;
  private static final int OP_RELEASE = P12ProgressionMiscService.OP_RELEASE_INTERACTIVE_NPC;
  private static final int OP_IDENTITY_FRAME = 0x1DD9;
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private InteractiveNpcMutexRegression() {}

  private static void check(boolean condition, String label) {
    ASSERTIONS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("InteractiveNpcMutexRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int playerSerial, String account) {
    return makeSession(characterId, playerSerial, account, null);
  }

  private static Session makeSession(
      int characterId, int playerSerial, String account, EmbeddedChannel channel) {
    Session session = new Session("interactive-npc-test-" + characterId, channel, null);
    session.characterId(characterId);
    session.playerSerial(playerSerial);
    session.account(account);
    return session;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int polynomial = (checksum & 32768) == 0 ? 0 : 0x8005;
        checksum = (checksum << 1 ^ polynomial) & 65535;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static void bindRoomPlayer(Session session, int combatPlayerSerial) {
    byte[] identityBody =
        ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(combatPlayerSerial)
            .array();
    session.stageRoom().combat().noteFrame(session, 0, OP_IDENTITY_FRAME, identityBody);
  }

  private static Packet pressPacket(int npcSerial) {
    return new Packet(OP_PRESS, new PacketWriter().u32(npcSerial).toByteArray());
  }

  private static Packet releasePacket(int npcSerial) {
    return new Packet(OP_RELEASE, new PacketWriter().u32(npcSerial).toByteArray());
  }

  private static Packet trailingReleasePacket(int npcSerial, int trailingValue) {
    return new Packet(
        OP_RELEASE, new PacketWriter().u32(npcSerial).u32(trailingValue).toByteArray());
  }

  private static Map<String, Object> dispatchAndDecode(
      Database database, Session session, Packet request) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, request, replies::add);
    check(handled, "route handled opcode=0x" + Integer.toHexString(request.opcode()));
    check(replies.size() == 1, "single reply emitted");
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(request.opcode());
    check(replies.get(0).opcode() == schema.s2cOpcode(), "reply opcode matches schema");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, replies.get(0).body());
    check(decoded != null, "reply decoded with 0 unread bytes");
    return decoded;
  }

  private static int intField(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static String queryInteractiveNpcState(Database database, int characterId)
      throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT state_value, level_value FROM p12_progression_state "
                    + "WHERE character_id="
                    + characterId
                    + " AND state_key='interactive_npc'")) {
      if (!rs.next()) {
        return null;
      }
      return rs.getString(1) + ":" + rs.getInt(2);
    }
  }

  private static void verifyEmptyAndInvalidPayloads(Database database) {
    Session unbound = makeSession(1001, 2001, "EmptyProbe");
    Map<String, Object> emptyPress =
        dispatchAndDecode(database, unbound, new Packet(OP_PRESS, new byte[0]));
    check(intField(emptyPress, "Result") == 1, "empty 0x29DD rejected");
    check(intField(emptyPress, "NpcSerial") == 0, "empty 0x29DD NpcSerial=0");
    check(intField(emptyPress, "ActivateOwner") == 0, "empty 0x29DD ActivateOwner=0");

    Map<String, Object> emptyRelease =
        dispatchAndDecode(database, unbound, new Packet(OP_RELEASE, new byte[0]));
    check(intField(emptyRelease, "Result") == 1, "empty 0x3366 rejected");
    check(intField(emptyRelease, "JustTimeResult") == 0, "empty 0x3366 JustTimeResult=0");
    check(intField(emptyRelease, "NpcSerial") == 0, "empty 0x3366 NpcSerial=0");
    check(intField(emptyRelease, "ActivateOwner") == 0, "empty 0x3366 ActivateOwner=0");

    bindRoomPlayer(unbound, 2001);
    Map<String, Object> zeroSerial = dispatchAndDecode(database, unbound, pressPacket(0));
    check(intField(zeroSerial, "Result") == 1, "npcSerial=0 rejected");
    check(intField(zeroSerial, "ActivateOwner") == 0, "npcSerial=0 ActivateOwner=0");
  }

  private static void verifyRoomPresenceChecks(Database database) throws Exception {
    Session unbound = makeSession(1010, 2010, "Unbound");
    Map<String, Object> pressUnbound = dispatchAndDecode(database, unbound, pressPacket(501));
    check(intField(pressUnbound, "Result") == 1, "unbound room 0x29DD rejected");
    check(intField(pressUnbound, "ActivateOwner") == 0, "unbound room ActivateOwner=0");

    Map<String, Object> releaseUnbound =
        dispatchAndDecode(database, unbound, releasePacket(501));
    check(intField(releaseUnbound, "Result") == 1, "unbound room 0x3366 rejected");
    check(intField(releaseUnbound, "JustTimeResult") == 0, "unbound room JustTimeResult=0");

    Session mismatched = makeSession(1011, 2011, "Mismatched");
    bindRoomPlayer(mismatched, 9999);
    Map<String, Object> pressMismatch = dispatchAndDecode(database, mismatched, pressPacket(502));
    check(intField(pressMismatch, "Result") == 1, "mismatched combat playerSerial rejected");
    check(intField(pressMismatch, "ActivateOwner") == 0, "mismatched ActivateOwner=0");

    P12WaveRouter.flushBatchEngine(database);
    check(queryInteractiveNpcState(database, 1010) == null, "rejected release does not persist");
  }

  private static void verifySameRoomContentionAndConcurrency(P12WaveStateDao stateDao)
      throws Exception {
    Session hostSession = makeSession(1020, 2020, "PlayerA");
    bindRoomPlayer(hostSession, 2020);
    StageRoom sharedRoom = hostSession.stageRoom();
    AtomicLong clockMs = new AtomicLong(10_000L);
    int npcSerial = 7001;

    InteractiveNpcService.PressOutcome pressA =
        InteractiveNpcService.press(sharedRoom, 1020, 2020, npcSerial, clockMs::get);
    check(pressA.accepted(), "Player A acquires lock");
    check(pressA.activateOwner() == 2020, "Player A ActivateOwner=2020");

    InteractiveNpcService.PressOutcome dupA =
        InteractiveNpcService.press(sharedRoom, 1020, 2020, npcSerial, clockMs::get);
    check(!dupA.accepted(), "Player A duplicate press rejected");
    check(dupA.activateOwner() == 2020, "duplicate press returns current owner A");

    InteractiveNpcService.PressOutcome pressB =
        InteractiveNpcService.press(sharedRoom, 1021, 2021, npcSerial, clockMs::get);
    check(!pressB.accepted(), "Player B concurrent press rejected");
    check(pressB.activateOwner() == 2020, "Player B sees ActivateOwner=A");

    InteractiveNpcService.ReleaseOutcome forgedReleaseB =
        InteractiveNpcService.release(sharedRoom, stateDao, 1021, 2021, npcSerial, clockMs::get);
    check(!forgedReleaseB.accepted(), "Player B forged release rejected");
    check(forgedReleaseB.justTimeResult() == 0, "Player B forged release JustTimeResult=0");
    check(forgedReleaseB.activateOwner() == 2020, "lock still owned by Player A after B release");

    InteractiveNpcService.releaseRoom(sharedRoom);

    int threadCount = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threadCount);
    CountDownLatch ready = new CountDownLatch(threadCount);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<InteractiveNpcService.PressOutcome>> futures = new ArrayList<>();
    for (int i = 0; i < threadCount; i++) {
      int charId = 3000 + i;
      int serial = 4000 + i;
      futures.add(
          pool.submit(
              () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return InteractiveNpcService.press(
                    sharedRoom, charId, serial, 7002, clockMs::get);
              }));
    }
    check(ready.await(5, TimeUnit.SECONDS), "all concurrent threads ready");
    start.countDown();

    int winners = 0;
    int winnerSerial = 0;
    List<InteractiveNpcService.PressOutcome> outcomes = new ArrayList<>();
    for (Future<InteractiveNpcService.PressOutcome> future : futures) {
      InteractiveNpcService.PressOutcome outcome = future.get(5, TimeUnit.SECONDS);
      outcomes.add(outcome);
      if (outcome.accepted()) {
        winners++;
        winnerSerial = outcome.activateOwner();
      }
    }
    pool.shutdownNow();
    check(winners == 1, "exactly 1 thread wins concurrent lock, got " + winners);
    for (InteractiveNpcService.PressOutcome outcome : outcomes) {
      check(
          outcome.activateOwner() == winnerSerial,
          "every thread observes the single winner serial");
    }
    InteractiveNpcService.releaseRoom(sharedRoom);
  }

  private static void verifyServerAuthoritativeTiming(Database database, P12WaveStateDao stateDao)
      throws Exception {
    Session playerA = makeSession(1030, 2030, "TimingA");
    bindRoomPlayer(playerA, 2030);
    StageRoom room = playerA.stageRoom();
    AtomicLong clockMs = new AtomicLong(50_000L);
    int npcSerial = 8001;

    Map<String, Object> pressOverrides = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao, 1030, playerA, OP_PRESS, pressPacket(npcSerial), pressOverrides, clockMs::get);
    check(intField(pressOverrides, "Result") == 0, "0x29DD press succeeds");
    check(intField(pressOverrides, "ActivateOwner") == 2030, "0x29DD ActivateOwner=2030");

    // Forged 8-byte release payload with trailing client justTime=1 must be rejected cleanly
    Map<String, Object> forgedTrailingRelease = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao,
        1030,
        playerA,
        OP_RELEASE,
        trailingReleasePacket(npcSerial, 1),
        forgedTrailingRelease,
        clockMs::get);
    check(intField(forgedTrailingRelease, "Result") == 1, "8-byte trailing 0x3366 rejected");
    check(intField(forgedTrailingRelease, "JustTimeResult") == 0, "trailing 0x3366 JustTimeResult=0");

    // 0ms immediate valid 4-byte release -> server must judge JustTimeResult=0
    Map<String, Object> instantRelease = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao,
        1030,
        playerA,
        OP_RELEASE,
        releasePacket(npcSerial),
        instantRelease,
        clockMs::get);
    check(intField(instantRelease, "Result") == 0, "0ms release accepted for owner");
    check(
        intField(instantRelease, "JustTimeResult") == 0,
        "0ms release computes JustTimeResult=0");
    check(intField(instantRelease, "ActivateOwner") == 2030, "0ms release ActivateOwner=2030");

    // Re-press and advance clock into authoritative just-time window
    Map<String, Object> secondPress = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao, 1030, playerA, OP_PRESS, pressPacket(npcSerial), secondPress, clockMs::get);
    check(intField(secondPress, "Result") == 0, "re-press succeeds after lock release");

    clockMs.addAndGet(InteractiveNpcService.DEFAULT_JUST_TIME_MIN_MS + 200L);
    Map<String, Object> windowRelease = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao,
        1030,
        playerA,
        OP_RELEASE,
        releasePacket(npcSerial),
        windowRelease,
        clockMs::get);
    check(intField(windowRelease, "Result") == 0, "in-window release succeeds");
    check(
        intField(windowRelease, "JustTimeResult") == 1,
        "in-window release computes JustTimeResult=1");
    check(
        "USED:8001".equals(queryInteractiveNpcState(database, 1030)),
        "p12_progression_state persisted interactive_npc=USED");

    // After release, another player in the same room can acquire the lock
    InteractiveNpcService.PressOutcome takeoverB =
        InteractiveNpcService.press(room, 1031, 2031, npcSerial, clockMs::get);
    check(takeoverB.accepted(), "Player B acquires lock after Player A releases");
    check(takeoverB.activateOwner() == 2031, "Player B ActivateOwner=2031");

    // Holding past just-time max window but within TTL: release succeeds with JustTimeResult=0
    clockMs.addAndGet(InteractiveNpcService.DEFAULT_JUST_TIME_MAX_MS + 500L);
    InteractiveNpcService.ReleaseOutcome lateRelease =
        InteractiveNpcService.release(room, stateDao, 1031, 2031, npcSerial, clockMs::get);
    check(lateRelease.accepted(), "late release within TTL accepted");
    check(lateRelease.justTimeResult() == 0, "late release outside just-time window yields 0");
  }

  private static void verifyTtlExpiryAndRoomIsolation(P12WaveStateDao stateDao) {
    Session roomSession1 = makeSession(1040, 2040, "Room1");
    Session roomSession2 = makeSession(1041, 2041, "Room2");
    bindRoomPlayer(roomSession1, 2040);
    bindRoomPlayer(roomSession2, 2041);
    StageRoom room1 = roomSession1.stageRoom();
    StageRoom room2 = roomSession2.stageRoom();
    AtomicLong clockMs = new AtomicLong(100_000L);
    int npcSerial = 9001;

    InteractiveNpcService.PressOutcome r1Press =
        InteractiveNpcService.press(room1, 1040, 2040, npcSerial, clockMs::get);
    InteractiveNpcService.PressOutcome r2Press =
        InteractiveNpcService.press(room2, 1041, 2041, npcSerial, clockMs::get);
    check(r1Press.accepted(), "Room 1 acquires npcSerial 9001");
    check(r2Press.accepted(), "Room 2 acquires same npcSerial 9001 independently");

    // Advance past TTL: stale owner release fails, new owner press takes over cleanly
    clockMs.addAndGet(InteractiveNpcService.DEFAULT_LOCK_TTL_MS + 1L);
    InteractiveNpcService.ReleaseOutcome expiredRelease =
        InteractiveNpcService.release(room1, stateDao, 1040, 2040, npcSerial, clockMs::get);
    check(!expiredRelease.accepted(), "expired lock release rejected");
    check(expiredRelease.activateOwner() == 0, "expired lock release ActivateOwner=0");

    InteractiveNpcService.PressOutcome takeoverAfterTtl =
        InteractiveNpcService.press(room2, 1042, 2042, npcSerial, clockMs::get);
    check(takeoverAfterTtl.accepted(), "expired lock in Room 2 auto-reclaimed on new press");
    check(takeoverAfterTtl.activateOwner() == 2042, "new owner serial recorded after TTL expiry");

    // Explicit releaseOwner removes only that owner's locks
    InteractiveNpcService.PressOutcome anotherNpc =
        InteractiveNpcService.press(room2, 1043, 2043, 9002, clockMs::get);
    check(anotherNpc.accepted(), "second NPC acquired by 2043");
    int released = InteractiveNpcService.releaseOwner(room2, 2042);
    check(released == 1, "releaseOwner removes exactly 1 lock for 2042");
    InteractiveNpcService.PressOutcome stillLocked =
        InteractiveNpcService.press(room2, 1044, 2044, 9002, clockMs::get);
    check(!stillLocked.accepted() && stillLocked.activateOwner() == 2043, "2043 lock unaffected");
    InteractiveNpcService.releaseRoom(room2);
  }

  private static void verifyNativeEnvelopeAndInactiveReclaim(
      Database database, P12WaveStateDao stateDao) {
    EmbeddedChannel channelA = new EmbeddedChannel();
    EmbeddedChannel channelB = new EmbeddedChannel();
    try {
      Session onlineA = makeSession(1050, 2050, "OnlineA", channelA);
      bindRoomPlayer(onlineA, 2050);
      StageRoom sharedRoom = onlineA.stageRoom();
      AtomicLong clockMs = new AtomicLong(200_000L);
      int npcSerial = 9501;

      // Raw 4B payload without 3B native envelope on online channel must be rejected
      Map<String, Object> rawPress = dispatchAndDecode(database, onlineA, pressPacket(npcSerial));
      check(intField(rawPress, "Result") == 1, "online raw 0x29DD without envelope rejected");
      check(intField(rawPress, "NpcSerial") == 0, "online raw 0x29DD NpcSerial=0");

      // Enveloped payload with trailing garbage bytes must be rejected
      byte[] trailingPressBody =
          wrapNativeEnvelope(
              OP_PRESS, new PacketWriter().u32(npcSerial).u8(0x7F).toByteArray(), 1);
      Map<String, Object> trailingPress =
          dispatchAndDecode(database, onlineA, new Packet(OP_PRESS, trailingPressBody));
      check(intField(trailingPress, "Result") == 1, "enveloped 0x29DD trailing byte rejected");

      byte[] trailingReleaseBody =
          wrapNativeEnvelope(
              OP_RELEASE, new PacketWriter().u32(npcSerial).u32(1).toByteArray(), 2);
      Map<String, Object> trailingRelease =
          dispatchAndDecode(database, onlineA, new Packet(OP_RELEASE, trailingReleaseBody));
      check(intField(trailingRelease, "Result") == 1, "enveloped 0x3366 trailing bytes rejected");

      // Valid enveloped 0x29DD succeeds and acquires lock
      byte[] validPressBody =
          wrapNativeEnvelope(OP_PRESS, new PacketWriter().u32(npcSerial).toByteArray(), 3);
      Map<String, Object> okPress = new LinkedHashMap<>();
      InteractiveNpcService.handle(
          stateDao,
          1050,
          onlineA,
          OP_PRESS,
          new Packet(OP_PRESS, validPressBody),
          okPress,
          clockMs::get);
      check(intField(okPress, "Result") == 0, "online enveloped 0x29DD accepted");
      check(intField(okPress, "ActivateOwner") == 2050, "online enveloped 0x29DD ActivateOwner=2050");

      // While channelA is active, another player cannot take over the lock
      InteractiveNpcService.PressOutcome blockedB =
          InteractiveNpcService.press(sharedRoom, 1051, 2051, npcSerial, clockMs::get);
      check(!blockedB.accepted() && blockedB.activateOwner() == 2050, "active channel keeps lock");

      // Closing channelA immediately makes the lock reclaimable without waiting for 10s TTL
      channelA.close().syncUninterruptibly();
      Session onlineB = makeSession(1051, 2051, "OnlineB", channelB);
      InteractiveNpcService.PressOutcome reclaimedB =
          InteractiveNpcService.press(sharedRoom, 1051, 2051, npcSerial, clockMs::get, onlineB);
      check(reclaimedB.accepted(), "closed owner channel lock immediately reclaimed before TTL");
      check(reclaimedB.activateOwner() == 2051, "reclaimed lock ActivateOwner=2051");

      // Explicit onDisconnect(Session) clears locks held by disconnecting session
      int disconnected = InteractiveNpcService.onDisconnect(onlineB);
      check(disconnected == 1, "onDisconnect removes 1 held lock for onlineB");
      InteractiveNpcService.PressOutcome afterDisconnect =
          InteractiveNpcService.press(sharedRoom, 1052, 2052, npcSerial, clockMs::get);
      check(afterDisconnect.accepted(), "lock immediately available after onDisconnect");

      // Valid enveloped 0x3366 release path on online channel
      Session onlineC = makeSession(1053, 2053, "OnlineC", channelB);
      bindRoomPlayer(onlineC, 2053);
      byte[] cPress = wrapNativeEnvelope(OP_PRESS, new PacketWriter().u32(9502).toByteArray(), 4);
      Map<String, Object> cPressOut = new LinkedHashMap<>();
      InteractiveNpcService.handle(
          stateDao, 1053, onlineC, OP_PRESS, new Packet(OP_PRESS, cPress), cPressOut, clockMs::get);
      check(intField(cPressOut, "Result") == 0, "onlineC enveloped 0x29DD accepted");
      clockMs.addAndGet(InteractiveNpcService.DEFAULT_JUST_TIME_MIN_MS + 100L);
      byte[] cRelease =
          wrapNativeEnvelope(OP_RELEASE, new PacketWriter().u32(9502).toByteArray(), 5);
      Map<String, Object> cReleaseOut = new LinkedHashMap<>();
      InteractiveNpcService.handle(
          stateDao,
          1053,
          onlineC,
          OP_RELEASE,
          new Packet(OP_RELEASE, cRelease),
          cReleaseOut,
          clockMs::get);
      check(intField(cReleaseOut, "Result") == 0, "onlineC enveloped 0x3366 accepted");
      check(intField(cReleaseOut, "JustTimeResult") == 1, "onlineC enveloped 0x3366 JustTimeResult=1");
      InteractiveNpcService.releaseRoom(sharedRoom);
      InteractiveNpcService.releaseRoom(onlineC.stageRoom());
    } finally {
      channelA.finishAndReleaseAll();
      channelB.finishAndReleaseAll();
    }
  }

  private static void verifySessionCharacterMismatchRejected(
      Database database, P12WaveStateDao stateDao) throws Exception {
    Session ownerSession = makeSession(1060, 2060, "Owner1060");
    bindRoomPlayer(ownerSession, 2060);
    AtomicLong clockMs = new AtomicLong(300_000L);
    int npcSerial = 9601;

    Map<String, Object> mismatchPress = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao, 1061, ownerSession, OP_PRESS, pressPacket(npcSerial), mismatchPress, clockMs::get);
    check(intField(mismatchPress, "Result") == 1, "错位 characterId 直接调用 0x29DD 必须返回 Result=1");
    check(intField(mismatchPress, "NpcSerial") == npcSerial, "错位 0x29DD 保留 NpcSerial");
    check(intField(mismatchPress, "ActivateOwner") == 0, "错位 0x29DD ActivateOwner=0");
    check(intField(mismatchPress, "JustTimeResult") == 0, "错位 0x29DD JustTimeResult=0");

    Map<String, Object> ownerPress = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao, 1060, ownerSession, OP_PRESS, pressPacket(npcSerial), ownerPress, clockMs::get);
    check(intField(ownerPress, "Result") == 0, "错位拒绝后原会话角色仍可正常按压获锁");
    check(intField(ownerPress, "ActivateOwner") == 2060, "原会话角色获锁 ActivateOwner=2060");

    clockMs.addAndGet(InteractiveNpcService.DEFAULT_JUST_TIME_MIN_MS + 100L);
    Map<String, Object> mismatchRelease = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao,
        1061,
        ownerSession,
        OP_RELEASE,
        releasePacket(npcSerial),
        mismatchRelease,
        clockMs::get);
    check(intField(mismatchRelease, "Result") == 1, "错位 characterId 直接调用 0x3366 必须返回 Result=1");
    check(intField(mismatchRelease, "NpcSerial") == npcSerial, "错位 0x3366 保留 NpcSerial");
    check(intField(mismatchRelease, "ActivateOwner") == 0, "错位 0x3366 ActivateOwner=0");
    check(intField(mismatchRelease, "JustTimeResult") == 0, "错位 0x3366 JustTimeResult=0");
    check(queryInteractiveNpcState(database, 1061) == null, "错位 0x3366 不得写入目标角色状态");
    check(queryInteractiveNpcState(database, 1060) == null, "错位 0x3366 不得写入会话角色状态");

    Map<String, Object> ownerRelease = new LinkedHashMap<>();
    InteractiveNpcService.handle(
        stateDao,
        1060,
        ownerSession,
        OP_RELEASE,
        releasePacket(npcSerial),
        ownerRelease,
        clockMs::get);
    check(intField(ownerRelease, "Result") == 0, "错位释放被拒后原会话角色仍可正常释放锁");
    check(intField(ownerRelease, "JustTimeResult") == 1, "原会话角色精准窗口释放 JustTimeResult=1");
    check(
        "USED:9601".equals(queryInteractiveNpcState(database, 1060)),
        "原会话角色正常释放后落库 interactive_npc=USED:9601");
    InteractiveNpcService.releaseRoom(ownerSession.stageRoom());
  }

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("interactive-npc-mutex-", ".db");
    try (Database database = new Database(dbPath.toString())) {
      try {
        P12WaveStateDao stateDao = new P12WaveStateDao(database);
        verifyEmptyAndInvalidPayloads(database);
        verifyRoomPresenceChecks(database);
        verifySameRoomContentionAndConcurrency(stateDao);
        verifyServerAuthoritativeTiming(database, stateDao);
        verifyTtlExpiryAndRoomIsolation(stateDao);
        verifyNativeEnvelopeAndInactiveReclaim(database, stateDao);
        verifySessionCharacterMismatchRejected(database, stateDao);
        System.out.println(
            "{\"interactiveNpcMutexAssertions\":" + ASSERTIONS.get() + ",\"status\":\"PASS\"}");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }
}
