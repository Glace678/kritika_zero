/* 【模块职责】编码阶段八拆解、重鉴定、邮件和世界领主回帧，并解码相应经济请求。
 * 【上游入口与下游输出】MailSync 使用 0x59D4→0xE628；WorldBossQueries 调用 0xD479、0x9ED3 空态编码。
 * 【线程模型与不变量】不写资产或邮件；字段标签按已验证布局，不从空态推断已领取。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改包体后跑 Phase8PlayabilityRegression 和 WorldBossWireRegression。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Binary-verified Phase 8 native wire codecs derived directly from JFZR.exe x86 Serialize/OnPacket
 * disassembly: - Disassembly: 0x6F6B (C2S @ 0x017a7d30) -> 0x4BD5 (S2C @ 0x015e5790) + 0xBDF0
 * (OnDisassemblyFinished @ 0x01cde3c0) - ReassignItemOption: 0xCA0C (C2S) -> 0x6A3B (S2C @
 * 0x015e5150) - Reidentify: 0xDAFF (C2S @ 0x01475880) -> 0x3234 (S2C @ 0x017e05a0), 0x39CA/0x328C
 * confirm - MailSend: 0x59D4 (C2S @ 0x016271c0) -> 0xE628 (S2C @ 0x01629280) - RankSystem WorldBoss
 * VillageLoadEnd queries: 0xC356 -> 0xD479 (@ 0x01827b30), 0x4BB9 -> 0x9ED3 (@ 0x01827510)
 */
public final class Phase8EconomyCodec {
  public static final int ARRAY_TAG = 14652; // hash16("array")
  public static final int MAP_TAG = 52878; // hash16("associative_array")
  public static final int DATETIME_TAG = 30425; // hash16("DateTime")

  // Exact DisassemblyType enum proven from ItemTransformSystem::OnDisassembly @ 0x01cd01d8
  public static final int DISASSEMBLY_EQUIPMENT = 0; // Flash: RequestDisassemblyResult
  public static final int DISASSEMBLY_AVATAR = 1; // Flash: RequestAvatarDisassemblyResult
  public static final int DISASSEMBLY_PET = 2; // Flash: RequestPetDisassemblyResult

  // Exact type hashes from JFZR.exe Serialize BeginObject() calls
  private static final int ITEM_DISASSEMBLE_INFO_TYPE_TAG =
      0x6F6B; // [0x31b6ef4] = digest of 0x6F6B
  private static final int ITEM_DISASSEMBLE_INFO_NAME_TAG =
      OpcodeHash.hash16(
          "Apple::Protocol::ToServer::ItemTransformSystem::Disassembly::ItemDisassembleInfo");
  private static final String DISASSEMBLY_RESULT_ITEM_TYPE =
      "Apple::Protocol::FromServer::ItemTransformSystem::Disassembly::DisassemblyResultItem";
  private static final String DISASSEMBLY_EACH_RESULT_ITEM_TYPE =
      "Apple::Protocol::FromServer::ItemTransformSystem::Disassembly::DisassemblyEachResultItem";
  private static final String STAR_ENGRAVE_DATA_TYPE = "Apple::Item::StarEngraveData";
  private static final String SENDING_MAIL_ITEM_TYPE = "Apple::SendingMailItem";
  private static final String WORLD_BOSS_PLAYER_DATA_TYPE = "Apple::WorldBossPlayerData";

  private Phase8EconomyCodec() {}

  public record DisassembleEntry(int tabCategory, int slotIndex, int stackCount) {}

  public record DisassemblyRequest(List<DisassembleEntry> items, int disassemblyType) {}

  public record DisassemblyYield(String itemId, int count) {}

  public record DisassemblyEach(
      String originalItemId, int stackCount, String grade, List<DisassemblyYield> results) {}

  public record ReassignOptionRequest(int useItemSlotIndex, int targetItemSlotIndex) {}

  public record ReidentifyRequest(
      String reidentifyItemId,
      String protectorItemId,
      int inventoryTabIndex,
      int inventorySlotIndex,
      String evaluationItemId,
      Map<Integer, String> changeOptions) {}

  public record SendingMailItem(String inventoryTab, int itemSlotIndex, int count) {}

  public record MailSendRequest(
      int type,
      int systemMailType,
      String title,
      long oidReceiver,
      String receiverId,
      String message,
      long gold,
      long dia,
      long quartz,
      String oidMailItemList,
      List<SendingMailItem> items,
      long expireDateTicks) {}

