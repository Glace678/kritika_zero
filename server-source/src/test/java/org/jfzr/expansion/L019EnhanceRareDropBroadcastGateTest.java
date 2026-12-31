// 【模块职责】验证 L019 强化/稀有掉落硬门控、双层令牌桶、0x2DBC/0x4E4A 线缆往返与广播异常隔离。
// 【上游入口与下游输出】独立 Java 21 main 断言测试，零外部测试框架依赖，使用可控虚拟时钟与 EmbeddedChannel。
// 【线程模型与不变量】主线程确定性推进虚拟单调时钟，结束前释放所有 EmbeddedChannel，不触碰真实数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】所有断言失败直接抛 AssertionError，确保门控与节流回归可被 CI 捕获。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.BroadcastResult;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.Decision;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.EnhanceEvent;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.RareDropEvent;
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
    if (args.length == 1 && args[0].equals("--ordinary-result-names")) {
      testOrdinaryResultNames();
      return;
    }
    testOrdinaryResultNames();
    testEnhanceGateRejections();
    testEnhanceGateAllows();
    testRareDropGate();
    testDualLayerTokenBucketAndLruBounds();
    testWireRoundTripAndSanitization();
    testBroadcastDispatchAndExceptionIsolation();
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

  private static void testOrdinaryResultNames() {
    int opcode = EnhanceRareDropBroadcastGate.OP_WORLD_NOTICE_BY_USER;
    var checksum = new java.util.zip.CRC32C();
    for (List<String> names : List.of(List.<String>of(), List.of("A", "B"), List.of("甲", "🟢"))) {
      List<byte[]> entries = names.stream().map(org.jfzr.protocol.RoleListBuilder::wstr).toList();
      var wire = P12BinaryWireCodec.encodeS2c(opcode, Map.of(
          "Type", 123, "PlayerID", "Owned", "Level", 40, "TargetItemName", "Item",
          "ResultItemNames", P12BinaryWireCodec.ContainerPayload.arrayOf(entries, 0),
          "LinkItemRdbSerial", 77L, "Gold", 500L));
      var decoded = P12BinaryWireCodec.decodeS2c(opcode, wire.body());
      checkEquals(names.isEmpty() ? 0L : names, decoded.get("ResultItemNames"), "result names");
      checkEquals(77L, decoded.get("LinkItemRdbSerial"), "item serial after result names");
      checkEquals(500L, decoded.get("Gold"), "gold after result names");
      checksum.update(wire.body(), 0, wire.body().length);
    }
    System.out.printf("WORLD_NOTICE_VALID_NAMES %08x%n", checksum.getValue());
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

  private static Session makeSession(
      SessionManager sessions, String id, int charId, Stage stage, boolean active) {
    EmbeddedChannel ch = new EmbeddedChannel();
    if (!active) {
      ch.close().syncUninterruptibly();
    }
    Session session = new Session(id, ch, stage);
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
