// 【模块职责】验证 L019 强化/稀有掉落硬门控、双层令牌桶、0x2DBC/0x4E4A 线缆往返与广播异常隔离。
// 【上游入口与下游输出】独立 Java 21 main 断言测试，零外部测试框架依赖，使用可控虚拟时钟与 EmbeddedChannel。
// 【线程模型与不变量】主线程确定性推进虚拟单调时钟，结束前释放所有 EmbeddedChannel，不触碰真实数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】所有断言失败直接抛 AssertionError，确保门控与节流回归可被 CI 捕获。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l019.BroadcastMetricsSnapshot;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.BroadcastResult;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.Decision;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.EnhanceEvent;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.RareDropEvent;
import org.jfzr.expansion.l019.ServerPushEventBroadcaster;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L019EnhanceRareDropBroadcastGateTest {
  private static final List<String> STANDARD_GRADES =
      List.of("LOW", "MIDDLE", "HIGH", "RARE", "RARE1", "RARE2", "EPIC", "UNIQUE", "LEGEND", "MYTH");
  private static int passed;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    passed++;
  }

  private static void checkEquals(Object expected, Object actual, String label) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(label + " | expected=" + expected + ", actual=" + actual);
    }
    passed++;
  }

  public static void main(String[] args) {
    testEnhanceGateRejections();
    testEnhanceGateAllows();
    testRareDropGate();
    testDualLayerTokenBucketAndLruBounds();
    testWireRoundTripAndSanitization();
    testBroadcastDispatchAndExceptionIsolation();
    testBroadcasterUnifiedGateAndBackpressure();
    System.out.println("L019EnhanceRareDropBroadcastGateTest PASSED (" + passed + " checks)");
  }

  private static void testEnhanceGateRejections() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var gate = new EnhanceRareDropBroadcastGate(clock::get);

    // improved == false even if level == 15 and grade == LEGEND
    BroadcastResult notImproved = gate.evaluateEnhance(new EnhanceEvent(
        1001, "HeroA", 9001L, "WEAPON_01", "DragonBlade", "LEGEND", 15, false, STANDARD_GRADES));
    checkEquals(Decision.REJECTED_NOT_IMPROVED, notImproved.decision(), "improved=false rejected");
    checkEquals(0, notImproved.packets().size(), "improved=false emits 0 packets");

    // level == 14 even if improved == true and grade == LEGEND
    BroadcastResult lowLevel = gate.evaluateEnhance(new EnhanceEvent(
        1001, "HeroA", 9002L, "WEAPON_01", "DragonBlade", "LEGEND", 14, true, STANDARD_GRADES));
    checkEquals(Decision.REJECTED_LEVEL_BELOW_15, lowLevel.decision(), "level=14 rejected");
    checkEquals(0, lowLevel.packets().size(), "level=14 emits 0 packets");

    // low / empty / null / unknown grades rejected with both custom gradeOrder and fallback
    for (String badGrade : new String[] {"LOW", "MIDDLE", "HIGH", "", null, "UNKNOWN_GRADE"}) {
      BroadcastResult rCustom = gate.evaluateEnhance(new EnhanceEvent(
          1001, "HeroA", 9003L, "WEAPON_01", "Blade", badGrade, 15, true, STANDARD_GRADES));
      checkEquals(Decision.REJECTED_GRADE_BELOW_THRESHOLD, rCustom.decision(),
          "custom order rejects grade=" + badGrade);
      checkEquals(0, rCustom.packets().size(), "custom order bad grade emits 0 packets");

      BroadcastResult rFallback = gate.evaluateEnhance(new EnhanceEvent(
          1001, "HeroA", 9004L, "WEAPON_01", "Blade", badGrade, 15, true, List.of()));
      checkEquals(Decision.REJECTED_GRADE_BELOW_THRESHOLD, rFallback.decision(),
          "fallback rejects grade=" + badGrade);
      checkEquals(0, rFallback.packets().size(), "fallback bad grade emits 0 packets");
    }

    // invalid payload checks
    BroadcastResult badChar = gate.evaluateEnhance(new EnhanceEvent(
        0, "HeroA", 9005L, "WEAPON_01", "Blade", "LEGEND", 15, true, STANDARD_GRADES));
    checkEquals(Decision.REJECTED_INVALID_PAYLOAD, badChar.decision(), "characterId<=0 rejected");

    BroadcastResult badItemName = gate.evaluateEnhance(new EnhanceEvent(
        1001, "HeroA", 9006L, "WEAPON_01", "\r\n\u200B", "LEGEND", 15, true, STANDARD_GRADES));
    checkEquals(Decision.REJECTED_INVALID_PAYLOAD, badItemName.decision(), "control-only itemName rejected");

    // Verify rejections did not consume any character tokens
    checkEquals(0, gate.trackedCharacterBucketCount(), "rejections do not allocate character buckets");
  }

  private static void testEnhanceGateAllows() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var gate = new EnhanceRareDropBroadcastGate(clock::get);

    // Custom gradeOrder: RARE at +15
    BroadcastResult rareCustom = gate.evaluateEnhance(new EnhanceEvent(
        2001, "Knight", 7001L, "EQ_SWORD", "FrostEdge", "RARE", 15, true, STANDARD_GRADES));
    checkEquals(Decision.ALLOWED, rareCustom.decision(), "RARE +15 allowed with custom order");
    checkEquals(2, rareCustom.packets().size(), "emits 0x2DBC and 0x4E4A");
    checkEquals(EnhanceRareDropBroadcastGate.OP_WORLD_NOTICE_BY_USER,
        rareCustom.packets().get(0).opcode(), "first packet is 0x2DBC");
    checkEquals(EnhanceRareDropBroadcastGate.OP_BROADCAST_TO_WORLD,
        rareCustom.packets().get(1).opcode(), "second packet is 0x4E4A");

    // Empty gradeOrder fallback: LEGEND at +17
    BroadcastResult legendFallback = gate.evaluateEnhance(new EnhanceEvent(
        2001, "Knight", 7002L, "EQ_SWORD", "SolarBlade", "legend", 17, true, List.of()));
    checkEquals(Decision.ALLOWED, legendFallback.decision(), "LEGEND +17 allowed with fallback");
    checkEquals(2, legendFallback.packets().size(), "fallback emits 2 packets");
  }

  private static void testRareDropGate() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var defaultGate = new EnhanceRareDropBroadcastGate(clock::get);

    // Reject invalid payloads and non-whitelisted grade without consuming tokens
    checkEquals(Decision.REJECTED_INVALID_PAYLOAD,
        defaultGate.evaluateRareDrop(new RareDropEvent(0, "P1", 1L, "ID1", "Sword", "LEGEND", 0L)).decision(),
        "rare drop charId<=0 rejected");
    checkEquals(Decision.REJECTED_INVALID_PAYLOAD,
        defaultGate.evaluateRareDrop(new RareDropEvent(3001, "P1", 1L, "ID1", "   ", "LEGEND", 0L)).decision(),
        "rare drop blank itemName rejected");
    checkEquals(Decision.REJECTED_INVALID_PAYLOAD,
        defaultGate.evaluateRareDrop(new RareDropEvent(3001, "P1", 1L, "", "Sword", "LEGEND", 0L)).decision(),
        "rare drop blank itemId rejected");
    checkEquals(Decision.REJECTED_GRADE_BELOW_THRESHOLD,
        defaultGate.evaluateRareDrop(new RareDropEvent(3001, "P1", 1L, "ID1", "Sword", "HIGH", 0L)).decision(),
        "rare drop HIGH rejected");
    checkEquals(0, defaultGate.trackedCharacterBucketCount(), "rare drop rejections consume 0 tokens");

    // Allow whitelisted grade
    BroadcastResult allowed = defaultGate.evaluateRareDrop(
        new RareDropEvent(3001, "Ranger", 8888L, "DROP_MYTH_01", "AbyssRing", "myth", 12345L));
    checkEquals(Decision.ALLOWED, allowed.decision(), "rare drop MYTH allowed");
    checkEquals(2, allowed.packets().size(), "rare drop emits 2 packets");

    // Tightened whitelist subset constructor rejects RARE but allows LEGEND
    var strictGate = new EnhanceRareDropBroadcastGate(
        2, Duration.ofSeconds(30).toNanos(),
        10, Duration.ofSeconds(3).toNanos(),
        4096, Set.of("LEGEND", "MYTH"), "WORLD", clock::get);
    checkEquals(Decision.REJECTED_GRADE_BELOW_THRESHOLD,
        strictGate.evaluateRareDrop(new RareDropEvent(3002, "Mage", 2L, "D2", "Orb", "RARE", 0L)).decision(),
        "tightened whitelist rejects RARE");
    checkEquals(Decision.ALLOWED,
        strictGate.evaluateRareDrop(new RareDropEvent(3002, "Mage", 3L, "D3", "Crown", "LEGEND", 0L)).decision(),
        "tightened whitelist allows LEGEND");
  }

  private static void testDualLayerTokenBucketAndLruBounds() {
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    var gate = new EnhanceRareDropBroadcastGate(clock::get);

    // 1) Single character burst: 2 allowed, 3rd THROTTLED_CHARACTER, +30s restores 1
    EnhanceEvent char1Event = new EnhanceEvent(
        4001, "Solo", 10L, "W1", "Excalibur", "LEGEND", 15, true, STANDARD_GRADES);
    checkEquals(Decision.ALLOWED, gate.evaluateEnhance(char1Event).decision(), "char1 #1 allowed");
    checkEquals(Decision.ALLOWED, gate.evaluateEnhance(char1Event).decision(), "char1 #2 allowed");
    checkEquals(Decision.THROTTLED_CHARACTER, gate.evaluateEnhance(char1Event).decision(), "char1 #3 throttled");

    clock.addAndGet(Duration.ofSeconds(29).toNanos());
    checkEquals(Decision.THROTTLED_CHARACTER, gate.evaluateEnhance(char1Event).decision(), "char1 at +29s still throttled");
    clock.addAndGet(Duration.ofSeconds(1).toNanos());
    checkEquals(Decision.ALLOWED, gate.evaluateEnhance(char1Event).decision(), "char1 at +30s restored 1 token");
    checkEquals(Decision.THROTTLED_CHARACTER, gate.evaluateEnhance(char1Event).decision(), "char1 exhausted again");

    // 2) Global bucket exhaustion must NOT deduct character tokens
    AtomicLong globalClock = new AtomicLong(50_000_000_000L);
    var globalGate = new EnhanceRareDropBroadcastGate(globalClock::get);
    for (int charId = 5001; charId <= 5005; charId++) {
      RareDropEvent ev = new RareDropEvent(charId, "P" + charId, charId, "D1", "Relic", "LEGEND", 0L);
      checkEquals(Decision.ALLOWED, globalGate.evaluateRareDrop(ev).decision(), "fill global #1 char=" + charId);
      checkEquals(Decision.ALLOWED, globalGate.evaluateRareDrop(ev).decision(), "fill global #2 char=" + charId);
    }
    // Global capacity (10) is now 0; char 5099 has full 2 character tokens
    RareDropEvent victim = new RareDropEvent(5099, "Victim", 99L, "D99", "StarAxe", "MYTH", 0L);
    checkEquals(Decision.THROTTLED_GLOBAL, globalGate.evaluateRareDrop(victim).decision(),
        "char 5099 blocked by global bucket");
    checkEquals(Decision.THROTTLED_GLOBAL, globalGate.evaluateRareDrop(victim).decision(),
        "char 5099 blocked again by global bucket");

    // Advance 6s -> global bucket refills 2 tokens; char 5099 must still have BOTH of its own tokens
    globalClock.addAndGet(Duration.ofSeconds(6).toNanos());
    checkEquals(Decision.ALLOWED, globalGate.evaluateRareDrop(victim).decision(),
        "victim #1 allowed after global refill");
    checkEquals(Decision.ALLOWED, globalGate.evaluateRareDrop(victim).decision(),
        "victim #2 allowed proving global throttle did not deduct char quota");
    checkEquals(Decision.THROTTLED_CHARACTER, globalGate.evaluateRareDrop(victim).decision(),
        "victim #3 now hits character limit");

    // 3) Bounded LRU eviction: exceed 4096 distinct characters
    AtomicLong lruClock = new AtomicLong(100_000_000_000L);
    var lruGate = new EnhanceRareDropBroadcastGate(
        2, Duration.ofSeconds(30).toNanos(),
        10_000, Duration.ofMillis(1).toNanos(),
        4096, EnhanceRareDropBroadcastGate.DEFAULT_RARE_GRADES, "WORLD", lruClock::get);
    for (int charId = 1; charId <= 4200; charId++) {
      RareDropEvent ev = new RareDropEvent(charId, "U" + charId, charId, "ITEM", "Gem", "EPIC", 0L);
      checkEquals(Decision.ALLOWED, lruGate.evaluateRareDrop(ev).decision(), "lru char=" + charId);
      check(lruGate.trackedCharacterBucketCount() <= 4096, "LRU bucket count strictly <= 4096");
    }
    checkEquals(4096, lruGate.trackedCharacterBucketCount(), "LRU bucket count capped at 4096");
  }

  private static void testWireRoundTripAndSanitization() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var gate = new EnhanceRareDropBroadcastGate(clock::get);

    // Enhance event with control characters & line separators
    String dirtyName = "Hero\r\n\u0000\u2028\u2029\u200BOne";
    String dirtyItem = "Chaos\nBlade\u0007\u2028+X";
    BroadcastResult enhanceRes = gate.evaluateEnhance(new EnhanceEvent(
        6001, dirtyName, 9876543210123L, "EQ_CHAOS", dirtyItem, "EPIC", 16, true, STANDARD_GRADES));
    checkEquals(Decision.ALLOWED, enhanceRes.decision(), "sanitized enhance allowed");

    Packet enhanceNotice = enhanceRes.packets().get(0);
    Map<String, Object> decodedNotice =
        P12BinaryWireCodec.decodeS2c(EnhanceRareDropBroadcastGate.OP_WORLD_NOTICE_BY_USER, enhanceNotice.body());
    checkEquals(1L, decodedNotice.get("Type"), "0x2DBC Type=1 for enhance");
    checkEquals("HeroOne", decodedNotice.get("PlayerID"), "0x2DBC PlayerID sanitized");
    checkEquals(16L, decodedNotice.get("Level"), "0x2DBC Level=16");
    checkEquals("ChaosBlade+X", decodedNotice.get("TargetItemName"), "0x2DBC TargetItemName sanitized");
    checkEquals(0L, decodedNotice.get("ResultItemNames"), "0x2DBC ResultItemNames empty array");
    checkEquals(9876543210123L, decodedNotice.get("LinkItemRdbSerial"), "0x2DBC LinkItemRdbSerial matches");
    checkEquals(0L, decodedNotice.get("Gold"), "0x2DBC Gold=0 for enhance");

    Packet enhanceWorld = enhanceRes.packets().get(1);
    Map<String, Object> decodedWorld =
        P12BinaryWireCodec.decodeS2c(EnhanceRareDropBroadcastGate.OP_BROADCAST_TO_WORLD, enhanceWorld.body());
    checkEquals("WORLD", decodedWorld.get("ChannelName"), "0x4E4A ChannelName=WORLD");
    checkEquals("HeroOne", decodedWorld.get("PlayerId"), "0x4E4A PlayerId sanitized");
    String worldMsg = (String) decodedWorld.get("Message");
    check(worldMsg.contains("HeroOne") && worldMsg.contains("ChaosBlade+X") && worldMsg.contains("+16"),
        "0x4E4A Message contains sanitized names and level");
    check(!hasDisallowedChars(worldMsg), "0x4E4A Message has no control/format/line-separator chars");
    checkEquals("", decodedWorld.get("PremiumType"), "0x4E4A PremiumType empty");
    checkEquals(0L, decodedWorld.get("SenderVipStepType"), "0x4E4A SenderVipStepType=0");

    // Rare drop event round-trip
    BroadcastResult dropRes = gate.evaluateRareDrop(new RareDropEvent(
        6002, "Dropper\nKing", 555666777L, "DROP_01", "Mythic\u2029Orb", "MYTH", 77777L));
    checkEquals(Decision.ALLOWED, dropRes.decision(), "rare drop allowed");
    Map<String, Object> decodedDropNotice = P12BinaryWireCodec.decodeS2c(
        EnhanceRareDropBroadcastGate.OP_WORLD_NOTICE_BY_USER, dropRes.packets().get(0).body());
    checkEquals(2L, decodedDropNotice.get("Type"), "0x2DBC Type=2 for rare drop");
    checkEquals("DropperKing", decodedDropNotice.get("PlayerID"), "0x2DBC drop PlayerID sanitized");
    checkEquals(0L, decodedDropNotice.get("Level"), "0x2DBC drop Level=0");
    checkEquals("MythicOrb", decodedDropNotice.get("TargetItemName"), "0x2DBC drop TargetItemName sanitized");
    checkEquals(0L, decodedDropNotice.get("ResultItemNames"), "0x2DBC drop ResultItemNames empty");
    checkEquals(555666777L, decodedDropNotice.get("LinkItemRdbSerial"), "0x2DBC drop serial matches");
    checkEquals(77777L, decodedDropNotice.get("Gold"), "0x2DBC drop Gold matches");
  }

  private static void testBroadcastDispatchAndExceptionIsolation() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var gate = new EnhanceRareDropBroadcastGate(clock::get);
    SessionManager sessions = new SessionManager();

    Session healthyA = makeSession(sessions, "s-a", 101, Stage.GAME, true);
    Session failingB = makeSession(sessions, "s-b", 102, Stage.GAME, true);
    Session inactiveC = makeSession(sessions, "s-c", 103, Stage.GAME, false);
    Session gatewayStageD = makeSession(sessions, "s-d", 104, Stage.GATEWAY, true);
    Session healthyE = makeSession(sessions, "s-e", 105, Stage.GAME, true);

    Map<String, List<Packet>> received = new HashMap<>();
    try {
      EnhanceEvent event = new EnhanceEvent(
          101, "Champion", 424242L, "EQ_01", "StarlightSpear", "LEGEND", 15, true, STANDARD_GRADES);
      BroadcastResult result = gate.broadcastEnhance(event, sessions, (peer, pkt) -> {
        if ("s-b".equals(peer.id())) {
          throw new RuntimeException("simulated netty write failure");
        }
        received.computeIfAbsent(peer.id(), k -> new ArrayList<>()).add(pkt);
      });

      checkEquals(Decision.ALLOWED, result.decision(), "broadcast decision ALLOWED");
      checkEquals(2, result.recipientsDelivered(), "only 2 healthy active GAME sessions delivered");
      checkEquals(2, received.getOrDefault("s-a", List.of()).size(), "healthyA received both packets");
      checkEquals(2, received.getOrDefault("s-e", List.of()).size(), "healthyE received both packets");
      checkEquals(0, received.getOrDefault("s-c", List.of()).size(), "inactiveC received 0 packets");
      checkEquals(0, received.getOrDefault("s-d", List.of()).size(), "gatewayStageD received 0 packets");
    } finally {
      closeChannels(healthyA, failingB, inactiveC, gatewayStageD, healthyE);
    }
  }

  private static void testBroadcasterUnifiedGateAndBackpressure() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    SessionManager sessions = new SessionManager();
    ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(sessions);
    var gate = new EnhanceRareDropBroadcastGate(clock::get, broadcaster);

    EmbeddedChannel validCh = new EmbeddedChannel();
    EmbeddedChannel slowCh = new EmbeddedChannel();
    slowCh.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
    slowCh.write(Unpooled.wrappedBuffer(new byte[16]));
    EmbeddedChannel noHsCh = new EmbeddedChannel();
    EmbeddedChannel noAccCh = new EmbeddedChannel();
    EmbeddedChannel noCharCh = new EmbeddedChannel();

    Session valid = new Session("u-valid", validCh, Stage.GAME);
    valid.handshakeDone(true);
    valid.account("acc_valid");
    valid.characterId(101);

    Session slow = new Session("u-slow", slowCh, Stage.GAME);
    slow.handshakeDone(true);
    slow.account("acc_slow");
    slow.characterId(102);

    Session noHs = new Session("u-nohs", noHsCh, Stage.GAME);
    noHs.handshakeDone(false);
    noHs.account("acc_nohs");
    noHs.characterId(103);

    Session noAcc = new Session("u-noacc", noAccCh, Stage.GAME);
    noAcc.handshakeDone(true);
    noAcc.account("");
    noAcc.characterId(104);

    Session noChar = new Session("u-nochar", noCharCh, Stage.GAME);
    noChar.handshakeDone(true);
    noChar.account("acc_nochar");

    for (Session s : List.of(valid, slow, noHs, noAcc, noChar)) {
      sessions.add(s);
    }

    try {
      check(!slowCh.isWritable(), "slow channel must be unwritable");
      EnhanceEvent event = new EnhanceEvent(
          101, "Champion", 999001L, "EQ_01", "StarBlade", "LEGEND", 15, true, STANDARD_GRADES);
      BroadcastResult enhanceRes = gate.broadcastEnhance(event);
      checkEquals(Decision.ALLOWED, enhanceRes.decision(), "broadcaster enhance ALLOWED");
      checkEquals(1, enhanceRes.recipientsDelivered(), "only 1 valid writable session delivered");

      // Valid session receives 2 frames (0x2DBC + 0x4E4A) with zero ByteBuf leaks
      for (int i = 0; i < 2; i++) {
        ByteBuf frame = validCh.readOutbound();
        check(frame != null && frame.readableBytes() > 0, "valid received frame #" + i);
        frame.release();
        checkEquals(0, frame.refCnt(), "valid frame refCnt == 0 after release");
      }
      checkEquals(null, validCh.readOutbound(), "valid received exactly 2 frames");

      // Unauthenticated / unready sessions receive 0 frames
      checkEquals(null, noHsCh.readOutbound(), "noHandshake received 0 frames");
      checkEquals(null, noAccCh.readOutbound(), "noAccount received 0 frames");
      checkEquals(null, noCharCh.readOutbound(), "noChar received 0 frames");

      // Slow channel skipped without emitting broadcast frames
      slowCh.flush();
      ByteBuf filler = slowCh.readOutbound();
      check(filler != null && filler.readableBytes() == 16, "slow filler drained");
      filler.release();
      checkEquals(0, filler.refCnt(), "filler refCnt == 0");
      checkEquals(null, slowCh.readOutbound(), "slow channel received 0 enhance frames");

      BroadcastMetricsSnapshot snap = broadcaster.metricsSnapshot();
      checkEquals(2L, snap.written(), "2 frames written to valid session");
      checkEquals(2L, snap.droppedUnwritable(), "2 frames dropped on unwritable slow session");
      checkEquals(6L, snap.skippedIneligible(), "3 ineligible sessions x 2 frames skipped");

      // Also verify legacy BiConsumer overload enforces isWritable + 6-point auth gate
      slowCh.write(Unpooled.wrappedBuffer(new byte[16]));
      Map<String, List<Packet>> sinkReceived = new HashMap<>();
      RareDropEvent dropEvent = new RareDropEvent(
          101, "Champion", 888001L, "DROP_01", "MythRing", "MYTH", 5000L);
      BroadcastResult dropRes = gate.broadcastRareDrop(
          dropEvent,
          sessions,
          (peer, pkt) -> sinkReceived.computeIfAbsent(peer.id(), k -> new ArrayList<>()).add(pkt));
      checkEquals(Decision.ALLOWED, dropRes.decision(), "legacy sink rare drop ALLOWED");
      checkEquals(1, dropRes.recipientsDelivered(), "legacy sink delivered only to valid session");
      checkEquals(2, sinkReceived.getOrDefault("u-valid", List.of()).size(), "valid got 2 drop packets");
      checkEquals(0, sinkReceived.getOrDefault("u-slow", List.of()).size(), "slow skipped by legacy sink");
      checkEquals(0, sinkReceived.getOrDefault("u-nohs", List.of()).size(), "noHs skipped by legacy sink");
      checkEquals(0, sinkReceived.getOrDefault("u-noacc", List.of()).size(), "noAcc skipped by legacy sink");
      checkEquals(0, sinkReceived.getOrDefault("u-nochar", List.of()).size(), "noChar skipped by legacy sink");
    } finally {
      closeChannels(valid, slow, noHs, noAcc, noChar);
    }
  }

  private static Session makeSession(
      SessionManager sessions, String id, int charId, Stage stage, boolean active) {
    EmbeddedChannel ch = new EmbeddedChannel();
    if (!active) {
      ch.close().syncUninterruptibly();
    }
    Session session = new Session(id, ch, stage);
    session.handshakeDone(true);
    session.account("acc_" + id);
    session.characterId(charId);
    sessions.add(session);
    return session;
  }

  private static void closeChannels(Session... sessions) {
    for (Session s : sessions) {
      if (s != null && s.channel() instanceof EmbeddedChannel ec) {
        ec.finishAndReleaseAll();
      }
    }
  }

  private static boolean hasDisallowedChars(String text) {
    return text.codePoints().anyMatch(
        cp -> Character.isISOControl(cp)
            || Character.getType(cp) == Character.FORMAT
            || Character.getType(cp) == Character.SURROGATE
            || cp == 0x2028
            || cp == 0x2029);
  }
}
