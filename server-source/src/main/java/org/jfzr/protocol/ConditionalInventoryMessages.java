// 【模块职责】组织掉落物、仓库锁、装备变更、掷骰与合成结果。
// 【上游入口与下游输出】公开原入口传入正常物品记录，输出消息或原有类型。
// 【线程模型与不变量】逐条处理数据，不直接扣除或发放物品。
// 【安全修改指南（供人类与轻量 AI 阅读）】按不同物品条件比较编码和读回，不能以空结果代替缺失字段。

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ActorData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.BankItemLockData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.DiceRollEntry;
import static org.jfzr.protocol.P12ConditionalS2cCodec.DropItemData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ItemCombineData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ItemResultData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_ADD_ITEM_BONUS_LEVEL_RESULT;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_ADD_REBUY_LIST;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_CHANGE_BANK_ITEM_LOCK;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_CHANGE_EVENT_OPTION_RESULT;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_DROP_ITEM;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_ITEM_COMBINE;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_ITEM_INFO_ITEM_SERIAL;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_ITEM_UNBIND_RESULT;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_ROLL_DICE;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_TRADE_PUT_ITEM;
import static org.jfzr.protocol.P12ConditionalS2cCodec.RollDiceData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_ACTOR;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_PAIR;

final class ConditionalInventoryMessages {
  private ConditionalInventoryMessages() {}

