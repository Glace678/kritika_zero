// 【模块职责】验证 L013 0x9FB5 与 L020 逐字节线格式兼容、0xA78D 默认原生安全空映射及 600+ 纹章 32KiB 自动分片。
// 【上下游】交叉比对 L013SyncItemCollectionCodec、L020TitleCollectionCodec、L013PartialCrestSnapshotBuilder 与 RolePartialNativeCodec。
// 【线程模型与不变量】纯内存测试，不修改数据库或共享源码；所有系统属性切换均在 finally 中清理恢复。
// 【修改后的验证入口】执行 python3 server-source/build.py 后编译并运行 org.jfzr.expansion.L013WireSafetyTest。

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.CrestInfo;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.Snapshot;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec.ItemCollectionEntry;
import org.jfzr.expansion.l020.L020TitleCollectionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RolePartialNativeCodec;

public final class L013WireSafetyTest {
  private static int assertions;

  private L013WireSafetyTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L013WireSafetyTest failed: " + label);
    }
    assertions++;
  }

  private static void test0x9FB5ByteAlignmentWithL020() {
    ItemCollectionEntry single = ItemCollectionEntry.of("PET", "Pet_2", true, true);
    Packet l013Single = L013SyncItemCollectionCodec.encode(List.of(single));
    Packet l020Single =
        L020TitleCollectionCodec.encodeSyncItemCollectionInfo(Map.of("PET:Pet_2", 3L));

    check(l013Single.opcode() == L020TitleCollectionCodec.OP_SYNC_ITEM_COLLECTION_INFO, "0x9FB5 op");
    check(l013Single.bodyLength() == 34, "single PET:Pet_2 payload is 34B");
    check(l013Single.bodyLength() == l020Single.bodyLength(), "L013/L020 single length matches");
    check(Arrays.equals(l013Single.body(), l020Single.body()), "L013/L020 single byte-identical");

    L020TitleCollectionCodec.SyncItemCollectionInfoMsg l020Decoded =
        L020TitleCollectionCodec.decodeSyncItemCollectionInfo(l013Single.body());
    check(Long.valueOf(3L).equals(l020Decoded.itemCollectionList().get("PET:Pet_2")), "L020 read");

    // Multi-entry unsorted input must be sorted deterministically and match L020
    List<ItemCollectionEntry> unsorted =
        List.of(
            ItemCollectionEntry.of("TRANSFORM", "T_02", false, true),
            ItemCollectionEntry.of("PET", "Pet_1", true, false),
            ItemCollectionEntry.of("PET", "Pet_2", true, true));
    Packet l013Multi = L013SyncItemCollectionCodec.encode(unsorted);

    Map<String, Long> sortedMap = new LinkedHashMap<>();
    sortedMap.put("PET:Pet_1", 1L);
    sortedMap.put("PET:Pet_2", 3L);
    sortedMap.put("TRANSFORM:T_02", 2L);
    Packet l020Multi = L020TitleCollectionCodec.encodeSyncItemCollectionInfo(sortedMap);
    check(Arrays.equals(l013Multi.body(), l020Multi.body()), "L013/L020 multi byte-identical");

    List<ItemCollectionEntry> roundtrip = L013SyncItemCollectionCodec.decode(l020Multi);
    check(roundtrip.size() == 3, "L013 decodes L020 0x9FB5 payload");
    check("PET:Pet_1".equals(roundtrip.get(0).storageKey()), "deterministic order #0");
    check(roundtrip.get(0).registered() && !roundtrip.get(0).bookmarked(), "bit0 only");
    check(roundtrip.get(1).registered() && roundtrip.get(1).bookmarked(), "bit0+bit1");
    check(!roundtrip.get(2).registered() && roundtrip.get(2).bookmarked(), "bit1 only");
  }

  private static void test0x9FB5ChunkingOver32KiB() {
    List<ItemCollectionEntry> entries = new ArrayList<>(1200);
    for (int i = 0; i < 1200; i++) {
      String id = String.format("Collection_LongKey_%04d", i);
      entries.add(ItemCollectionEntry.of("EQUIP", id, (i % 2) == 0, (i % 3) == 0));
    }
    List<Packet> chunks = L013SyncItemCollectionCodec.encodeChunked(entries);
    check(chunks.size() >= 2, "1200 collection entries split into >= 2 chunks");
    List<ItemCollectionEntry> reassembled = new ArrayList<>(1200);
    for (Packet chunk : chunks) {
      check(chunk.opcode() == 0x9FB5, "0x9FB5 chunk opcode");
      check(
          chunk.bodyLength() <= L013SyncItemCollectionCodec.DEFAULT_MAX_PACKET_BYTES,
          "0x9FB5 chunk <= 32768B");
      reassembled.addAll(L013SyncItemCollectionCodec.decode(chunk));
    }
    check(reassembled.size() == 1200, "0x9FB5 chunk reassembly lossless");
  }

  private static void test0xA78DDefaultSafeEmptyMap() {
    System.clearProperty(L013PartialCrestSnapshotBuilder.PROP_ALLOW_UNCERTIFIED_NATIVE_STRUCT);
    List<CrestInfo> crests =
        List.of(new CrestInfo("Crest_Alpha", 1, 7, 3), new CrestInfo("Crest_Beta", 2, 4, 1));
    Snapshot snapshot = new Snapshot("acc_safe", "HeroSafe", crests);

    Packet encoded = L013PartialCrestSnapshotBuilder.encode(snapshot);
    byte[] nativeEmpty =
        RolePartialNativeCodec.encode(
            L013PartialCrestSnapshotBuilder.OPCODE,
            Map.of(
                "AccountId", "acc_safe",
                "PlayerId", "HeroSafe",
                "CrestInfos", List.of(),
                "PetStorageInfos", List.of()));

    check(encoded.opcode() == 0xA78D, "0xA78D default opcode");
    check(
        Arrays.equals(encoded.body(), nativeEmpty),
        "0xA78D default output byte-identical to RolePartialNativeCodec empty map");

    Snapshot decoded = L013PartialCrestSnapshotBuilder.decode(encoded);
    check(decoded.crestInfos().isEmpty(), "0xA78D default decoded CrestInfos empty");

    List<Packet> chunkedSafe = L013PartialCrestSnapshotBuilder.encodeChunked(snapshot);
    check(chunkedSafe.size() == 1, "0xA78D default chunked returns 1 frame");
    check(
        Arrays.equals(chunkedSafe.get(0).body(), nativeEmpty),
        "0xA78D default chunked byte-identical to RolePartialNativeCodec");
  }

  private static void test0xA78D600CrestsChunking() {
    List<CrestInfo> crests = new ArrayList<>(600);
    for (int i = 1; i <= 600; i++) {
      String id = String.format("Crest_HighProgress_Tier9_%04d", i);
      crests.add(new CrestInfo(id, 1, i % 15, i % 5));
    }
    Snapshot snapshot = new Snapshot("acc_whale", "HeroWhale", crests);

    System.setProperty(
        L013PartialCrestSnapshotBuilder.PROP_ALLOW_UNCERTIFIED_NATIVE_STRUCT, "true");
    try {
      List<Packet> chunks =
          L013PartialCrestSnapshotBuilder.encodeChunked(
              snapshot, L013PartialCrestSnapshotBuilder.DEFAULT_MAX_PACKET_BYTES);
      check(chunks.size() >= 3, "600 crests chunked into >= 3 frames (got " + chunks.size() + ")");

      List<CrestInfo> reassembled = new ArrayList<>(600);
      for (Packet chunk : chunks) {
        check(chunk.opcode() == 0xA78D, "0xA78D chunk opcode");
        check(
            chunk.bodyLength() <= L013PartialCrestSnapshotBuilder.DEFAULT_MAX_PACKET_BYTES,
            "each 0xA78D chunk bodyLength <= 32768");
        Snapshot part = L013PartialCrestSnapshotBuilder.decode(chunk);
        check("acc_whale".equals(part.accountId()), "chunk AccountId preserved");
        check("HeroWhale".equals(part.playerId()), "chunk PlayerId preserved");
        reassembled.addAll(part.crestInfos());
      }
      check(reassembled.size() == 600, "all 600 crests preserved without loss");
      check(reassembled.equals(crests), "reassembled 600 crests equal original snapshot");
    } finally {
      System.clearProperty(L013PartialCrestSnapshotBuilder.PROP_ALLOW_UNCERTIFIED_NATIVE_STRUCT);
    }
  }

  private static void test0xA78DOversizedSingleEntrySkippedSafely() {
    String hugeId = "C".repeat(200);
    List<CrestInfo> crests =
        List.of(
            new CrestInfo("Crest_A", 1, 1, 0),
            new CrestInfo(hugeId, 1, 2, 1),
            new CrestInfo("Crest_B", 1, 3, 2));
    Snapshot snapshot = new Snapshot("acc", "Hero", crests);

    System.setProperty(
        L013PartialCrestSnapshotBuilder.PROP_ALLOW_UNCERTIFIED_NATIVE_STRUCT, "true");
    try {
      List<Packet> chunks = L013PartialCrestSnapshotBuilder.encodeChunked(snapshot, 256);
      check(!chunks.isEmpty(), "oversized single entry does not throw");
      List<CrestInfo> reassembled = new ArrayList<>();
      for (Packet chunk : chunks) {
        check(chunk.bodyLength() <= 256, "chunk strictly <= 256B");
        reassembled.addAll(L013PartialCrestSnapshotBuilder.decode(chunk).crestInfos());
      }
      check(reassembled.size() == 2, "oversized entry skipped while valid entries preserved");
      check("Crest_A".equals(reassembled.get(0).crestId()), "Crest_A kept");
      check("Crest_B".equals(reassembled.get(1).crestId()), "Crest_B kept");
    } finally {
      System.clearProperty(L013PartialCrestSnapshotBuilder.PROP_ALLOW_UNCERTIFIED_NATIVE_STRUCT);
    }
  }

  public static void main(String[] args) {
    test0x9FB5ByteAlignmentWithL020();
    test0x9FB5ChunkingOver32KiB();
    test0xA78DDefaultSafeEmptyMap();
    test0xA78D600CrestsChunking();
    test0xA78DOversizedSingleEntrySkippedSafely();
    System.out.println("L013WireSafetyTest PASSED (" + assertions + " assertions)");
  }
}