  public static DisassemblyRequest readDisassembly(Packet packet) {
    if (packet.opcode() != 0x6F6B) {
      throw new IllegalArgumentException("Wrong disassembly opcode");
    }

    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 12, 4096));
    if (packetReader.u16() != OpcodeHash.hash16("ItemDisassembleInfos")
        || packetReader.u16() != ARRAY_TAG) {
      throw new IllegalArgumentException("Invalid ItemDisassembleInfos header");
    }
    long count = packetReader.u32();
    if (count < 1 || count > 32) {
      throw new IllegalArgumentException("Invalid disassembly count");
    }

    var items = new ArrayList<DisassembleEntry>((int) count);
    for (int i = 0; i < count; i++) {
      int itemTag = packetReader.u16();
      int typeTag = packetReader.u16();
      if (itemTag != OpcodeHash.hash16("item_" + i)) {
        throw new IllegalArgumentException("Unexpected disassembly item tag at " + i);
      }
      if (typeTag != ITEM_DISASSEMBLE_INFO_TYPE_TAG && typeTag != ITEM_DISASSEMBLE_INFO_NAME_TAG) {
        throw new IllegalArgumentException(
            "Unexpected ItemDisassembleInfo type tag: 0x" + Integer.toHexString(typeTag));
      }
      int tab = (int) packetReader.u32();
      int slot = (int) packetReader.u32();
      long stack = packetReader.u32();
      if (tab < 0 || tab > 12 || slot < 0 || stack < 1 || stack > 10000) {
        throw new IllegalArgumentException("Invalid disassembly item coordinates");
      }
      items.add(new DisassembleEntry(tab, slot, (int) stack));
    }
    int type = (int) packetReader.u32();
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Trailing disassembly payload");
    }

    if (type < DISASSEMBLY_EQUIPMENT || type > DISASSEMBLY_PET) {
      throw new IllegalArgumentException("Unsupported DisassemblyType: " + type);
    }
    return new DisassemblyRequest(List.copyOf(items), type);
  }

  /** Builds 0x4BD5 FromServer::ItemTransformSystem::Disassembly (@ 0x015e5790). */
  public static Packet disassemblyResult(
      int result,
      List<DisassemblyYield> totalItems,
      List<DisassemblyEach> eachItems,
      int disassemblyType,
      List<Integer> slotIndexes) {
    var packetWriter = new PacketWriter().u32(result);
    writeDisassemblyYields(packetWriter, "TotalResultItems", totalItems);
    writeDisassemblyEach(packetWriter, "EachResultItems", eachItems);
    writeDisassemblyEach(packetWriter, "EachJacPotResultItems", List.of());
    packetWriter.u32(0); // JackPotCount
    packetWriter.u32(disassemblyType);
    packetWriter.fieldTag("SlotIndexes").u16(ARRAY_TAG).u32(slotIndexes.size());
    for (int idx : slotIndexes) {
      packetWriter.u32(idx);
    }

    packetWriter.fieldTag("BlockExpiration").u16(DATETIME_TAG).u64(0L);
    return new Packet(0x4BD5, packetWriter.toByteArray());
  }

  /**
   * Builds 0xBDF0 FromServer::ItemTransformSystem::OnDisassemblyFinished (@ 0x01cde3c0). MUST
   * follow 0x4BD5 whenever Result is 0, 2, or 3 so Flash flushes the disassembly UI!
   */
  public static Packet disassemblyFinished(boolean isSuccess) {
    return new Packet(0xBDF0, new PacketWriter().u8(isSuccess ? 1 : 0).toByteArray());
  }

  private static void writeDisassemblyYields(
      PacketWriter packetWriter, String field, List<DisassemblyYield> items) {
    packetWriter.fieldTag(field).u16(ARRAY_TAG).u32(items.size());
    for (int i = 0; i < items.size(); i++) {
      var it = items.get(i);
      packetWriter
          .fieldTag("item_" + i)
          .fieldTag(DISASSEMBLY_RESULT_ITEM_TYPE)
          .bytes(RoleListBuilder.wstr(it.itemId()))
          .u32(it.count());
    }
  }

  private static void writeDisassemblyEach(
      PacketWriter packetWriter, String field, List<DisassemblyEach> items) {
    packetWriter.fieldTag(field).u16(ARRAY_TAG).u32(items.size());
    for (int i = 0; i < items.size(); i++) {
      var it = items.get(i);
      packetWriter
          .fieldTag("item_" + i)
          .fieldTag(DISASSEMBLY_EACH_RESULT_ITEM_TYPE)
          .bytes(RoleListBuilder.wstr(it.originalItemId()))
          .u32(it.stackCount())
          .fieldTag("StarEngraveInfo")
          .fieldTag(STAR_ENGRAVE_DATA_TYPE)
          .u32(0) // Level
          .fieldTag("Pieces")
          .u16(MAP_TAG)
          .u32(0) // empty map<int, PieceInfo>
          .bytes(RoleListBuilder.wstr(it.grade() == null ? "" : it.grade()));
      writeDisassemblyYields(packetWriter, "ResultItems", it.results());
    }
  }

  public static ReassignOptionRequest readReassignOption(Packet packet) {
    if (packet.opcode() != 0xCA0C) {
      throw new IllegalArgumentException("Wrong ReassignItemOption opcode");
    }

    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 8, 8));
    int useSlot = (int) packetReader.u32();
    int targetSlot = (int) packetReader.u32();
    if (useSlot < 0 || targetSlot < 0) {
      throw new IllegalArgumentException("Invalid ReassignItemOption slots");
    }

    return new ReassignOptionRequest(useSlot, targetSlot);
  }

  public static Packet reassignOptionResult(int result) {
    return new Packet(
        0x6A3B,
        new PacketWriter()
            .u32(result)
            .fieldTag("BlockExpiration")
            .u16(DATETIME_TAG)
            .u64(0L)
            .toByteArray());
  }

  public static ReidentifyRequest readReidentify(Packet packet) {
    if (packet.opcode() != 0xDAFF) {
      throw new IllegalArgumentException("Wrong Reidentify opcode");
    }
    return parseReidentifyPayload(packet);
  }

  public static ReidentifyRequest readReidentifyAllInOne(Packet packet) {
    if (packet.opcode() != 0xD73C) {
      throw new IllegalArgumentException("Wrong ReidentifyAllInOne opcode");
    }
    return parseReidentifyPayload(packet);
  }

  private static ReidentifyRequest parseReidentifyPayload(Packet packet) {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 18, 4096));
    String itemId = QuestCodec.readString(packetReader);
    String protectorId = QuestCodec.readString(packetReader);
    int tab = (int) packetReader.u32();
    int slot = packetReader.u16();
    String evalId = QuestCodec.readString(packetReader);
    if (itemId.isBlank() || tab < 0) {
      throw new IllegalArgumentException("Invalid Reidentify item or tab");
    }
    if (packetReader.u16() != OpcodeHash.hash16("ChangeOptions") || packetReader.u16() != MAP_TAG) {
      throw new IllegalArgumentException("Invalid ChangeOptions map header");
    }
    long count = packetReader.u32();
    if (count > 32) {
      throw new IllegalArgumentException("Too many ChangeOptions");
    }

    var opts = new LinkedHashMap<Integer, String>();
    for (int i = 0; i < count; i++) {
      int key = (int) packetReader.u32();
      String val = QuestCodec.readString(packetReader);
      if (key < 0 || val.isBlank() || opts.putIfAbsent(key, val) != null) {
        throw new IllegalArgumentException("Invalid ChangeOptions entry");
      }
    }
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Trailing Reidentify payload");
    }

    return new ReidentifyRequest(itemId, protectorId, tab, slot, evalId, Map.copyOf(opts));
  }

  /** Builds 0x3234 FromServer::InventorySystem::RequestReidentifyResult (@ 0x017e05a0). */
  public static Packet reidentifyResult(
      int result, int reidentifyType, Map<String, Object> itemMap, int addItemType) {
    byte[] itemBytes =
        NativeItemCodec.encode(itemMap != null ? itemMap : InventoryItemBusiness.empty());
    return new Packet(
        0x3234,
        new PacketWriter()
            .u32(result)
            .u32(reidentifyType)
            .fieldTag("RequestedItem")
            .bytes(itemBytes)
            .fieldTag("BlockExpiration")
            .u16(DATETIME_TAG)
            .u64(0L)
            .u32(addItemType)
            .toByteArray());
  }

  public static boolean readConfirmFlag(Packet packet) {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 1, 1));
    int v = packetReader.u8();
    if (v > 1) {
      throw new IllegalArgumentException("Invalid boolean confirm flag");
    }

    return v == 1;
  }

  public static MailSendRequest readMailSend(Packet packet) {
    if (packet.opcode() != 0x59D4) {
      throw new IllegalArgumentException("Wrong MailSend opcode");
    }

    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 48, 8192));
    int type = (int) packetReader.u32();
    int sysType = (int) packetReader.u32();
    String title = QuestCodec.readString(packetReader);
    long oidReceiver = packetReader.u64();
    String receiverId = QuestCodec.readString(packetReader);
    String message = QuestCodec.readString(packetReader);
    long gold = packetReader.u64();
    long dia = packetReader.u64();
    long quartz = packetReader.u64();
    String oidMailItemList = QuestCodec.readString(packetReader);
    if (packetReader.u16() != OpcodeHash.hash16("Items") || packetReader.u16() != ARRAY_TAG) {
      throw new IllegalArgumentException("Invalid MailSend Items header");
    }
    long count = packetReader.u32();
    if (count > 16) {
      throw new IllegalArgumentException("Too many mail attachments");
    }

    var items = new ArrayList<SendingMailItem>((int) count);
    for (int i = 0; i < count; i++) {
      if (packetReader.u16() != OpcodeHash.hash16("item_" + i)
          || packetReader.u16() != OpcodeHash.hash16(SENDING_MAIL_ITEM_TYPE)) {
        throw new IllegalArgumentException("Invalid SendingMailItem element header");
      }
      String invTab = QuestCodec.readString(packetReader);
      int slotIndex = (int) packetReader.u32();
      int stackCount = (int) packetReader.u32();
      items.add(new SendingMailItem(invTab, slotIndex, stackCount));
    }
    if (packetReader.u16() != OpcodeHash.hash16("ExpireDate")
        || packetReader.u16() != DATETIME_TAG) {
      throw new IllegalArgumentException("Invalid MailSend ExpireDate");
    }
    long expireTicks = packetReader.u64();
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Trailing MailSend payload");
    }

    return new MailSendRequest(
        type,
        sysType,
        title,
        oidReceiver,
        receiverId,
        message,
        gold,
        dia,
        quartz,
        oidMailItemList,
        List.copyOf(items),
        expireTicks);
  }

  /** Builds 0xE628 FromServer::MailSystem::MailSend (@ 0x01629280). */
  public static Packet mailSendResult(int result) {
    return new Packet(
        0xE628,
        new PacketWriter()
            .u32(result)
            .fieldTag("BlockExpiration")
            .u16(DATETIME_TAG)
            .u64(0L)
            .u32(0) // BlockLevel
            .toByteArray());
  }

  /**
   * Builds 0xD479 FromServer::RankSystem::GetWorldBossInfo (@ 0x01827b30) for VillageLoadEnd
   * auto-query 0xC356.
   */
  public static Packet worldBossInfoEmpty() {
    return new Packet(
        0xD479,
        new PacketWriter()
            .u32(0) // Index
            .u32(0) // Level
            .u32(0) // Weakness
            .u32(0) // Weakness2
            .u64(0L) // Hp
            .u64(0L) // DealtDamage
            .fieldTag("FinishPlayer")
            .fieldTag(WORLD_BOSS_PLAYER_DATA_TYPE)
            .bytes(RoleListBuilder.wstr("")) // PlayerId
            .u64(0L) // OidGuild
            .u32(0) // ClassType
            .u8(0) // IsOvercome
            .fieldTag("StartTime")
            .u16(DATETIME_TAG)
            .u64(0L)
            .fieldTag("EndTime")
            .u16(DATETIME_TAG)
            .u64(0L)
            .toByteArray());
  }

  /**
   * Builds 0x9ED3 FromServer::RankSystem::GetWorldBossReward (@ 0x01827510) for VillageLoadEnd
   * auto-query 0x4BB9.
   */
  public static Packet worldBossRewardEmpty() {
    return new Packet(
        0x9ED3,
        new PacketWriter()
            .u32(0) // Result
            .u32(0) // BossHp
            .u32(0) // Level
            .u32(0) // RewardPoint
            .u8(0) // IsReceivable
            .u8(0) // IsRankRewardReceived
            .toByteArray());
  }
}
