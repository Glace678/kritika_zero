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
  static final int TYPE_HIT_INFO = OpcodeHash.hash16("Apple::Serializable::HitInfo");
  static final int TYPE_BUFF_DURATION_DATA =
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

  static final int TYPE_ACTOR = 38995;
  static final int TYPE_BUFF_CONTAINER = 28627;
  static final int TYPE_BUFF_INSTANCE = OpcodeHash.hash16("Apple::BuffInstance");
  static final int TYPE_PAIR = OpcodeHash.hash16("pair");
  static final int TAG_POSITION = 24010;
  static final int TAG_DIRECTION = 18081;
  static final int TAG_SCALE = 47276;
  static final int TAG_COLLISION_GROUP = 17421;
  static final int TAG_VILLAGE_ACTION_SYNC = 234;
  static final int TYPE_VILLAGE_ACTION_SYNC = 0xF8A2;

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

  static final int HIT_INFO_ELEMENT_BYTES = 22;
  private static final int BUFF_DURATION_ELEMENT_BYTES = 20;

  public static Packet encodeActionSync(int s2cOpcode, ActionSyncData data) {
    return ConditionalMovementMessages.encodeActionSync(s2cOpcode, data);
  }

  public static ActionSyncData decodeActionSync(int s2cOpcode, byte[] body) {
    return ConditionalMovementMessages.decodeActionSync(s2cOpcode, body);
  }

  public static Packet encodeDropItem(DropItemData data) {
    return ConditionalInventoryMessages.encodeDropItem(data);
  }

  public static DropItemData decodeDropItem(byte[] body) {
    return ConditionalInventoryMessages.decodeDropItem(body);
  }

  public static Packet encodeChangeBankItemLock(BankItemLockData data) {
    return ConditionalInventoryMessages.encodeChangeBankItemLock(data);
  }

  public static BankItemLockData decodeChangeBankItemLock(byte[] body) {
    return ConditionalInventoryMessages.decodeChangeBankItemLock(body);
  }

  public static Packet encodeItemResult(int s2cOpcode, ItemResultData data) {
    return ConditionalInventoryMessages.encodeItemResult(s2cOpcode, data);
  }

  public static ItemResultData decodeItemResult(int s2cOpcode, byte[] body) {
    return ConditionalInventoryMessages.decodeItemResult(s2cOpcode, body);
  }

  public static Packet encodeRollDice(RollDiceData data) {
    return ConditionalInventoryMessages.encodeRollDice(data);
  }

  public static RollDiceData decodeRollDice(byte[] body) {
    return ConditionalInventoryMessages.decodeRollDice(body);
  }

  public static Packet encodeItemCombine(ItemCombineData data) {
    return ConditionalInventoryMessages.encodeItemCombine(data);
  }

  public static ItemCombineData decodeItemCombine(byte[] body) {
    return ConditionalInventoryMessages.decodeItemCombine(body);
  }

  public static Packet encodeCreateOtherPlayer(Map<String, Object> playerPayload) {
    return new Packet(OP_CREATE_OTHER_PLAYER, RoleOtherPlayerNativeCodec.encode(playerPayload));
  }

  public static NativeWireCodec.Decoded decodeCreateOtherPlayer(byte[] body) {
    return RoleOtherPlayerNativeCodec.decode(body);
  }

  public static Packet encodeCreateProjectile(ProjectileData data) {
    return ConditionalEffectMessages.encodeCreateProjectile(data);
  }

  @SuppressWarnings("unchecked")
  public static ProjectileData decodeCreateProjectile(byte[] body) {
    return ConditionalEffectMessages.decodeCreateProjectile(body);
  }

  public static Packet encodeProjectileHit(ProjectileHitData data) {
    return ConditionalEffectMessages.encodeProjectileHit(data);
  }

  public static ProjectileHitData decodeProjectileHit(byte[] body) {
    return ConditionalEffectMessages.decodeProjectileHit(body);
  }

  public static Packet encodeChangeBuffDuration(ChangeBuffDurationData data) {
    return ConditionalEffectMessages.encodeChangeBuffDuration(data);
  }

  public static ChangeBuffDurationData decodeChangeBuffDuration(byte[] body) {
    return ConditionalEffectMessages.decodeChangeBuffDuration(body);
  }

  /** Helper building a valid minimal {@code CreateOtherPlayer} map for codec testing/broadcast. */
  public static Map<String, Object> minimalOtherPlayerPayload(
      int serial, String actorId, long oidPlayer, String classType, String itemId) {
    return minimalOtherPlayerPayload(serial, actorId, oidPlayer, classType, itemId, "");
  }

  /** Helper building a valid minimal {@code CreateOtherPlayer} map with optional equipment GivenName. */
  public static Map<String, Object> minimalOtherPlayerPayload(
      int serial,
      String actorId,
      long oidPlayer,
      String classType,
      String itemId,
      String givenName) {
    String resolvedGivenName = givenName == null ? "" : givenName;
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
                            Map.entry("GivenName", resolvedGivenName),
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
