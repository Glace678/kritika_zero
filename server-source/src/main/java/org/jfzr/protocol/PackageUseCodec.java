/* 【模块职责】解析物品包开启请求，编码奖品和结果展示。
 * 【上游入口与下游输出】PackageUseService 在结算后构造 0xE727，实际奖品以已有服务返回为准。
 * 【线程模型与不变量】只组包；不抽奖、不写库存、不决定领取成功。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改多项奖励字段后跑 Phase8PlayabilityRegression，核对开包与库存一致。
 */

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class PackageUseCodec {
  private PackageUseCodec() {}

  public static PackageUseCodec.Request request(byte[] payload) {
    PacketReader reader = new PacketReader(payload);
    String item = QuestCodec.readString(reader);
    String requirement = QuestCodec.readString(reader);
    if (reader.u16() != OpcodeHash.hash16("SelectItemIds")
        || reader.u16() != OpcodeHash.hash16("associative_array")) {
      throw new IllegalArgumentException("Invalid package selection map");
    }
    long selectionCount = reader.u32();
    if (selectionCount > 1024L || selectionCount * 6L > reader.remaining()) {
      throw new IllegalArgumentException("Invalid package selection count");
    }
    var selections = new LinkedHashMap<String, Integer>();
    for (int index = 0; index < selectionCount; index++) {
      String key = QuestCodec.readString(reader);
      int amount = (int) reader.u32();
      if (key.isBlank() || amount < 1 || selections.putIfAbsent(key, amount) != null) {
        throw new IllegalArgumentException("Invalid package item selection");
      }
    }
    int count = (int) reader.u32();
    int tab = (int) reader.u32();
    int slot = reader.u16();
    int cash = reader.u8();
    if (item.isBlank() || count < 1 || cash > 1
        || (reader.remaining() != 0 && reader.remaining() != 3)) {
      throw new IllegalArgumentException("Invalid package request tail");
    }
    return new PackageUseCodec.Request(
        item, requirement, Map.copyOf(selections), count, tab, slot, cash == 1);
  }

  public static int result(String resultKey) {
    return switch (resultKey) {
      case "OK" -> 0;
      case "INVALID_SLOT" -> 1;
      case "NO_USABLE_ITEM" -> 2;
      case "UNSUPPORTED_EFFECT" -> 3;
      case "LEVEL_LIMIT" -> 5;
      case "ITEM_MISMATCH" -> 9;
      case "COOLDOWN_NOT_FINISHED" -> 11;
      case "INVALID_OPEN_COUNT" -> 19;
      default -> 24;
    };
  }

  public static byte[] reply(
      GameContext gameContext,
      Session clientSession,
      PackageUseCodec.Request inputRequest,
      ConsumableUseDao.Outcome outcome) {
    PacketWriter packetWriter =
        new PacketWriter()
            .u32((long) result(outcome.code()))
            .u32((long) clientSession.playerSerial())
            .u32(inputRequest == null ? 0L : (long) ItemHash.of(inputRequest.item()));
    List<FeatureDb.InventoryChange> entries = outcome.rewards();
    packetWriter.fieldTag("OutputItems").fieldTag("array").u32((long) entries.size());

    for (int index = 0; index < entries.size(); index++) {
      FeatureDb.InventoryChange inventoryChange = entries.get(index);
      FeatureDb.InvRow invRow = inventoryChange.item();
      packetWriter
          .fieldTag("item_" + index)
          .fieldTag(
              "Apple::Protocol::FromServer::InventorySystem::OpenItemPackageResult::SimpleItemInfo")
          .bytes(RoleListBuilder.wstr(invRow.itemId()))
          .u32((long) inventoryChange.added())
          .u32(0L)
          .fieldTag("ExpirationTime")
          .u16(30425)
          .u64(271389657600000000L);
      increaseStatuses(
          packetWriter,
          "BaseStatus",
          gameContext
              .equipment()
              .inventoryBaseStatusEntries(
                  (long) clientSession.characterId(), invRow.id(), invRow.tab()));
      increaseStatuses(packetWriter, "IncreaseStatusList", List.of());
    }

    packetWriter
        .fieldTag("FeverOutputItems")
        .fieldTag("array")
        .u32(0L)
        .u32(0L)
        .u32(0L)
        .u32(0L)
        .fieldTag("BlockExpiration")
        .u16(30425)
        .u64(0L)
        .bytes(RoleListBuilder.wstr(""))
        .u32(0L)
        .u8(0);
    return packetWriter.toByteArray();
  }

  public static void increaseStatuses(
      PacketWriter packetWriter,
      String increaseStatusesKey,
      List<EquipmentDao.IncreaseStatus> increaseStatusList) {
    packetWriter
        .fieldTag(increaseStatusesKey)
        .fieldTag("array")
        .u32((long) increaseStatusList.size());

    for (int index = 0; index < increaseStatusList.size(); index++) {
      EquipmentDao.IncreaseStatus increaseStatus = increaseStatusList.get(index);
      if (increaseStatus.id() == null
          || increaseStatus.id().isBlank()
          || increaseStatus.increaseType() == null
          || increaseStatus.increaseType().isBlank()
          || !Float.isFinite(increaseStatus.value())
          || !Float.isFinite(increaseStatus.relativeRate())) {
        throw new IllegalArgumentException("Invalid package IncreaseStatus");
      }

      packetWriter
          .fieldTag("item_" + index)
          .fieldTag("Apple::IncreaseStatus")
          .bytes(RoleListBuilder.wstr(increaseStatus.id()))
          .bytes(RoleListBuilder.wstr(increaseStatus.increaseType()))
          .f32(increaseStatus.value())
          .f32(increaseStatus.relativeRate());
    }
  }

  public static record Request(
      String item,
      String require,
      Map<String, Integer> selected,
      int count,
      int tab,
      int slot,
      boolean cash) {}
}
