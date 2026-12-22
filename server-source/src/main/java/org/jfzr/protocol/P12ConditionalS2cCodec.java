/* 【模块职责】为字段随条件出现的原生下行消息提供专用编解码。
 * 【上游入口与下游输出】P12BinaryWireCodec 把条件包转交本类；例如 0x3EEC 行为或 0x927A 掉落。
 * 【线程模型与不变量】每包单独推进游标，依标志读写字段；不发掉落、不提交技能。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更标志与字段顺序后跑 P12DeepeningRegression 的原生包回读。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Binary-verified encoder/decoder for all 18 remaining non-redline conditional and polymorphic S2C
 * packets extracted directly from {@code bin32/JFZR.exe} Serialize/Deserialize machine code.
 *
 * <p>Covers:
 * <ul>
 *   <li>5 polymorphic ActionSync packets ({@code 0xB308}, {@code 0xF8A2}, {@code 0xD7F6},
 *       {@code 0x66DC}, {@code 0x3EEC}) resolved via vtable {@code slot[0x18]} ({@code 0x149ce60}..
 *       {@code 0x149d010});
 *   <li>11 {@code Apple::Item} 5-bitmask packets ({@code 0x927A}, {@code 0xBD89}, {@code 0x1F93},
 *       {@code 0x2571}, {@code 0x27A1}, {@code 0x84E4}, {@code 0xB257}, {@code 0xE45E},
 *       {@code 0x4838}, {@code 0x0DED}, {@code 0x3985}) via {@link P12ItemWireHelper};
 *   <li>2 complex StageSystem packets ({@code 0x5EEB CreateOtherPlayer} via
 *       {@link RoleOtherPlayerNativeCodec} and {@code 0xAB6C CreateProjectile} via
 *       {@code Apple::Logic::Actor@0x56bf90} + {@link EncryptedStatusNativeCodec}).
 * </ul>
 */
public final class P12ConditionalS2cCodec {
  public static final int OP_PASSIVE_ACTION_SYNC = 0xB308;
  public static final int OP_VILLAGE_ACTION_SYNC = 0xF8A2;
  public static final int OP_INTERNAL_VILLAGE_ACTION_SYNC = 0xD7F6;
  public static final int OP_ACTION_SYNC = 0x66DC;
  public static final int OP_SKILL_ACTION_SYNC = 0x3EEC;

  public static final int OP_DROP_ITEM = 0x927A;
  public static final int OP_CHANGE_BANK_ITEM_LOCK = 0xBD89;
  public static final int OP_CHANGE_EVENT_OPTION_RESULT = 0x1F93;
  public static final int OP_ITEM_UNBIND_RESULT = 0x2571;
  public static final int OP_ADD_ITEM_BONUS_LEVEL_RESULT = 0x27A1;
  public static final int OP_ITEM_INFO_ITEM_SERIAL = 0x84E4;
  public static final int OP_ROLL_DICE = 0xB257;
  public static final int OP_REIDENTIFY_ALL_IN_ONE = 0xE45E;
  public static final int OP_ITEM_COMBINE = 0x4838;
  public static final int OP_ADD_REBUY_LIST = 0x0DED;
  public static final int OP_TRADE_PUT_ITEM = 0x3985;

  public static final int OP_CREATE_OTHER_PLAYER = 0x5EEB;
  public static final int OP_CREATE_PROJECTILE = 0xAB6C;
  public static final int OP_PROJECTILE_HIT = 0xCC65;
  public static final int OP_CHANGE_BUFF_DURATION = 0x7E42;
  private static final int TYPE_HIT_INFO = OpcodeHash.hash16("Apple::Serializable::HitInfo");
  private static final int TYPE_BUFF_DURATION_DATA =
      OpcodeHash.hash16("ChangeBuffDuration::BuffDurationData");

  public static final Set<Integer> SUPPORTED_OPCODES =
      Set.of(
          OP_PASSIVE_ACTION_SYNC,
          OP_VILLAGE_ACTION_SYNC,
          OP_INTERNAL_VILLAGE_ACTION_SYNC,
          OP_ACTION_SYNC,
          OP_SKILL_ACTION_SYNC,
          OP_DROP_ITEM,
          OP_CHANGE_BANK_ITEM_LOCK,
          OP_CHANGE_EVENT_OPTION_RESULT,
          OP_ITEM_UNBIND_RESULT,
          OP_ADD_ITEM_BONUS_LEVEL_RESULT,
          OP_ITEM_INFO_ITEM_SERIAL,
          OP_ROLL_DICE,
          OP_REIDENTIFY_ALL_IN_ONE,
          OP_ITEM_COMBINE,
          OP_ADD_REBUY_LIST,
          OP_TRADE_PUT_ITEM,
          OP_CREATE_OTHER_PLAYER,
          OP_CREATE_PROJECTILE);

