/* 【模块职责】确定性验证 L020 6 条成就/图鉴 S2C 二进制编解码、L013/Apple::Title 金标对照、32KB 分片、边界加固与隐私隔离。
 * 【上游入口与下游输出】直接覆盖 L020TitleCollectionCodec、L020SessionBadgeCoalescer、L020FramePrivacyGuard 与 SocialBadgePushDispatcher。
 * 【线程模型与不变量】注入可控虚拟时钟保证 100% 确定性；零随机、零外部网络依赖，全绿打印 PASS 摘要。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行 org.jfzr.expansion.L020TitleCollectionPushTest。
 */

package org.jfzr.expansion;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.OutgoingFrame;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.expansion.l020.L020SessionBadgeCoalescer;
import org.jfzr.expansion.l020.L020TitleCollectionCodec;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.ChangeTitleSubGroupStepRewardMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.CompleteTitleSubGroupMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.ItemCollectionEntry;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.PartialListPlayersActiveTitlesMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.SummonNpcCollectCountsChangedMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.SyncAppearanceChangeCollectionInfoMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.SyncItemCollectionInfoMsg;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.TitleEntry;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.TitleEventOption;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.TitlePeriodOption;
import org.jfzr.expansion.l020.SocialBadgePushDispatcher;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RolePartialNativeCodec;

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

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("FAIL: expected IllegalArgumentException for " + message);
  }

  public static void main(String[] args) {
    testAllSixOpcodesRoundTripAndCatalogParity();
    testSyncItemCollectionParityWithL013AndChunking();
    testPartialListPlayersActiveTitlesNonEmptyGoldenAndRoundTrip();
    testEncodingBoundaryHardening();
    testTitleUnlockCausalOrdering();
    testBatch50CollectionCoalescingCompression();
    testSessionUnbindAndCharacterSwitchDiscard();
    testCrossSessionPrivacyGuard();
    System.out.println(
        "PASS L020TitleCollectionPushTest: all 8 suites passed (" + assertions + " assertions)");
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

    // 3. 0xEC12 (60434) PartialListPlayersActiveTitles (empty catalog parity)
    Packet p3Empty =
        L020TitleCollectionCodec.encodePartialListPlayersActiveTitles(
            "acc_cn_01", "玩家甲", "GRP_COMBAT", Map.of());
    checkEquals(60434, p3Empty.opcode(), "0xEC12 opcode");
    Packet catalog3 =
        P12BinaryWireCodec.encodeS2c(
            60434,
            Map.of("AccountId", "acc_cn_01", "PlayerId", "玩家甲", "GroupId", "GRP_COMBAT"));
    check(Arrays.equals(catalog3.body(), p3Empty.body()), "0xEC12 empty map parity with catalog");

    // 4. 0x9FB5 (40885) SyncItemCollectionInfo (empty catalog parity)
    Packet p4Empty = L020TitleCollectionCodec.encodeSyncItemCollectionInfo(List.of());
    checkEquals(40885, p4Empty.opcode(), "0x9FB5 opcode");
    Packet catalog4 = P12BinaryWireCodec.encodeS2c(40885, Map.of());
    check(Arrays.equals(catalog4.body(), p4Empty.body()), "0x9FB5 empty map parity with catalog");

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

  private static void testSyncItemCollectionParityWithL013AndChunking() {
    List<ItemCollectionEntry> l020Entries =
        List.of(
            ItemCollectionEntry.of("宠物", "PET_DRAGON_01", true, true),
            ItemCollectionEntry.of("外观", "TRANS_KNIGHT_02", true, false),
            ItemCollectionEntry.of("装备", "EQUIP_MYTH_03", false, true),
            ItemCollectionEntry.of("称号图鉴", "COLL_BASE_04", false, false));
    List<L013SyncItemCollectionCodec.ItemCollectionEntry> l013Entries =
        toL013Entries(l020Entries);

    Packet l020Single = L020TitleCollectionCodec.encodeSyncItemCollectionInfo(l020Entries);
    Packet l013Single = L013SyncItemCollectionCodec.encode(l013Entries);
    check(
        Arrays.equals(l013Single.body(), l020Single.body()),
        "0x9FB5 non-empty single-packet byte parity with L013SyncItemCollectionCodec");

    SyncItemCollectionInfoMsg decodedSingle =
        L020TitleCollectionCodec.decodeSyncItemCollectionInfo(l020Single.body());
    checkEquals(l020Entries, decodedSingle.itemCollectionList(), "0x9FB5 round-trip entries");

    // Multi-chunk > 32768 bytes parity with L013SyncItemCollectionCodec.encodeChunked
    List<ItemCollectionEntry> largeL020 = new ArrayList<>();
    for (int i = 0; i < 420; i++) {
      largeL020.add(
          ItemCollectionEntry.of(
              "宠物分类_" + (i % 7),
              "COLLECTION_ITEM_LONG_IDENTIFIER_" + i,
              (i & 1) == 0,
              (i & 2) != 0));
    }
    List<L013SyncItemCollectionCodec.ItemCollectionEntry> largeL013 = toL013Entries(largeL020);
    List<Packet> l020Chunks =
        L020TitleCollectionCodec.encodeSyncItemCollectionInfoChunked(
            largeL020, L020TitleCollectionCodec.DEFAULT_MAX_PACKET_BYTES);
    List<Packet> l013Chunks =
        L013SyncItemCollectionCodec.encodeChunked(
            largeL013, L013SyncItemCollectionCodec.DEFAULT_MAX_PACKET_BYTES);

    check(l020Chunks.size() >= 2, "0x9FB5 >32KB splits into multiple chunks");
    checkEquals(l013Chunks.size(), l020Chunks.size(), "0x9FB5 chunk count matches L013");

    List<ItemCollectionEntry> reassembled = new ArrayList<>();
    for (int i = 0; i < l020Chunks.size(); i++) {
      Packet actualChunk = l020Chunks.get(i);
      Packet expectedChunk = l013Chunks.get(i);
      check(
          actualChunk.bodyLength() <= L020TitleCollectionCodec.DEFAULT_MAX_PACKET_BYTES,
          "0x9FB5 chunk #" + i + " within 32768 bytes");
      check(
          Arrays.equals(expectedChunk.body(), actualChunk.body()),
          "0x9FB5 chunk #" + i + " byte parity with L013");
      reassembled.addAll(
          L020TitleCollectionCodec.decodeSyncItemCollectionInfo(actualChunk.body())
              .itemCollectionList());
    }
    checkEquals(largeL020, reassembled, "0x9FB5 multi-chunk round-trip preserves all entries");

    // Single entry exceeding maxPacketBytes must be rejected
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeSyncItemCollectionInfoChunked(l020Entries, 32),
        "single 0x9FB5 entry exceeding maxPacketBytes");

    // Coalescer draining > 32KB emits multiple ordered 0x9FB5 frames
    AtomicLong clock = new AtomicLong(2000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);
    dispatcher.bindSession("sess-chunk", 901L, 3001);
    check(
        dispatcher.markItemCollectionDirty("sess-chunk", 901L, 3001, largeL020),
        "mark large item collection dirty");
    clock.set(2200L);
    int delivered = dispatcher.flushDue();
    checkEquals(l020Chunks.size(), delivered, "coalescer flushes all 0x9FB5 chunks");
    for (int i = 0; i < delivered; i++) {
      checkEquals(
          L020TitleCollectionCodec.OP_SYNC_ITEM_COLLECTION_INFO,
          sent.get(i).packet().opcode(),
          "chunked frame #" + i + " opcode");
      check(
          Arrays.equals(l013Chunks.get(i).body(), sent.get(i).packet().body()),
          "coalescer chunk #" + i + " byte parity with L013");
      if (i > 0) {
        check(
            sent.get(i - 1).eventSeq() < sent.get(i).eventSeq(),
            "chunked frames have strictly increasing eventSeq");
      }
    }
  }

  private static void testPartialListPlayersActiveTitlesNonEmptyGoldenAndRoundTrip() {
    Map<String, Float> baseStatus = new LinkedHashMap<>();
    baseStatus.put("AttackPower", 125.5f);
    baseStatus.put("CritRate", 3.25f);

    Map<String, Float> eventParams = new LinkedHashMap<>();
    eventParams.put("DamageBonus", 15.0f);
    TitleEventOption baseEvent =
        new TitleEventOption(
            0x11223344L,
            "SKILL_SLASH_01",
            5L,
            eventParams,
            "TITLE",
            9001L,
            true,
            "EFFECT_BURST",
            12.5f);

    Map<String, Float> periodStatus = new LinkedHashMap<>();
    periodStatus.put("MoveSpeed", 10.0f);
    TitleEventOption periodEvent =
        new TitleEventOption(
            0x55667788L,
            "SKILL_HASTE",
            2L,
            Map.of("Duration", 30.0f),
            "PERIOD",
            9002L,
            false,
            "EFFECT_SPEED",
            5.0f);

    TitlePeriodOption periodOption =
        new TitlePeriodOption(periodStatus, List.of(periodEvent), 1_750_000_000_000_000L);

    TitleEntry fullTitle =
        new TitleEntry(
            "TITLE_RAID_CHAMPION",
            9876543210123L,
            baseStatus,
            List.of(baseEvent),
            periodOption,
            1_800_000_000_000_000L);
    TitleEntry emptyTitle = TitleEntry.empty();

    LinkedHashMap<String, TitleEntry> titles = new LinkedHashMap<>();
    titles.put("TITLE_RAID_CHAMPION", fullTitle);
    titles.put("TITLE_EMPTY_SLOT", emptyTitle);

    Packet encoded =
        L020TitleCollectionCodec.encodePartialListPlayersActiveTitles(
            "acc_cn_01", "玩家甲", "GRP_COMBAT", titles);

    // Build independent golden bytes via RolePartialNativeCodec (opcode 8002 Apple::Title)
    // combined with P12BinaryWireCodec.encodeS2c (opcode 60434).
    byte[] goldenFullTitleBytes = extractAppleTitleBytesFromRolePartial(fullTitle);
    byte[] goldenEmptyTitleBytes = extractAppleTitleBytesFromRolePartial(emptyTitle);
    List<Map.Entry<byte[], byte[]>> goldenEntries =
        List.of(
            new AbstractMap.SimpleImmutableEntry<>(
                RoleListBuilder.wstr("TITLE_RAID_CHAMPION"), goldenFullTitleBytes),
            new AbstractMap.SimpleImmutableEntry<>(
                RoleListBuilder.wstr("TITLE_EMPTY_SLOT"), goldenEmptyTitleBytes));
    Packet goldenPacket =
        P12BinaryWireCodec.encodeS2c(
            L020TitleCollectionCodec.OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES,
            Map.of(
                "AccountId",
                "acc_cn_01",
                "PlayerId",
                "玩家甲",
                "GroupId",
                "GRP_COMBAT",
                "Titles",
                ContainerPayload.mapOf(
                    goldenEntries, 0, OpcodeHash.hash16("Apple::Title"))));

    check(
        Arrays.equals(goldenPacket.body(), encoded.body()),
        "0xEC12 non-empty Apple::Title byte parity with RolePartialNativeCodec + P12BinaryWireCodec");

    PartialListPlayersActiveTitlesMsg decoded =
        L020TitleCollectionCodec.decodePartialListPlayersActiveTitles(encoded.body());
    checkEquals("acc_cn_01", decoded.accountId(), "0xEC12 AccountId");
    checkEquals("玩家甲", decoded.playerId(), "0xEC12 PlayerId CJK");
    checkEquals("GRP_COMBAT", decoded.groupId(), "0xEC12 GroupId");
    checkEquals(titles, decoded.titles(), "0xEC12 non-empty Titles round-trip zero field loss");

    // Verify coalescer defensive copy prevents caller mutation race
    AtomicLong clock = new AtomicLong(3000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);
    dispatcher.bindSession("sess-mut", 701L, 4001);
    LinkedHashMap<String, TitleEntry> mutableTitles = new LinkedHashMap<>();
    mutableTitles.put("TITLE_RAID_CHAMPION", fullTitle);
    check(
        dispatcher.markActiveTitlesDirty(
            "sess-mut", 701L, 4001, "acc_cn_01", "玩家甲", "GRP_COMBAT", mutableTitles),
        "mark active titles dirty with mutable map");
    mutableTitles.clear();
    mutableTitles.put("MUTATED_AFTER_ENQUEUE", emptyTitle);

    clock.set(3200L);
    checkEquals(1, dispatcher.flushDue(), "flush immutable snapshot");
    PartialListPlayersActiveTitlesMsg flushed =
        L020TitleCollectionCodec.decodePartialListPlayersActiveTitles(sent.get(0).packet().body());
    checkEquals(
        Map.of("TITLE_RAID_CHAMPION", fullTitle),
        flushed.titles(),
        "coalescer snapshot unaffected by post-enqueue caller map mutation");
  }

  private static void testEncodingBoundaryHardening() {
    // Embedded NUL in wide strings rejected across all codecs
    String withNul = "BAD\0STR";
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeCompleteTitleSubGroup(withNul),
        "0x297C embedded NUL");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeChangeTitleSubGroupStepReward(withNul, 1L),
        "0xE4FA embedded NUL");
    expectIllegalArgument(
        () ->
            L020TitleCollectionCodec.encodePartialListPlayersActiveTitles(
                withNul, "p", "g", Map.of()),
        "0xEC12 embedded NUL");
    expectIllegalArgument(
        () ->
            L020TitleCollectionCodec.encodeSyncItemCollectionInfo(
                List.of(ItemCollectionEntry.of("cat", withNul, true, false))),
        "0x9FB5 embedded NUL");
    expectIllegalArgument(
        () ->
            L020TitleCollectionCodec.encodeSyncAppearanceChangeCollectionInfo(
                List.of(withNul), List.of()),
        "0xE093 embedded NUL");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeSummonNpcCollectCountsChanged(withNul, 1L),
        "0xA9EC embedded NUL");

    // Wide string exceeding 65534 code units rejected
    String tooLong = "A".repeat(65535);
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeCompleteTitleSubGroup(tooLong),
        "0x297C wide string length 65535");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeSummonNpcCollectCountsChanged(tooLong, 1L),
        "0xA9EC wide string length 65535");

    // Blank or null subGroupId rejected in 0x297C and 0xE4FA
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeCompleteTitleSubGroup(null),
        "0x297C null subGroupId");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeCompleteTitleSubGroup(""),
        "0x297C empty subGroupId");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeCompleteTitleSubGroup("   \t"),
        "0x297C blank subGroupId");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeChangeTitleSubGroupStepReward(null, 1L),
        "0xE4FA null subGroupId");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeChangeTitleSubGroupStepReward("  ", 1L),
        "0xE4FA blank subGroupId");

    // Oversized containers (> MAX_CONTAINER_ITEMS = 65535) rejected at encode time
    List<String> oversizedStrings =
        Collections.nCopies(L020TitleCollectionCodec.MAX_CONTAINER_ITEMS + 1, "X");
    expectIllegalArgument(
        () ->
            L020TitleCollectionCodec.encodeSyncAppearanceChangeCollectionInfo(
                oversizedStrings, List.of()),
        "0xE093 oversized transformCollection");
    expectIllegalArgument(
        () ->
            L020TitleCollectionCodec.encodeSyncAppearanceChangeCollectionInfo(
                List.of(), oversizedStrings),
        "0xE093 oversized vehicleCollection");

    ItemCollectionEntry sampleEntry = ItemCollectionEntry.of("PET", "P1", true, false);
    List<ItemCollectionEntry> oversizedItems =
        Collections.nCopies(L020TitleCollectionCodec.MAX_CONTAINER_ITEMS + 1, sampleEntry);
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeSyncItemCollectionInfo(oversizedItems),
        "0x9FB5 oversized list in encodeSyncItemCollectionInfo");
    expectIllegalArgument(
        () -> L020TitleCollectionCodec.encodeSyncItemCollectionInfoChunked(oversizedItems),
        "0x9FB5 oversized list in encodeSyncItemCollectionInfoChunked");

    // Non-finite float rejected in Apple::Title status
    expectIllegalArgument(
        () -> TitleEntry.of("T_BAD", 1L, Map.of("Atk", Float.NaN), 0L),
        "TitleEntry NaN float status");
    expectIllegalArgument(
        () -> TitleEntry.of("T_BAD", 1L, Map.of("Atk", Float.POSITIVE_INFINITY), 0L),
        "TitleEntry infinite float status");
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
    TitleEntry t1 = TitleEntry.of("T1", 1001L, Map.of("Atk", 10.0f), 0L);
    TitleEntry t2 = TitleEntry.of("T2", 1002L, Map.of("Def", 20.0f), 0L);
    check(
        dispatcher.markActiveTitlesDirty(
            "sess-title", 101L, 5001, "acc101", "Hero", "GRP_A", Map.of("T1", t1)),
        "mark 0xEC12 first");
    check(
        dispatcher.markActiveTitlesDirty(
            "sess-title", 101L, 5001, "acc101", "Hero", "GRP_A", Map.of("T1", t1, "T2", t2)),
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
      ItemCollectionEntry entry = ItemCollectionEntry.of("PET", "ITEM_" + i, true, (i % 2) == 0);
      check(
          dispatcher.markItemCollectionDirty("sess-pack", 202L, 6001, entry),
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
    checkEquals(
        ItemCollectionEntry.of("PET", "ITEM_30", true, true),
        itemSnap.itemCollectionList().get(29),
        "latest item entry preserved");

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
    dispatcher.markItemCollectionDirty(
        "sess-disconnect", 303L, 7001, ItemCollectionEntry.of("PET", "ITEM_OLD", true, false));
    check(dispatcher.coalescer().hasPending("sess-disconnect"), "pending before disconnect");
    dispatcher.onSessionUnbind("sess-disconnect");
    check(!dispatcher.coalescer().hasPending("sess-disconnect"), "cleared after disconnect");
    clock.set(9200L);
    checkEquals(0, dispatcher.flushDue(), "0 frames sent after unbind");

    // Case B: Character switch discards old character dirty bits and delivers only new character
    dispatcher.bindSession("sess-switch", 404L, 8001);
    dispatcher.publishCompleteTitleSubGroup("sess-switch", 404L, 8001, "CHAR_A_TITLE");
    dispatcher.markItemCollectionDirty(
        "sess-switch", 404L, 8001, ItemCollectionEntry.of("PET", "CHAR_A_ITEM", true, false));
    dispatcher.onCharacterSwitch("sess-switch", 404L, 8002);
    check(!dispatcher.coalescer().hasPending("sess-switch"), "old char dirty bits cleared");
    clock.set(9400L);
    checkEquals(0, dispatcher.flushDue(), "0 frames leaked from old character after switch");

    check(
        !dispatcher.markItemCollectionDirty(
            "sess-switch", 404L, 8001, ItemCollectionEntry.of("PET", "STALE_WRITE", true, false)),
        "stale write targeting old character OID rejected");
    check(
        dispatcher.markItemCollectionDirty(
            "sess-switch", 404L, 8002, ItemCollectionEntry.of("PET", "CHAR_B_ITEM", true, true)),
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

  private static List<L013SyncItemCollectionCodec.ItemCollectionEntry> toL013Entries(
      List<ItemCollectionEntry> entries) {
    List<L013SyncItemCollectionCodec.ItemCollectionEntry> out = new ArrayList<>(entries.size());
    for (ItemCollectionEntry e : entries) {
      out.add(
          new L013SyncItemCollectionCodec.ItemCollectionEntry(
              e.storageKey(),
              e.category(),
              e.collectionId(),
              e.collectionIdHash(),
              e.registered(),
              e.bookmarked()));
    }
    return out;
  }

  private static byte[] extractAppleTitleBytesFromRolePartial(TitleEntry title) {
    Map<String, Object> nativeTitle = toNativeTitleMap(title);
    byte[] packet8002 =
        RolePartialNativeCodec.encode(
            8002,
            Map.of(
                "AccountId",
                "a",
                "PlayerId",
                "p",
                "SelectedTitles",
                List.of(Map.of("Value", nativeTitle))));
    // Strip AccountId("a"), PlayerId("p"), SelectedTitles array header (tag+type+count),
    // and item_0 + Apple::Title header (4 bytes).
    PacketReader reader = new PacketReader(packet8002);
    skipWstr(reader); // AccountId
    skipWstr(reader); // PlayerId
    reader.u16(); // SelectedTitles fieldTag
    reader.u16(); // array typeTag
    reader.u32(); // count == 1
    reader.u16(); // item_0 tag
    reader.u16(); // Apple::Title typeTag
    return reader.bytes(reader.remaining());
  }

  private static Map<String, Object> toNativeTitleMap(TitleEntry title) {
    LinkedHashMap<String, Object> map = new LinkedHashMap<>();
    map.put("TitleId", title.titleId());
    if (!title.titleId().isEmpty()) {
      map.put("OidTitle", title.oidTitle());
      map.put("Status", toNativeFloatList(title.status()));
      map.put("EventOptions", toNativeEventsList(title.eventOptions()));
      map.put(
          "PeriodOption",
          Map.of(
              "Status",
              toNativeFloatList(title.periodOption().status()),
              "EventOptions",
              toNativeEventsList(title.periodOption().eventOptions()),
              "ExpirationTime",
              title.periodOption().expirationTime()));
      map.put("ExpirationTime", title.expirationTime());
    }
    return map;
  }

  private static List<Map<String, Object>> toNativeFloatList(Map<String, Float> status) {
    List<Map<String, Object>> out = new ArrayList<>(status.size());
    for (Map.Entry<String, Float> e : status.entrySet()) {
      out.add(Map.of("Key", e.getKey(), "Value", e.getValue()));
    }
    return out;
  }

  private static List<Map<String, Object>> toNativeEventsList(List<TitleEventOption> events) {
    List<Map<String, Object>> out = new ArrayList<>(events.size());
    for (TitleEventOption opt : events) {
      LinkedHashMap<String, Object> ev = new LinkedHashMap<>();
      ev.put("Hash", opt.hash());
      ev.put("SkillId", opt.skillId());
      ev.put("SkillLevel", opt.skillLevel());
      ev.put("Params", toNativeFloatList(opt.params()));
      ev.put("ParentType", opt.parentType());
      ev.put("Serial", opt.serial());
      ev.put("UseInPvp", opt.useInPvp() ? 1L : 0L);
      ev.put("AbilityEffect", opt.abilityEffect());
      ev.put("AbilityIncreaseValue", opt.abilityIncreaseValue());
      out.add(Map.of("Value", ev));
    }
    return out;
  }

  private static void skipWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    reader.bytes(codeUnits * 2);
  }
}
