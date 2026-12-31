/* 【模块职责】确定性验证 L020 6 条成就/图鉴 S2C 二进制编解码、150ms 脏位合帧压缩、切角清空与隐私隔离。
 * 【上游入口与下游输出】直接覆盖 L020TitleCollectionCodec、L020SessionBadgeCoalescer、L020FramePrivacyGuard 与 SocialBadgePushDispatcher。
 * 【线程模型与不变量】注入可控虚拟时钟保证 100% 确定性；零随机、零外部网络依赖，全绿打印 PASS 摘要。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行 org.jfzr.expansion.L020TitleCollectionPushTest。
 */

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l020.L020FramePrivacyGuard;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.OutgoingFrame;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.expansion.l020.L020SessionBadgeCoalescer;
import org.jfzr.expansion.l020.L020TitleCollectionCodec;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.ChangeTitleSubGroupStepRewardMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.CompleteTitleSubGroupMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.PartialListPlayersActiveTitlesMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.SummonNpcCollectCountsChangedMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.SyncAppearanceChangeCollectionInfoMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.SyncItemCollectionInfoMsg;
import org.jfzr.expansion.l020.SocialBadgePushDispatcher;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L020TitleCollectionPushTest {
  private static int assertions;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void checkEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(
          "FAIL: " + message + " expected=" + expected + " actual=" + actual);
    }
    assertions++;
  }

  public static void main(String[] args) {
    testAllSixOpcodesRoundTripAndCatalogParity();
    testTitleUnlockCausalOrdering();
    testBatch50CollectionCoalescingCompression();
    testSessionUnbindAndCharacterSwitchDiscard();
    testCrossSessionPrivacyGuard();
    System.out.println(
        "PASS L020TitleCollectionPushTest: all 5 suites passed (" + assertions + " assertions)");
  }

  private static void testAllSixOpcodesRoundTripAndCatalogParity() {
    // 1. 0x297C (10620) CompleteTitleSubGroup
    Packet p1 = L020TitleCollectionCodec.encodeCompleteTitleSubGroup("TITLE_SUB_GROUP_RAID_01");
    checkEquals(10620, p1.opcode(), "0x297C opcode");
    Packet catalog1 =
        P12BinaryWireCodec.encodeS2c(
            10620, Map.of("SubGroupId", "TITLE_SUB_GROUP_RAID_01"));
    check(Arrays.equals(catalog1.body(), p1.body()), "0x297C byte parity with p12_s2c_catalog");
    CompleteTitleSubGroupMsg d1 = L020TitleCollectionCodec.decodeCompleteTitleSubGroup(p1.body());
    checkEquals("TITLE_SUB_GROUP_RAID_01", d1.subGroupId(), "0x297C round-trip SubGroupId");

    // 2. 0xE4FA (58618) ChangeTitleSubGroupStepReward (including max u32)
    long maxU32 = 0xFFFFFFFFL;
    Packet p2 = L020TitleCollectionCodec.encodeChangeTitleSubGroupStepReward("SUB_BOSS_03", maxU32);
    checkEquals(58618, p2.opcode(), "0xE4FA opcode");
    Packet catalog2 =
        P12BinaryWireCodec.encodeS2c(
            58618, Map.of("SubGroupId", "SUB_BOSS_03", "NewStep", maxU32));
    check(Arrays.equals(catalog2.body(), p2.body()), "0xE4FA byte parity with p12_s2c_catalog");
    ChangeTitleSubGroupStepRewardMsg d2 =
        L020TitleCollectionCodec.decodeChangeTitleSubGroupStepReward(p2.body());
    checkEquals("SUB_BOSS_03", d2.subGroupId(), "0xE4FA round-trip SubGroupId");
    checkEquals(maxU32, d2.newStep(), "0xE4FA round-trip NewStep max u32");

    // 3. 0xEC12 (60434) PartialListPlayersActiveTitles (empty catalog parity + populated round-trip)
    Packet p3Empty =
        L020TitleCollectionCodec.encodePartialListPlayersActiveTitles(
            "acc_cn_01", "玩家甲", "GRP_COMBAT", Map.of());
    checkEquals(60434, p3Empty.opcode(), "0xEC12 opcode");
    Packet catalog3 =
        P12BinaryWireCodec.encodeS2c(
            60434,
            Map.of("AccountId", "acc_cn_01", "PlayerId", "玩家甲", "GroupId", "GRP_COMBAT"));
    check(Arrays.equals(catalog3.body(), p3Empty.body()), "0xEC12 empty map parity with catalog");
    LinkedHashMap<String, String> titleMap = new LinkedHashMap<>();
    titleMap.put("TITLE_001", "ACTIVE");
    titleMap.put("TITLE_002", "COMPLETED");
    Packet p3Full =
        L020TitleCollectionCodec.encodePartialListPlayersActiveTitles(
            "acc_cn_01", "玩家甲", "GRP_COMBAT", titleMap);
    PartialListPlayersActiveTitlesMsg d3 =
        L020TitleCollectionCodec.decodePartialListPlayersActiveTitles(p3Full.body());
    checkEquals("acc_cn_01", d3.accountId(), "0xEC12 AccountId");
    checkEquals("玩家甲", d3.playerId(), "0xEC12 PlayerId CJK");
    checkEquals("GRP_COMBAT", d3.groupId(), "0xEC12 GroupId");
    checkEquals(titleMap, d3.titles(), "0xEC12 Titles map");

    // 4. 0x9FB5 (40885) SyncItemCollectionInfo
    Packet p4Empty = L020TitleCollectionCodec.encodeSyncItemCollectionInfo(Map.of());
    checkEquals(40885, p4Empty.opcode(), "0x9FB5 opcode");
    Packet catalog4 = P12BinaryWireCodec.encodeS2c(40885, Map.of());
    check(Arrays.equals(catalog4.body(), p4Empty.body()), "0x9FB5 empty map parity with catalog");
    LinkedHashMap<String, Long> itemMap = new LinkedHashMap<>();
    itemMap.put("ITEM_COLL_A", 1L);
    itemMap.put("ITEM_COLL_B", 3L);
    Packet p4Full = L020TitleCollectionCodec.encodeSyncItemCollectionInfo(itemMap);
    SyncItemCollectionInfoMsg d4 =
        L020TitleCollectionCodec.decodeSyncItemCollectionInfo(p4Full.body());
    checkEquals(itemMap, d4.itemCollectionList(), "0x9FB5 ItemCollectionList round-trip");

    // 5. 0xE093 (57491) SyncAppearanceChangeCollectionInfo
    Packet p5Empty =
        L020TitleCollectionCodec.encodeSyncAppearanceChangeCollectionInfo(List.of(), List.of());
    checkEquals(57491, p5Empty.opcode(), "0xE093 opcode");
    Packet catalog5 = P12BinaryWireCodec.encodeS2c(57491, Map.of());
    check(Arrays.equals(catalog5.body(), p5Empty.body()), "0xE093 empty array parity with catalog");
    Packet p5Full =
        L020TitleCollectionCodec.encodeSyncAppearanceChangeCollectionInfo(
            List.of("TRANS_FOX", "TRANS_KNIGHT"), List.of("VEH_BIKE_01"));
    SyncAppearanceChangeCollectionInfoMsg d5 =
        L020TitleCollectionCodec.decodeSyncAppearanceChangeCollectionInfo(p5Full.body());
    checkEquals(
        List.of("TRANS_FOX", "TRANS_KNIGHT"),
        d5.transformCollection(),
        "0xE093 TransformCollection");
    checkEquals(List.of("VEH_BIKE_01"), d5.vehicleCollection(), "0xE093 VehicleCollection");

    // 6. 0xA9EC (43500) SummonNpcCollectCountsChanged
    Packet p6 = L020TitleCollectionCodec.encodeSummonNpcCollectCountsChanged("NPC_SUMMON_07", 42L);
    checkEquals(43500, p6.opcode(), "0xA9EC opcode");
    Packet catalog6 =
        P12BinaryWireCodec.encodeS2c(
            43500, Map.of("NpcId", "NPC_SUMMON_07", "Count", 42L));
    check(Arrays.equals(catalog6.body(), p6.body()), "0xA9EC byte parity with p12_s2c_catalog");
    SummonNpcCollectCountsChangedMsg d6 =
        L020TitleCollectionCodec.decodeSummonNpcCollectCountsChanged(p6.body());
    checkEquals("NPC_SUMMON_07", d6.npcId(), "0xA9EC NpcId");
    checkEquals(42L, d6.count(), "0xA9EC Count");
  }

  private static void testTitleUnlockCausalOrdering() {
    AtomicLong clock = new AtomicLong(1000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);

    dispatcher.bindSession("sess-title", 101L, 5001);
    check(
        dispatcher.publishCompleteTitleSubGroup("sess-title", 101L, 5001, "SUB_1"),
        "enqueue 0x297C #1");
    check(
        dispatcher.publishChangeTitleSubGroupStepReward("sess-title", 101L, 5001, "SUB_1", 2L),
        "enqueue 0xE4FA #1");
    check(
        dispatcher.publishCompleteTitleSubGroup("sess-title", 101L, 5001, "SUB_2"),
        "enqueue 0x297C #2");
    check(
        dispatcher.markActiveTitlesDirty(
            "sess-title", 101L, 5001, "acc101", "Hero", "GRP_A", Map.of("T1", "1")),
        "mark 0xEC12 first");
    check(
        dispatcher.markActiveTitlesDirty(
            "sess-title", 101L, 5001, "acc101", "Hero", "GRP_A", Map.of("T1", "1", "T2", "1")),
        "mark 0xEC12 coalesced update");

    // Before 150ms window expires, nothing flushes
    clock.set(1149L);
    checkEquals(0, dispatcher.flushDue(), "no flush before 150ms deadline");

    // At 150ms deadline, flush emits 3 critical events in exact seq order + 1 coalesced 0xEC12
    clock.set(1150L);
    int delivered = dispatcher.flushDue();
    checkEquals(4, delivered, "3 critical events + 1 coalesced active title snapshot");
    checkEquals(
        L020TitleCollectionCodec.OP_COMPLETE_TITLE_SUB_GROUP,
        sent.get(0).packet().opcode(),
        "frame 0 is 0x297C");
    checkEquals(
        L020TitleCollectionCodec.OP_CHANGE_TITLE_SUB_GROUP_STEP_REWARD,
        sent.get(1).packet().opcode(),
        "frame 1 is 0xE4FA");
    checkEquals(
        L020TitleCollectionCodec.OP_COMPLETE_TITLE_SUB_GROUP,
        sent.get(2).packet().opcode(),
        "frame 2 is second 0x297C");
    checkEquals(
        L020TitleCollectionCodec.OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES,
        sent.get(3).packet().opcode(),
        "frame 3 is coalesced 0xEC12");
    check(
        sent.get(0).eventSeq() < sent.get(1).eventSeq()
            && sent.get(1).eventSeq() < sent.get(2).eventSeq(),
        "strict monotonic eventSeq for critical title unlock frames");
    PartialListPlayersActiveTitlesMsg decodedTitles =
        L020TitleCollectionCodec.decodePartialListPlayersActiveTitles(sent.get(3).packet().body());
    checkEquals(2, decodedTitles.titles().size(), "coalesced 0xEC12 preserves latest titles");
  }

  private static void testBatch50CollectionCoalescingCompression() {
    AtomicLong clock = new AtomicLong(5000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(
            L020SessionBadgeCoalescer.DEFAULT_WINDOW_MILLIS, clock::get, sent::add);

    dispatcher.bindSession("sess-pack", 202L, 6001);
    int injectedUpdates = 0;

    // 30 item collection unlocks within 150ms
    for (int i = 1; i <= 30; i++) {
      clock.set(5000L + i * 2L);
      check(
          dispatcher.markItemCollectionDirty("sess-pack", 202L, 6001, "ITEM_" + i, i),
          "mark item " + i);
      injectedUpdates++;
    }
    // 10 appearance unlocks within 150ms
    for (int i = 1; i <= 10; i++) {
      clock.set(5070L + i * 2L);
      check(
          dispatcher.markAppearanceCollectionDirty(
              "sess-pack", 202L, 6001, List.of("TRANS_" + i), List.of("VEH_" + i)),
          "mark appearance " + i);
      injectedUpdates++;
    }
    // 10 summon NPC count updates across 2 NPCs within 150ms (5 updates each)
    for (int i = 1; i <= 5; i++) {
      clock.set(5100L + i * 2L);
      check(
          dispatcher.markSummonNpcCountDirty("sess-pack", 202L, 6001, "NPC_ALPHA", i),
          "mark NPC_ALPHA " + i);
      check(
          dispatcher.markSummonNpcCountDirty("sess-pack", 202L, 6001, "NPC_BETA", i * 10L),
          "mark NPC_BETA " + i);
      injectedUpdates += 2;
    }
    checkEquals(50, injectedUpdates, "50 collection updates injected");

    clock.set(5152L);
    int delivered = dispatcher.flushDue();
    // Expect 1 (0x9FB5) + 1 (0xE093) + 2 (0xA9EC for 2 NPCs) = 4 frames (92% compression!)
    checkEquals(4, delivered, "50 collection updates compressed into 4 frames (92% reduction)");
    check(delivered <= 10, "compression >= 80% achieved");

    SyncItemCollectionInfoMsg itemSnap =
        L020TitleCollectionCodec.decodeSyncItemCollectionInfo(sent.get(0).packet().body());
    checkEquals(30, itemSnap.itemCollectionList().size(), "all 30 item collections preserved");
    checkEquals(30L, itemSnap.itemCollectionList().get("ITEM_30"), "latest item value preserved");

    SyncAppearanceChangeCollectionInfoMsg appSnap =
        L020TitleCollectionCodec.decodeSyncAppearanceChangeCollectionInfo(
            sent.get(1).packet().body());
    checkEquals(10, appSnap.transformCollection().size(), "all 10 transforms preserved");
    checkEquals(10, appSnap.vehicleCollection().size(), "all 10 vehicles preserved");

    SummonNpcCollectCountsChangedMsg npc1 =
        L020TitleCollectionCodec.decodeSummonNpcCollectCountsChanged(sent.get(2).packet().body());
    SummonNpcCollectCountsChangedMsg npc2 =
        L020TitleCollectionCodec.decodeSummonNpcCollectCountsChanged(sent.get(3).packet().body());
    checkEquals("NPC_ALPHA", npc1.npcId(), "NPC_ALPHA preserved");
    checkEquals(5L, npc1.count(), "NPC_ALPHA compressed to latest count 5");
    checkEquals("NPC_BETA", npc2.npcId(), "NPC_BETA preserved");
    checkEquals(50L, npc2.count(), "NPC_BETA compressed to latest count 50");
  }

  private static void testSessionUnbindAndCharacterSwitchDiscard() {
    AtomicLong clock = new AtomicLong(9000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);

    // Case A: Unbind discards 100% of pending dirty bits and critical events
    dispatcher.bindSession("sess-disconnect", 303L, 7001);
    dispatcher.publishCompleteTitleSubGroup("sess-disconnect", 303L, 7001, "SUB_OLD");
    dispatcher.markItemCollectionDirty("sess-disconnect", 303L, 7001, "ITEM_OLD", 1L);
    check(dispatcher.coalescer().hasPending("sess-disconnect"), "pending before disconnect");
    dispatcher.onSessionUnbind("sess-disconnect");
    check(!dispatcher.coalescer().hasPending("sess-disconnect"), "cleared after disconnect");
    clock.set(9200L);
    checkEquals(0, dispatcher.flushDue(), "0 frames sent after unbind");

    // Case B: Character switch discards old character dirty bits and delivers only new character
    dispatcher.bindSession("sess-switch", 404L, 8001);
    dispatcher.publishCompleteTitleSubGroup("sess-switch", 404L, 8001, "CHAR_A_TITLE");
    dispatcher.markItemCollectionDirty("sess-switch", 404L, 8001, "CHAR_A_ITEM", 1L);
    dispatcher.onCharacterSwitch("sess-switch", 404L, 8002);
    check(!dispatcher.coalescer().hasPending("sess-switch"), "old char dirty bits cleared");
    clock.set(9400L);
    checkEquals(0, dispatcher.flushDue(), "0 frames leaked from old character after switch");

    check(
        !dispatcher.markItemCollectionDirty("sess-switch", 404L, 8001, "STALE_WRITE", 1L),
        "stale write targeting old character OID rejected");
    check(
        dispatcher.markItemCollectionDirty("sess-switch", 404L, 8002, "CHAR_B_ITEM", 7L),
        "new character write accepted");
    clock.set(9600L);
    checkEquals(1, dispatcher.flushDue(), "only new character frame delivered");
    checkEquals(8002, sent.get(0).characterOid(), "delivered frame belongs to char 8002");
  }

  private static void testCrossSessionPrivacyGuard() {
    AtomicLong clock = new AtomicLong(12000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);

    SessionAudience audienceA = dispatcher.bindSession("sess-A", 501L, 9001);
    dispatcher.bindSession("sess-B", 502L, 9002);

    Packet validPacket = L020TitleCollectionCodec.encodeCompleteTitleSubGroup("SUB_OK");
    Packet foreignOpcode = new Packet(0x1234, new byte[] {1, 2, 3});

    // Wrong character OID on sess-A
    OutgoingFrame wrongChar =
        new OutgoingFrame("sess-A", 501L, 9002, audienceA.bindingEpoch(), 1L, validPacket);
    // Wrong account OID on sess-A
    OutgoingFrame wrongAcc =
        new OutgoingFrame("sess-A", 502L, 9001, audienceA.bindingEpoch(), 2L, validPacket);
    // Stale epoch on sess-A
    OutgoingFrame staleEpoch =
        new OutgoingFrame("sess-A", 501L, 9001, audienceA.bindingEpoch() + 99L, 3L, validPacket);
    // Non-L020 opcode (e.g., L019/L021)
    OutgoingFrame nonL020 =
        new OutgoingFrame("sess-A", 501L, 9001, audienceA.bindingEpoch(), 4L, foreignOpcode);
    // Valid frame for sess-A
    OutgoingFrame validFrame =
        new OutgoingFrame("sess-A", 501L, 9001, audienceA.bindingEpoch(), 5L, validPacket);

    int delivered =
        dispatcher.deliverGuarded(List.of(wrongChar, wrongAcc, staleEpoch, nonL020, validFrame));
    checkEquals(1, delivered, "only 1 valid frame passes L020FramePrivacyGuard");
    checkEquals(1L, dispatcher.privacyGuard().allowedCount(), "allowedCount == 1");
    checkEquals(4L, dispatcher.privacyGuard().rejectedCount(), "rejectedCount == 4");
    checkEquals(9001, sent.get(0).characterOid(), "delivered frame audience is 9001");
  }
}