  private static final int TYPE_ACTOR = 38995;
  private static final int TYPE_BUFF_CONTAINER = 28627;
  private static final int TYPE_BUFF_INSTANCE = OpcodeHash.hash16("Apple::BuffInstance");
  private static final int TYPE_PAIR = OpcodeHash.hash16("pair");
  private static final int TAG_POSITION = 24010;
  private static final int TAG_DIRECTION = 18081;
  private static final int TAG_SCALE = 47276;
  private static final int TAG_COLLISION_GROUP = 17421;
  private static final int TAG_VILLAGE_ACTION_SYNC = 234;
  private static final int TYPE_VILLAGE_ACTION_SYNC = 0xF8A2;

  private P12ConditionalS2cCodec() {}

  public static boolean supports(int s2cOpcode) {
    return SUPPORTED_OPCODES.contains(s2cOpcode);
  }

  public record ActionSyncData(
      int serial,
      int actionSerial,
      int actionHash,
      boolean existParams,
      Map<String, String> params,
      float posX,
      float posY,
      float posZ,
      short directionX,
      short directionY,
      short movingDirectionX,
      short movingDirectionY,
      float clientAbsoluteTime,
      int randomSeed,
      int prevActionSerial,
      float prevActionPlayTime,
      boolean skipValidation,
      int skillId,
      short skillLevel,
      boolean skipValidationRepeat) {
    public static ActionSyncData passive(
        int serial, int actionSerial, int actionHash, Map<String, String> params) {
      Map<String, String> safe = params == null ? Map.of() : Map.copyOf(params);
      return new ActionSyncData(
          serial, actionSerial, actionHash, !safe.isEmpty(), safe,
          0.0F, 0.0F, 0.0F, (short) 0, (short) 0, (short) 0, (short) 0, 0.0F,
          0, 0, 0.0F, false, 0, (short) 0, false);
    }
  }

  public record BuffInstanceData(
      String buffId,
      int level,
      int serial,
      int casterSerial,
      int casterOwnerSerial,
      int targetSerial,
      long endTimeMicros,
      float duration,
      int randomSeed) {}

  public record ActorData(
      int serial,
      String actionListId,
      String actorId,
      float posX,
      float posY,
      float posZ,
      float dirX,
      float dirY,
      float dirZ,
      float scaleX,
      float scaleY,
      float scaleZ,
      int objectType,
      List<BuffInstanceData> buffs,
      int nextBuffSerial,
      String defaultActionId,
      int randomSeed,
      String team,
      int level,
      int collisionGroup,
      boolean controllable,
      long hp,
      long maxHp,
      boolean dead,
      int mp,
      int maxMp) {
    public static ActorData minimal(int serial, String actorId, int objectType) {
      return new ActorData(
          serial, "", actorId, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F,
          objectType, List.of(), 0, "", 0, "UNKNOWN", 1, 214780095, false, 0L, 0L, false, 0, 0);
    }
  }

  public record DropItemData(
      ActorData actor,
      boolean itemExists,
      int ownerSerial,
      P12ItemWireHelper.ItemData itemInstance,
      int dropNpcRankType) {}

  public record DiceRollEntry(String playerId, int rollValue) {}

  public record RollDiceData(
      List<DiceRollEntry> diceResults,
      P12ItemWireHelper.ItemData itemInfo,
      int winnerSerial,
      boolean specificClassBonusCounted) {}

  public record ItemCombineData(
      int result,
      P12ItemWireHelper.ItemData outputItem,
      long blockExpiration,
      int combineType,
      boolean jackpot,
      P12ItemWireHelper.ItemData bonusItem) {}

  public record BankItemLockData(
      int slot, P12ItemWireHelper.ItemData changedItem, int bankCategory) {}

  public record ItemResultData(
      int result,
      P12ItemWireHelper.ItemData item,
      long blockExpiration,
      int extraInt) {}

  public record ProjectileData(ActorData actor, Map<String, Object> statusBody) {}