  static Packet encodeDropItem(DropItemData data) {
    if (data == null || data.actor() == null) {
      throw new IllegalArgumentException("DropItemData and actor must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.u16(OpcodeHash.hash16("Item")).u16(TYPE_ACTOR);
    ConditionalActorFields.writeActorBody(writer, data.actor());
    writer.u8(data.itemExists() ? 1 : 0);
    if (data.itemExists()) {
      writer.u32(Integer.toUnsignedLong(data.ownerSerial()));
      P12ItemWireHelper.writeTaggedItem(writer, "ItemInstance", data.itemInstance());
      writer.u32(Integer.toUnsignedLong(data.dropNpcRankType()));
    }
    return new Packet(OP_DROP_ITEM, writer.toByteArray());
  }

  static DropItemData decodeDropItem(byte[] body) {
    PacketReader reader = new PacketReader(body);
    P12ItemWireHelper.expectHeader(reader, "Item", TYPE_ACTOR);
    ActorData actor = ConditionalActorFields.readActorBody(reader);
    boolean exists = P12ItemWireHelper.readBool(reader);
    int owner = 0;
    P12ItemWireHelper.ItemData item = null;
    int rank = 0;
    if (exists) {
      owner = (int) reader.u32();
      item = P12ItemWireHelper.readTaggedItem(reader, "ItemInstance");
      rank = (int) reader.u32();
    }
    ConditionalActorFields.expectZeroRemaining(reader, OP_DROP_ITEM);
    return new DropItemData(actor, exists, owner, item, rank);
  }

  static Packet encodeChangeBankItemLock(BankItemLockData data) {
    if (data == null) {
      throw new IllegalArgumentException("BankItemLockData must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(data.slot()));
    P12ItemWireHelper.writeTaggedItem(writer, "ChangedItem", data.changedItem());
    writer.u32(Integer.toUnsignedLong(data.bankCategory()));
    return new Packet(OP_CHANGE_BANK_ITEM_LOCK, writer.toByteArray());
  }

  static BankItemLockData decodeChangeBankItemLock(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int slot = (int) reader.u32();
    P12ItemWireHelper.ItemData item = P12ItemWireHelper.readTaggedItem(reader, "ChangedItem");
    int category = (int) reader.u32();
    ConditionalActorFields.expectZeroRemaining(reader, OP_CHANGE_BANK_ITEM_LOCK);
    return new BankItemLockData(slot, item, category);
  }

  static Packet encodeItemResult(int s2cOpcode, ItemResultData data) {
    if (data == null) {
      throw new IllegalArgumentException("ItemResultData must not be null");
    }
    PacketWriter writer = new PacketWriter();
    switch (s2cOpcode) {
      case OP_CHANGE_EVENT_OPTION_RESULT, OP_ITEM_UNBIND_RESULT -> {
        writer.u32(Integer.toUnsignedLong(data.result()));
        P12ItemWireHelper.writeTaggedItem(writer, "RequestedItem", data.item());
        P12ItemWireHelper.writeDateTime(writer, "BlockExpiration", data.blockExpiration());
      }
      case OP_ADD_ITEM_BONUS_LEVEL_RESULT, OP_ITEM_INFO_ITEM_SERIAL -> {
        writer.u32(Integer.toUnsignedLong(data.result()));
        P12ItemWireHelper.writeTaggedItem(writer, "RequestedItem", data.item());
      }
      case OP_REIDENTIFY_ALL_IN_ONE -> {
        writer.u32(Integer.toUnsignedLong(data.result()));
        P12ItemWireHelper.writeTaggedItem(writer, "RequestedItem", data.item());
        writer.u32(Integer.toUnsignedLong(data.extraInt()));
      }
      case OP_ADD_REBUY_LIST -> P12ItemWireHelper.writeTaggedItem(writer, "Item", data.item());
      case OP_TRADE_PUT_ITEM -> {
        writer.u32(Integer.toUnsignedLong(data.result()));
        writer.u32(Integer.toUnsignedLong(data.extraInt()));
        P12ItemWireHelper.writeTaggedItem(writer, "TargetItem", data.item());
      }
      default -> throw new IllegalArgumentException("Unsupported item-result S2C: " + s2cOpcode);
    }
    return new Packet(s2cOpcode, writer.toByteArray());
  }

  static ItemResultData decodeItemResult(int s2cOpcode, byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = 0;
    P12ItemWireHelper.ItemData item;
    long blockExp = 0L;
    int extra = 0;
    switch (s2cOpcode) {
      case OP_CHANGE_EVENT_OPTION_RESULT, OP_ITEM_UNBIND_RESULT -> {
        result = (int) reader.u32();
        item = P12ItemWireHelper.readTaggedItem(reader, "RequestedItem");
        blockExp = P12ItemWireHelper.readDateTime(reader, "BlockExpiration");
      }
      case OP_ADD_ITEM_BONUS_LEVEL_RESULT, OP_ITEM_INFO_ITEM_SERIAL -> {
        result = (int) reader.u32();
        item = P12ItemWireHelper.readTaggedItem(reader, "RequestedItem");
      }
      case OP_REIDENTIFY_ALL_IN_ONE -> {
        result = (int) reader.u32();
        item = P12ItemWireHelper.readTaggedItem(reader, "RequestedItem");
        extra = (int) reader.u32();
      }
      case OP_ADD_REBUY_LIST -> item = P12ItemWireHelper.readTaggedItem(reader, "Item");
      case OP_TRADE_PUT_ITEM -> {
        result = (int) reader.u32();
        extra = (int) reader.u32();
        item = P12ItemWireHelper.readTaggedItem(reader, "TargetItem");
      }
      default -> throw new IllegalArgumentException("Unsupported item-result S2C: " + s2cOpcode);
    }
    ConditionalActorFields.expectZeroRemaining(reader, s2cOpcode);
    return new ItemResultData(result, item, blockExp, extra);
  }

  static Packet encodeRollDice(RollDiceData data) {
    if (data == null) {
      throw new IllegalArgumentException("RollDiceData must not be null");
    }
    PacketWriter writer = new PacketWriter();
    List<DiceRollEntry> entries = data.diceResults() == null ? List.of() : data.diceResults();
    writer.u16(OpcodeHash.hash16("DiceResult")).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(entries.size());
    for (int index = 0; index < entries.size(); index++) {
      DiceRollEntry entry = entries.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_PAIR);
      P12ItemWireHelper.writeWstr(writer, entry.playerId());
      writer.u32(Integer.toUnsignedLong(entry.rollValue()));
    }
    P12ItemWireHelper.writeTaggedItem(writer, "ItemInfo", data.itemInfo());
    writer.u32(Integer.toUnsignedLong(data.winnerSerial()));
    writer.u8(data.specificClassBonusCounted() ? 1 : 0);
    return new Packet(OP_ROLL_DICE, writer.toByteArray());
  }

  static RollDiceData decodeRollDice(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int count = P12ItemWireHelper.readContainerSize(reader, "DiceResult", P12BinaryWireCodec.ARRAY_TYPE_TAG);
    List<DiceRollEntry> entries = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      P12ItemWireHelper.expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_PAIR);
      entries.add(new DiceRollEntry(P12ItemWireHelper.readWstr(reader), (int) reader.u32()));
    }
    P12ItemWireHelper.ItemData itemInfo = P12ItemWireHelper.readTaggedItem(reader, "ItemInfo");
    int winnerSerial = (int) reader.u32();
    boolean bonus = P12ItemWireHelper.readBool(reader);
    ConditionalActorFields.expectZeroRemaining(reader, OP_ROLL_DICE);
    return new RollDiceData(List.copyOf(entries), itemInfo, winnerSerial, bonus);
  }

  static Packet encodeItemCombine(ItemCombineData data) {
    if (data == null) {
      throw new IllegalArgumentException("ItemCombineData must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(data.result()));
    P12ItemWireHelper.writeTaggedItem(writer, "OutputItem", data.outputItem());
    P12ItemWireHelper.writeDateTime(writer, "BlockExpiration", data.blockExpiration());
    writer.u32(Integer.toUnsignedLong(data.combineType()));
    writer.u8(data.jackpot() ? 1 : 0);
    P12ItemWireHelper.writeTaggedItem(writer, "BonusItem", data.bonusItem());
    return new Packet(OP_ITEM_COMBINE, writer.toByteArray());
  }

  static ItemCombineData decodeItemCombine(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    P12ItemWireHelper.ItemData output = P12ItemWireHelper.readTaggedItem(reader, "OutputItem");
    long blockExp = P12ItemWireHelper.readDateTime(reader, "BlockExpiration");
    int combineType = (int) reader.u32();
    boolean jackpot = P12ItemWireHelper.readBool(reader);
    P12ItemWireHelper.ItemData bonus = P12ItemWireHelper.readTaggedItem(reader, "BonusItem");
    ConditionalActorFields.expectZeroRemaining(reader, OP_ITEM_COMBINE);
    return new ItemCombineData(result, output, blockExp, combineType, jackpot, bonus);
  }
}