  /** Private-server element payload for {@code 0xCC65 ProjectileHit} (outer tags match catalog). */
  public record HitInfoEntry(
      int targetSerial,
      int attackerSerial,
      long damage,
      boolean critical,
      boolean backAttack,
      int hitFlags) {}

  public record ProjectileHitData(List<HitInfoEntry> hits) {}

  /** Private-server element payload for {@code 0x7E42 ChangeBuffDuration} (outer tags match catalog). */
  public record BuffDurationEntry(
      int buffSerial, int buffIdHash, int stacks, float remainingSec, float durationSec) {}

  public record ChangeBuffDurationData(int actorSerial, List<BuffDurationEntry> entries) {}

  private static final int HIT_INFO_ELEMENT_BYTES = 22;
  private static final int BUFF_DURATION_ELEMENT_BYTES = 20;

  public static Packet encodeActionSync(int s2cOpcode, ActionSyncData data) {
    if (data == null) {
      throw new IllegalArgumentException("ActionSyncData must not be null");
    }
    PacketWriter writer = new PacketWriter();
    switch (s2cOpcode) {
      case OP_PASSIVE_ACTION_SYNC -> writePassiveAction(writer, data);
      case OP_VILLAGE_ACTION_SYNC -> writeVillageAction(writer, data);
      case OP_INTERNAL_VILLAGE_ACTION_SYNC -> {
        writer.u16(TAG_VILLAGE_ACTION_SYNC).u16(TYPE_VILLAGE_ACTION_SYNC);
        writeVillageAction(writer, data);
      }
      case OP_ACTION_SYNC -> writeActionTail(writer, data);
      case OP_SKILL_ACTION_SYNC -> writeSkillActionTail(writer, data);
      default -> throw new IllegalArgumentException("Not an ActionSync opcode: " + s2cOpcode);
    }
    return new Packet(s2cOpcode, writer.toByteArray());
  }

  public static ActionSyncData decodeActionSync(int s2cOpcode, byte[] body) {
    PacketReader reader = new PacketReader(body);
    ActionSyncData decoded =
        switch (s2cOpcode) {
          case OP_PASSIVE_ACTION_SYNC -> readPassiveAction(reader);
          case OP_VILLAGE_ACTION_SYNC -> readVillageAction(reader);
          case OP_INTERNAL_VILLAGE_ACTION_SYNC -> {
            P12ItemWireHelper.expectRawHeader(
                reader, TAG_VILLAGE_ACTION_SYNC, TYPE_VILLAGE_ACTION_SYNC);
            yield readVillageAction(reader);
          }
          case OP_ACTION_SYNC -> readActionTail(reader);
          case OP_SKILL_ACTION_SYNC -> readSkillActionTail(reader);
          default -> throw new IllegalArgumentException("Not an ActionSync opcode: " + s2cOpcode);
        };
    expectZeroRemaining(reader, s2cOpcode);
    return decoded;
  }

  public static Packet encodeDropItem(DropItemData data) {
    if (data == null || data.actor() == null) {
      throw new IllegalArgumentException("DropItemData and actor must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.u16(OpcodeHash.hash16("Item")).u16(TYPE_ACTOR);
    writeActorBody(writer, data.actor());
    writer.u8(data.itemExists() ? 1 : 0);
    if (data.itemExists()) {
      writer.u32(Integer.toUnsignedLong(data.ownerSerial()));
      P12ItemWireHelper.writeTaggedItem(writer, "ItemInstance", data.itemInstance());
      writer.u32(Integer.toUnsignedLong(data.dropNpcRankType()));
    }
    return new Packet(OP_DROP_ITEM, writer.toByteArray());
  }

  public static DropItemData decodeDropItem(byte[] body) {
    PacketReader reader = new PacketReader(body);
    P12ItemWireHelper.expectHeader(reader, "Item", TYPE_ACTOR);
    ActorData actor = readActorBody(reader);
    boolean exists = P12ItemWireHelper.readBool(reader);
    int owner = 0;
    P12ItemWireHelper.ItemData item = null;
    int rank = 0;
    if (exists) {
      owner = (int) reader.u32();
      item = P12ItemWireHelper.readTaggedItem(reader, "ItemInstance");
      rank = (int) reader.u32();
    }
    expectZeroRemaining(reader, OP_DROP_ITEM);
    return new DropItemData(actor, exists, owner, item, rank);
  }

  public static Packet encodeChangeBankItemLock(BankItemLockData data) {
    if (data == null) {
      throw new IllegalArgumentException("BankItemLockData must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(data.slot()));
    P12ItemWireHelper.writeTaggedItem(writer, "ChangedItem", data.changedItem());
    writer.u32(Integer.toUnsignedLong(data.bankCategory()));
    return new Packet(OP_CHANGE_BANK_ITEM_LOCK, writer.toByteArray());
  }

  public static BankItemLockData decodeChangeBankItemLock(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int slot = (int) reader.u32();
    P12ItemWireHelper.ItemData item = P12ItemWireHelper.readTaggedItem(reader, "ChangedItem");
    int category = (int) reader.u32();
    expectZeroRemaining(reader, OP_CHANGE_BANK_ITEM_LOCK);
    return new BankItemLockData(slot, item, category);
  }

  public static Packet encodeItemResult(int s2cOpcode, ItemResultData data) {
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

  public static ItemResultData decodeItemResult(int s2cOpcode, byte[] body) {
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
    expectZeroRemaining(reader, s2cOpcode);
    return new ItemResultData(result, item, blockExp, extra);
  }

  public static Packet encodeRollDice(RollDiceData data) {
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

  public static RollDiceData decodeRollDice(byte[] body) {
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
    expectZeroRemaining(reader, OP_ROLL_DICE);
    return new RollDiceData(List.copyOf(entries), itemInfo, winnerSerial, bonus);
  }

  public static Packet encodeItemCombine(ItemCombineData data) {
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

  public static ItemCombineData decodeItemCombine(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    P12ItemWireHelper.ItemData output = P12ItemWireHelper.readTaggedItem(reader, "OutputItem");
    long blockExp = P12ItemWireHelper.readDateTime(reader, "BlockExpiration");
    int combineType = (int) reader.u32();
    boolean jackpot = P12ItemWireHelper.readBool(reader);
    P12ItemWireHelper.ItemData bonus = P12ItemWireHelper.readTaggedItem(reader, "BonusItem");
    expectZeroRemaining(reader, OP_ITEM_COMBINE);
    return new ItemCombineData(result, output, blockExp, combineType, jackpot, bonus);
  }

  public static Packet encodeCreateOtherPlayer(Map<String, Object> playerPayload) {
    return new Packet(OP_CREATE_OTHER_PLAYER, RoleOtherPlayerNativeCodec.encode(playerPayload));
  }

  public static NativeWireCodec.Decoded decodeCreateOtherPlayer(byte[] body) {
    return RoleOtherPlayerNativeCodec.decode(body);
  }

  public static Packet encodeCreateProjectile(ProjectileData data) {
    if (data == null || data.actor() == null) {
      throw new IllegalArgumentException("ProjectileData and actor must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.u16(OpcodeHash.hash16("Projectile")).u16(TYPE_ACTOR);
    writeActorBody(writer, data.actor());
    Map<String, Object> statusWrap;
    if (data.statusBody() == null) {
      statusWrap = EncryptedStatusNativeCodec.business(List.of());
    } else if (data.statusBody().containsKey("Status")) {
      statusWrap = data.statusBody();
    } else {
      statusWrap = Map.of("Status", data.statusBody());
    }
    writer.bytes(EncryptedStatusNativeCodec.encode(statusWrap));
    return new Packet(OP_CREATE_PROJECTILE, writer.toByteArray());
  }

  @SuppressWarnings("unchecked")
  public static ProjectileData decodeCreateProjectile(byte[] body) {
    PacketReader reader = new PacketReader(body);
    P12ItemWireHelper.expectHeader(reader, "Projectile", TYPE_ACTOR);
    ActorData actor = readActorBody(reader);
    EncryptedStatusNativeCodec.Parsed parsed =
        EncryptedStatusNativeCodec.decodePrefix(body, reader.position());
    if (parsed.end() != body.length) {
      throw new IllegalArgumentException(
          "Unread projectile bytes remaining=" + (body.length - parsed.end()));
    }
    Map<String, Object> status = (Map<String, Object>) parsed.values().get("Status");
    return new ProjectileData(actor, status);
  }

  public static Packet encodeProjectileHit(ProjectileHitData data) {
    if (data == null) {
      throw new IllegalArgumentException("ProjectileHitData must not be null");
    }
    List<HitInfoEntry> hits = data.hits() == null ? List.of() : data.hits();
    List<byte[]> items = new ArrayList<>(hits.size());
    for (HitInfoEntry entry : hits) {
      PacketWriter writer = new PacketWriter();
      writer.u32(Integer.toUnsignedLong(entry.targetSerial()));
      writer.u32(Integer.toUnsignedLong(entry.attackerSerial()));
      writer.u64(Math.max(0L, entry.damage()));
      writer.u8(entry.critical() ? 1 : 0);
      writer.u8(entry.backAttack() ? 1 : 0);
      writer.u32(Integer.toUnsignedLong(entry.hitFlags()));
      items.add(writer.toByteArray());
    }
    P12BinaryWireCodec.ContainerPayload payload =
        P12BinaryWireCodec.ContainerPayload.arrayOf(items, TYPE_HIT_INFO);
    return P12BinaryWireCodec.encodeS2c(OP_PROJECTILE_HIT, Map.of("HitInfos", payload));
  }

  public static ProjectileHitData decodeProjectileHit(byte[] body) {
    List<byte[]> rawItems =
        P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_PROJECTILE_HIT, body, HIT_INFO_ELEMENT_BYTES, true);
    List<HitInfoEntry> hits = new ArrayList<>(rawItems.size());
    for (byte[] raw : rawItems) {
      PacketReader reader = new PacketReader(raw);
      int target = (int) reader.u32();
      int attacker = (int) reader.u32();
      long damage = reader.u64();
      boolean crit = P12ItemWireHelper.readBool(reader);
      boolean back = P12ItemWireHelper.readBool(reader);
      int flags = (int) reader.u32();
      hits.add(new HitInfoEntry(target, attacker, damage, crit, back, flags));
    }
    return new ProjectileHitData(List.copyOf(hits));
  }

  public static Packet encodeChangeBuffDuration(ChangeBuffDurationData data) {
    if (data == null) {
      throw new IllegalArgumentException("ChangeBuffDurationData must not be null");
    }
    List<BuffDurationEntry> entries = data.entries() == null ? List.of() : data.entries();
    List<byte[]> items = new ArrayList<>(entries.size());
    for (BuffDurationEntry entry : entries) {
      PacketWriter writer = new PacketWriter();
      writer.u32(Integer.toUnsignedLong(entry.buffSerial()));
      writer.u32(Integer.toUnsignedLong(entry.buffIdHash()));
      writer.u32(Integer.toUnsignedLong(entry.stacks()));
      writer.f32(Math.max(0.0F, entry.remainingSec()));
      writer.f32(Math.max(0.0F, entry.durationSec()));
      items.add(writer.toByteArray());
    }
    P12BinaryWireCodec.ContainerPayload payload =
        P12BinaryWireCodec.ContainerPayload.arrayOf(items, TYPE_BUFF_DURATION_DATA);
    return P12BinaryWireCodec.encodeS2c(
        OP_CHANGE_BUFF_DURATION,
        Map.of(
            "ActorSerial", Integer.toUnsignedLong(data.actorSerial()),
            "BuffDurationDatas", payload));
  }

  public static ChangeBuffDurationData decodeChangeBuffDuration(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int actorSerial = (int) reader.u32();
    int count =
        P12ItemWireHelper.readContainerSize(
            reader, "BuffDurationDatas", P12BinaryWireCodec.ARRAY_TYPE_TAG);
    List<BuffDurationEntry> entries = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      P12ItemWireHelper.expectRawHeader(
          reader, P12BinaryWireCodec.itemTag16(index), TYPE_BUFF_DURATION_DATA);
      int buffSerial = (int) reader.u32();
      int idHash = (int) reader.u32();
      int stacks = (int) reader.u32();
      float rem = P12ItemWireHelper.readF32(reader);
      float dur = P12ItemWireHelper.readF32(reader);
      entries.add(new BuffDurationEntry(buffSerial, idHash, stacks, rem, dur));
    }
    expectZeroRemaining(reader, OP_CHANGE_BUFF_DURATION);
    return new ChangeBuffDurationData(actorSerial, List.copyOf(entries));
  }

  private static void writePassiveAction(PacketWriter writer, ActionSyncData data) {
    writer.u32(Integer.toUnsignedLong(data.serial()));
    writer.u32(Integer.toUnsignedLong(data.actionSerial()));
    writer.u32(Integer.toUnsignedLong(data.actionHash()));
    writer.u8(data.existParams() ? 1 : 0);
    if (data.existParams()) {
      P12ItemWireHelper.writeStringMap(writer, "Params", data.params());
    }
  }

  private static ActionSyncData readPassiveAction(PacketReader reader) {
    int serial = (int) reader.u32();
    int actionSerial = (int) reader.u32();
    int actionHash = (int) reader.u32();
    boolean existParams = P12ItemWireHelper.readBool(reader);
    Map<String, String> params =
        existParams ? P12ItemWireHelper.readStringMap(reader, "Params") : Map.of();
    return new ActionSyncData(
        serial, actionSerial, actionHash, existParams, params,
        0.0F, 0.0F, 0.0F, (short) 0, (short) 0, (short) 0, (short) 0, 0.0F,
        0, 0, 0.0F, false, 0, (short) 0, false);
  }

  private static void writeVillageAction(PacketWriter writer, ActionSyncData data) {
    writePassiveAction(writer, data);
    writer.f32(data.posX()).f32(data.posY()).f32(data.posZ());
    writer.u16(data.directionX() & 0xFFFF).u16(data.directionY() & 0xFFFF);
    writer.u16(data.movingDirectionX() & 0xFFFF).u16(data.movingDirectionY() & 0xFFFF);
    writer.f32(data.clientAbsoluteTime());
  }

  private static ActionSyncData readVillageAction(PacketReader reader) {
    ActionSyncData base = readPassiveAction(reader);
    float posX = P12ItemWireHelper.readF32(reader);
    float posY = P12ItemWireHelper.readF32(reader);
    float posZ = P12ItemWireHelper.readF32(reader);
    short dirX = (short) reader.u16();
    short dirY = (short) reader.u16();
    short movX = (short) reader.u16();
    short movY = (short) reader.u16();
    float absTime = P12ItemWireHelper.readF32(reader);
    return new ActionSyncData(
        base.serial(), base.actionSerial(), base.actionHash(), base.existParams(), base.params(),
        posX, posY, posZ, dirX, dirY, movX, movY, absTime,
        0, 0, 0.0F, false, 0, (short) 0, false);
  }

  private static void writeActionTail(PacketWriter writer, ActionSyncData data) {
    writeVillageAction(writer, data);
    writer.u32(Integer.toUnsignedLong(data.randomSeed()));
    writer.u32(Integer.toUnsignedLong(data.prevActionSerial()));
    writer.f32(data.prevActionPlayTime());
    writer.u8(data.skipValidation() ? 1 : 0);
  }

  private static ActionSyncData readActionTail(PacketReader reader) {
    ActionSyncData base = readVillageAction(reader);
    int seed = (int) reader.u32();
    int prevSerial = (int) reader.u32();
    float prevTime = P12ItemWireHelper.readF32(reader);
    boolean skip = P12ItemWireHelper.readBool(reader);
    return new ActionSyncData(
        base.serial(), base.actionSerial(), base.actionHash(), base.existParams(), base.params(),
        base.posX(), base.posY(), base.posZ(), base.directionX(), base.directionY(),
        base.movingDirectionX(), base.movingDirectionY(), base.clientAbsoluteTime(),
        seed, prevSerial, prevTime, skip, 0, (short) 0, false);
  }

  private static void writeSkillActionTail(PacketWriter writer, ActionSyncData data) {
    writeActionTail(writer, data);
    writer.u32(Integer.toUnsignedLong(data.skillId()));
    writer.u16(data.skillLevel() & 0xFFFF);
    writer.u8(data.skipValidationRepeat() ? 1 : 0);
  }

  private static ActionSyncData readSkillActionTail(PacketReader reader) {
    ActionSyncData base = readActionTail(reader);
    int skillId = (int) reader.u32();
    short skillLevel = (short) reader.u16();
    boolean skipRepeat = P12ItemWireHelper.readBool(reader);
    return new ActionSyncData(
        base.serial(), base.actionSerial(), base.actionHash(), base.existParams(), base.params(),
        base.posX(), base.posY(), base.posZ(), base.directionX(), base.directionY(),
        base.movingDirectionX(), base.movingDirectionY(), base.clientAbsoluteTime(),
        base.randomSeed(), base.prevActionSerial(), base.prevActionPlayTime(), base.skipValidation(),
        skillId, skillLevel, skipRepeat);
  }

  private static void writeActorBody(PacketWriter writer, ActorData actor) {
    writer.u32(Integer.toUnsignedLong(actor.serial()));
    P12ItemWireHelper.writeWstr(writer, actor.actionListId());
    P12ItemWireHelper.writeWstr(writer, actor.actorId());
    writer.u16(TAG_POSITION).f32(actor.posX()).f32(actor.posY()).f32(actor.posZ());
    writer.u16(TAG_DIRECTION).f32(actor.dirX()).f32(actor.dirY()).f32(actor.dirZ());
    writer.u16(TAG_SCALE).f32(actor.scaleX()).f32(actor.scaleY()).f32(actor.scaleZ());
    writer.u32(Integer.toUnsignedLong(actor.objectType()));
    writeBuffContainer(writer, actor.buffs(), actor.nextBuffSerial());
    P12ItemWireHelper.writeWstr(writer, actor.defaultActionId());
    writer.u32(Integer.toUnsignedLong(actor.randomSeed()));
    P12ItemWireHelper.writeWstr(writer, actor.team());
    writer.u32(Integer.toUnsignedLong(actor.level()));
    writer.u16(TAG_COLLISION_GROUP).u32(Integer.toUnsignedLong(actor.collisionGroup()));
    writer.u8(actor.controllable() ? 1 : 0);
    writer.u64(actor.hp()).u64(actor.maxHp());
    writer.u8(actor.dead() ? 1 : 0);
    writer.u32(Integer.toUnsignedLong(actor.mp())).u32(Integer.toUnsignedLong(actor.maxMp()));
  }

  private static ActorData readActorBody(PacketReader reader) {
    int serial = (int) reader.u32();
    String actionListId = P12ItemWireHelper.readWstr(reader);
    String actorId = P12ItemWireHelper.readWstr(reader);
    expectTag(reader, TAG_POSITION);
    float posX = P12ItemWireHelper.readF32(reader);
    float posY = P12ItemWireHelper.readF32(reader);
    float posZ = P12ItemWireHelper.readF32(reader);
    expectTag(reader, TAG_DIRECTION);
    float dirX = P12ItemWireHelper.readF32(reader);
    float dirY = P12ItemWireHelper.readF32(reader);
    float dirZ = P12ItemWireHelper.readF32(reader);
    expectTag(reader, TAG_SCALE);
    float scaleX = P12ItemWireHelper.readF32(reader);
    float scaleY = P12ItemWireHelper.readF32(reader);
    float scaleZ = P12ItemWireHelper.readF32(reader);
    int objectType = (int) reader.u32();
    Map.Entry<List<BuffInstanceData>, Integer> buffPair = readBuffContainer(reader);
    String defaultAction = P12ItemWireHelper.readWstr(reader);
    int seed = (int) reader.u32();
    String team = P12ItemWireHelper.readWstr(reader);
    int level = (int) reader.u32();
    expectTag(reader, TAG_COLLISION_GROUP);
    int collisionGroup = (int) reader.u32();
    boolean controllable = P12ItemWireHelper.readBool(reader);
    long hp = reader.u64();
    long maxHp = reader.u64();
    boolean dead = P12ItemWireHelper.readBool(reader);
    int mp = (int) reader.u32();
    int maxMp = (int) reader.u32();
    return new ActorData(
        serial, actionListId, actorId, posX, posY, posZ, dirX, dirY, dirZ,
        scaleX, scaleY, scaleZ, objectType, buffPair.getKey(), buffPair.getValue(),
        defaultAction, seed, team, level, collisionGroup, controllable, hp, maxHp, dead, mp, maxMp);
  }

  private static void writeBuffContainer(
      PacketWriter writer, List<BuffInstanceData> buffs, int nextSerial) {
    List<BuffInstanceData> list = buffs == null ? List.of() : buffs;
    writer.u16(OpcodeHash.hash16("Buffs")).u16(TYPE_BUFF_CONTAINER);
    writer.u16(OpcodeHash.hash16("List")).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(list.size());
    for (int index = 0; index < list.size(); index++) {
      BuffInstanceData buff = list.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_BUFF_INSTANCE);
      P12ItemWireHelper.writeWstr(writer, buff.buffId());
      writer.u32(Integer.toUnsignedLong(buff.level()));
      writer.u32(Integer.toUnsignedLong(buff.serial()));
      writer.u32(Integer.toUnsignedLong(buff.casterSerial()));
      writer.u32(Integer.toUnsignedLong(buff.casterOwnerSerial()));
      writer.u32(Integer.toUnsignedLong(buff.targetSerial()));
      P12ItemWireHelper.writeDateTime(writer, "EndTime", buff.endTimeMicros());
      writer.f32(buff.duration());
      writer.u32(Integer.toUnsignedLong(buff.randomSeed()));
    }
    writer.u32(Integer.toUnsignedLong(nextSerial));
  }

  private static Map.Entry<List<BuffInstanceData>, Integer> readBuffContainer(PacketReader reader) {
    P12ItemWireHelper.expectHeader(reader, "Buffs", TYPE_BUFF_CONTAINER);
    int count = P12ItemWireHelper.readContainerSize(reader, "List", P12BinaryWireCodec.ARRAY_TYPE_TAG);
    List<BuffInstanceData> buffs = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      P12ItemWireHelper.expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_BUFF_INSTANCE);
      buffs.add(
          new BuffInstanceData(
              P12ItemWireHelper.readWstr(reader),
              (int) reader.u32(),
              (int) reader.u32(),
              (int) reader.u32(),
              (int) reader.u32(),
              (int) reader.u32(),
              P12ItemWireHelper.readDateTime(reader, "EndTime"),
              P12ItemWireHelper.readF32(reader),
              (int) reader.u32()));
    }
    int nextSerial = (int) reader.u32();
    return Map.entry(List.copyOf(buffs), nextSerial);
  }

  private static void expectTag(PacketReader reader, int expectedTag) {
    int actual = reader.u16();
    if (actual != expectedTag) {
      throw new IllegalArgumentException(
          "Property tag mismatch expected=" + expectedTag + " actual=" + actual);
    }
  }

  private static void expectZeroRemaining(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread conditional S2C bytes remaining=" + reader.remaining() + " op=" + opcode);
    }
  }

  /** Helper building a valid minimal {@code CreateOtherPlayer} map for codec testing/broadcast. */
  public static Map<String, Object> minimalOtherPlayerPayload(
      int serial, String actorId, long oidPlayer, String classType, String itemId) {
    LinkedHashMap<String, Object> player = new LinkedHashMap<>();
    player.put("Serial", (long) serial);
    player.put("ActorId", actorId);
    player.put("Position", Map.of("X", 10.0F, "Y", 0.0F, "Z", 20.0F));
    player.put("Direction", Map.of("X", 0.0F, "Z", 1.0F));
    player.put("ObjectType", 1L);
    player.put("Level", 60L);
    player.put("MaxHp", 50000L);
    player.put("MaxMp", 2000L);
    player.put("ClassType", classType);
    player.put("OidPlayer", oidPlayer);
    player.put("PetSerials", List.of());
    player.put("VehicleHash", 0L);
    player.put("VehicleSerial", 0L);
    player.put("CustomizingData", Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L));
    player.put("SelectedTitleIds", List.of());
    player.put("IsOvercome", 0L);
    player.put("TransformNpcHash", 0L);
    List<Map<String, Object>> renderInfos =
        itemId == null || itemId.isEmpty()
            ? List.of()
            : List.of(
                Map.of(
                    "Key", Map.of("Tab", 0L, "Slot", 0L),
                    "Value",
                        Map.ofEntries(
                            Map.entry("ItemId", itemId),
                            Map.entry("OptionId", ""),
                            Map.entry("EnhanceLevel", 9L),
                            Map.entry("Durability", 100.0F),
                            Map.entry("IsVisible", 1L),
                            Map.entry("IsBroken", 0L),
                            Map.entry("GradeId", "RARE"),
                            Map.entry("GivenName", ""),
                            Map.entry("ChannelColors", List.of()),
                            Map.entry("PetInfoId", ""),
                            Map.entry("PetExp", 0L))));
    LinkedHashMap<String, Object> root = new LinkedHashMap<>();
    root.put("Player", player);
    root.put("Status", List.of());
    root.put("MinimumEquipRenderInfos", renderInfos);
    root.put("BenefitType", 0L);
    root.put("IsMembership", 0L);
    root.put("DisableWeaponInVillage", 0L);
    root.put("HiddenEquipments", List.of());
    root.put("SubAvatarSlots", List.of());
    root.put("NameDecoboard", 0L);
    root.put("SpeechBubble", 0L);
    root.put("AvatarSetVisualEffectInfos", List.of());
    root.put("VipStep", 0L);
    root.put("GraduateMentorName", "");
    return root;
  }
}
