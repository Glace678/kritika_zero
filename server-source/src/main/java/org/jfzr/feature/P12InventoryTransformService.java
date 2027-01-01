/* 【模块职责】处理背包、商店与道具请求，批量出售按真实页签、槽和数量结算。
 * 【上游入口与下游输出】P12EconomyService 分发 0xFA1F 至库存事务，0xC452 校验已持有宠物食品后才返回 0xE215。
 * 【线程模型与不变量】网络线程解析完整请求，库存和设置检查交给 WAL；损坏数组不得降级为单槽出售。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增食物先核实静态分类，运行 ZenithLedgerRegression 的误售与异主反例。
 */

package org.jfzr.feature;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Wave 2 domain logic for ItemTransformSystem (25 routes), InventorySystem (45 routes),
 * ShopSystem (3 routes), and BankSystem (1 route).
 *
 * <p>Persists socket/engrave/pet-evolution/status/quickslot/bank state into
 * {@link P12WaveStateDao} and enforces live runtime NPC shop arbitrage checks on shop mutations.
 */
public final class P12InventoryTransformService {
  public static final int OP_UNLOCK_BANK_EXPIRED = 0x2D13;
  public static final int OP_SHOP_TELEPORT_VILLAGE = 0x5C02;
  public static final int OP_SHOP_ADOPT_PET = 0xAFE6;
  public static final int OP_SHOP_SELL_ITEMS = 0xFA1F;
  private static final int TAG_ITEMS = OpcodeHash.hash16("Items");
  private static final int TYPE_SELL_ITEM =
      OpcodeHash.hash16("Apple::Protocol::ToServer::ShopSystem::SellItems::Item");
  private static final int MAX_SELL_BATCH = 256;

  public static final int OP_MAKE_JEWEL_SOCKET = 0x0459;
  public static final int OP_RESTORE_PET_SHAPE = 0x0EC0;
  public static final int OP_STAR_ENGRAVE_PIECE = 0x1BF1;
  public static final int OP_CHANGE_PET_SHAPE = 0x27CF;
  public static final int OP_UPGRADE_JEWEL_SOCKET = 0x8CA4;
  public static final int OP_REFORGE_DICE_WIRE = 0xC843;
  public static final int OP_REFORGE_DICE = 0xC844;
  public static final int OP_UPGRADE_JEWEL_ITEM = 0xCC18;
  public static final int OP_APPLY_CASH_OPTION = 0xD388;
  public static final int OP_STAR_ENGRAVE_LEVELUP = 0xD7DA;
  public static final int OP_INSERT_JEWEL_ITEM = 0xF1D8;
  public static final int OP_EVOLVE_PET = 0xF6D6;
  public static final int OP_TRANSFER_PET_TALENT = 0xF92D;

  public static final int OP_AVATAR_QUICKSLOT_LIST = 0x0F06;
  public static final int OP_SUMMON_NPC_PREPARE = 0x1926;
  public static final int OP_REGIST_AVATAR_QUICKSLOT = 0x2483;
  public static final int OP_INCREASE_BASE_STATUS = 0x3028;
  public static final int OP_OVERRIDE_BASE_STATUS = 0x3161;
  public static final int OP_SUMMON_NPC_BY_ITEM = 0x5018;
  public static final int OP_UNLOCK_EQUIP_SLOT = 0x5722;
  public static final int OP_PLAY_MINI_SLOT_GAME = 0x5D04;
  public static final int OP_ANSWER_QUIZ = 0x6DC1;
  public static final int OP_REQUEST_RENAME = 0x9479;
  public static final int OP_EQUIP_AVATAR_QUICKSLOT = 0x951F;
  public static final int OP_OPEN_QUIZ_BOX = 0x9869;
  public static final int OP_CHANGE_PET_STAT_PCT = 0xB1D5;
  public static final int OP_SET_AUTO_PET_FOOD = 0xC452;
  public static final int OP_OTHER_PLAYER_DETAIL = 0xC7FE;
  public static final int OP_SEND_PARCEL_BOX = 0xC82A;
  public static final int OP_EXP_SUPPORT_ITEM = 0xE1A6;
  public static final int OP_CHANGE_BASE_STATUS = 0xEF6B;
  public static final int OP_CHANGE_EQUIP_NAME = 0xF0A6;

  private P12InventoryTransformService() {}

  public static boolean handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    if ("BankSystem".equals(systemName)) {
      P12TownConvenienceService.handleUnlockBankExpired(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if ("ShopSystem".equals(systemName)) {
      handleShop(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if ("ItemTransformSystem".equals(systemName)) {
      handleItemTransform(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if ("InventorySystem".equals(systemName)) {
      handleInventory(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    return false;
  }

  private static void handleShop(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    boolean shopSafe = P12EconomyService.enforceRuntimeArbitrageGuard(stateDao);
    if (!shopSafe) {
      overrides.put("Result", 1);
      return;
    }
    if (opcode == OP_SHOP_ADOPT_PET) {
      handleShopAdoptPet(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_SHOP_SELL_ITEMS) {
      handleShopSellItems(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_SHOP_TELEPORT_VILLAGE) {
      P12TownConvenienceService.handleShopTeleportVillage(
          stateDao, characterId, clientSession, packet, overrides);
    }
  }

  private static void handleShopAdoptPet(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (!isOnlineTownAlive(clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    byte[] payload = EconomyEnvelope.body(clientSession, packet, 4, 8);
    if (payload == null || (payload.length != 4 && payload.length != 8)) {
      overrides.put("Result", 1);
      return;
    }
    boolean online = clientSession.channel() != null;
    PacketReader reader = new PacketReader(payload);
    String visibleNpc = null;
    int itemHash;
    if (payload.length == 8) {
      int fixedNpcHash = (int) reader.u32();
      itemHash = (int) reader.u32();
      if (online) {
        visibleNpc = clientSession.visibleNpc(fixedNpcHash);
        if (visibleNpc == null) {
          overrides.put("Result", 1);
          return;
        }
      }
    } else {
      itemHash = (int) reader.u32();
    }
    Predicate<String> npcVisible = online && visibleNpc == null ? clientSession::hasQuestNpc : null;
    long tierAttackPower =
        (long) clientSession.actorStatusValues().getOrDefault("TierAttackPower", 0.0).doubleValue();
    P12StockSaveBridge.StockActionResult stock =
        P12StockSaveBridge.adoptPetFromShopAtomic(
            stateDao, characterId, itemHash, visibleNpc, npcVisible, tierAttackPower, online);
    if (!stock.applied()) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, stock.syncedSlots());
    overrides.put("ItemHash", itemHash);
    overrides.put("IsJackpot", stock.secondaryValue() != 0L);
  }

  private static void handleShopSellItems(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (!isOnlineTownAlive(clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    boolean online = clientSession.channel() != null;
    if (online
        && (!P12StockSaveBridge.isEnabled()
            || !P12StockSaveBridge.hasStockOwner(stateDao, characterId))) {
      overrides.put("Result", 1);
      return;
    }
    int minimum = online ? 28 : 4;
    byte[] payload = EconomyEnvelope.body(clientSession, packet, minimum, 12 + MAX_SELL_BATCH * 16);
    DecodedSellItems decoded = decodeSellItemsRequests(payload);
    String visibleNpc = null;
    if (online) {
      visibleNpc = clientSession.visibleNpc(decoded.fixedNpcHash());
      if (visibleNpc == null) {
        overrides.put("Result", 1);
        return;
      }
    }
    P12StockSaveBridge.StockActionResult stock =
        P12TownConvenienceService.sellInventoryItemsAtomic(
            stateDao, characterId, decoded.items(), visibleNpc, online);
    if (!stock.applied()) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, stock.syncedSlots());
  }

  private static boolean isOnlineOrMissing(Session session) {
    return session == null || session.channel() != null;
  }

  private static boolean isOnlineTownAlive(Session session) {
    if (session == null) {
      return false;
    }
    if (session.channel() == null) {
      return true;
    }
    return session.villageEntry() && session.characterId() > 0 && session.combatPlayerHp() > 0.0;
  }

  private static boolean cannotDeliverLiveGrant(Session session, P12StockSaveBridge.StockActionResult stock) {
    if (stock.rejected()) {
      return true;
    }
    return !stock.applied() && session.channel() != null && P12StockSaveBridge.isEnabled();
  }

  private static boolean isTownAliveItemTransform(int opcode) {
    return opcode == OP_REFORGE_DICE
        || opcode == OP_REFORGE_DICE_WIRE
        || opcode == OP_STAR_ENGRAVE_PIECE
        || opcode == OP_STAR_ENGRAVE_LEVELUP
        || opcode == OP_MAKE_JEWEL_SOCKET
        || opcode == OP_UPGRADE_JEWEL_SOCKET
        || opcode == OP_INSERT_JEWEL_ITEM;
  }

  private static void handleItemTransform(P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (isTownAliveItemTransform(opcode) && !isOnlineTownAlive(clientSession)) {
      overrides.put("Result", 1);
      if (opcode == OP_STAR_ENGRAVE_PIECE) {
        overrides.put("IsMakeSuccess", false);
      }
      return;
    }
    if (opcode == OP_REFORGE_DICE || opcode == OP_REFORGE_DICE_WIRE) {
      ReforgeDiceService.handleReforgeDice(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_STAR_ENGRAVE_PIECE) {
      StarEngraveService.makePiece(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_STAR_ENGRAVE_LEVELUP) {
      StarEngraveService.levelUp(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_MAKE_JEWEL_SOCKET) {
      JewelSocketService.makeJewelSocket(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_UPGRADE_JEWEL_SOCKET) {
      JewelSocketService.upgradeJewelSocket(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_INSERT_JEWEL_ITEM) {
      JewelSocketService.insertJewelItem(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_UPGRADE_JEWEL_ITEM) {
      handleUpgradeJewelItem(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_EVOLVE_PET) {
      P12PetTransformBridge.handleEvolvePet(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_TRANSFER_PET_TALENT) {
      P12PetTransformBridge.handleTransferPetTalent(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_RESTORE_PET_SHAPE) {
      P12PetTransformBridge.handleRestorePetShape(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_CHANGE_PET_SHAPE) {
      P12PetTransformBridge.handleChangePetShape(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_APPLY_CASH_OPTION) {
      P12TownConvenienceService.handleApplyCashOption(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (isOnlineOrMissing(clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    String key = "item_transform_" + Integer.toHexString(opcode);
    stateDao.incrementProgressionLevel(characterId, key, "APPLIED", 1);
  }

  private static void handleUpgradeJewelItem(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (isOnlineOrMissing(clientSession)
        && (!isOnlineTownAlive(clientSession) || packet.bodyLength() <= 0)) {
      overrides.put("Result", 1);
      overrides.put("OutputJewelId", "");
      overrides.put("StackCount", 0L);
      return;
    }
    if (packet.bodyLength() > 0) {
      JewelSocketService.upgradeJewelItem(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    P12StockSaveBridge.StockActionResult stock =
        P12StockSaveBridge.upgradeJewelItemAtomic(stateDao, characterId);
    if (cannotDeliverLiveGrant(clientSession, stock)) {
      overrides.put("Result", 1);
      return;
    }
    if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    int tier =
        stock.applied()
            ? (int) stock.secondaryValue()
            : stateDao.incrementProgressionLevel(characterId, "jewel_upgrade_count", "UP", 1);
    overrides.put("OutputJewelId", "Jewel_Tier_" + Math.min(10, tier));
    overrides.put("StackCount", 1L);
  }

  private static void handleInventory(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (handleInventoryQuickSlotsAndStatus(
        stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    if (handleInventorySocialAndPet(
        stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    if (isOnlineOrMissing(clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    stateDao.incrementProgressionLevel(
        characterId, "inventory_op_" + Integer.toHexString(opcode), "OK", 1);
  }

  private static boolean handleInventoryQuickSlotsAndStatus(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_AVATAR_QUICKSLOT_LIST) {
      P12TownConvenienceService.handleAvatarQuickSlotList(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_REGIST_AVATAR_QUICKSLOT) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        overrides.put("Index", 0L);
        return true;
      }
      P12TownConvenienceService.handleRegistAvatarQuickSlot(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_EQUIP_AVATAR_QUICKSLOT) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      P12TownConvenienceService.handleEquipAvatarQuickSlot(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_INCREASE_BASE_STATUS) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      BaseStatusProgressionService.handleIncrease(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_OVERRIDE_BASE_STATUS) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      BaseStatusProgressionService.handleOverride(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_CHANGE_BASE_STATUS) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      BaseStatusProgressionService.handleChange(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_UNLOCK_EQUIP_SLOT) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      EquipSlotUnlockService.handleUnlockEquipSlot(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    return false;
  }

  private static void selectAutoPetFood(P12WaveStateDao stateDao, int characterId,
      Session clientSession, Packet packet, Map<String, Object> overrides) {
    P12PetTransformBridge.handleSetAutoPetFood(
        stateDao, characterId, clientSession, packet, overrides);
  }

  private static boolean handleInventorySocialAndPet(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    String account =
        clientSession == null || clientSession.account() == null ? "" : clientSession.account();
    if (opcode == OP_OTHER_PLAYER_DETAIL) {
      P12TownConvenienceService.handleOtherPlayerDetail(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_SET_AUTO_PET_FOOD) {
      selectAutoPetFood(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_PLAY_MINI_SLOT_GAME) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("ValidateResult", 1);
        overrides.put("Result", 1);
        return true;
      }
      P12TownConvenienceService.handlePlayMiniSlotGame(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_OPEN_QUIZ_BOX) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        overrides.put("QuizId", "");
        overrides.put("IsJackpot", Boolean.FALSE);
        return true;
      }
      P12TownConvenienceService.handleOpenQuizBox(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_ANSWER_QUIZ) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        overrides.put("QuizId", "");
        overrides.put("IsJackpot", Boolean.FALSE);
        return true;
      }
      P12TownConvenienceService.handleAnswerQuiz(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_REQUEST_RENAME) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        overrides.put("AlterationName", "");
        return true;
      }
      P12TownConvenienceService.handleCharacterRename(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_CHANGE_EQUIP_NAME) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("GivenName", "");
        return true;
      }
      P12TownConvenienceService.handleChangeEquipGivenName(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_CHANGE_PET_STAT_PCT) {
      P12PetTransformBridge.handleChangePetStatPct(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_SEND_PARCEL_BOX) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      P12TownConvenienceService.handleSendParcelBox(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_EXP_SUPPORT_ITEM) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      P12TownConvenienceService.handleRequestExpSupportItem(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_SUMMON_NPC_PREPARE) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      P12TownConvenienceService.handleSummonNpcPrepare(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_SUMMON_NPC_BY_ITEM) {
      if (!isOnlineTownAlive(clientSession)) {
        overrides.put("Result", 1);
        return true;
      }
      P12TownConvenienceService.handleSummonNpcByItem(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    return false;
  }

  private record DecodedSellItems(
      int fixedNpcHash, List<P12StockSaveBridge.SellItemRequest> items) {}

  /**
   * Decodes {@code 0xFA1F ShopSystem::SellItems} per {@code JFZR.exe@0x0165D2D0}:
   * {@code FixedNpcHash(u32) + Items(array of SellItems::Item[TabCategory(u32), SlotIndex(u32),
   * Count(i32)])}, with compact 4-byte {@code slotIndex} fallback for legacy synthetic callers.
   */
  private static DecodedSellItems decodeSellItemsRequests(byte[] body) {
    if (body == null || body.length < 4) {
      return new DecodedSellItems(0, List.of());
    }
    if (body.length == 4) {
      return new DecodedSellItems(
          0, List.of(new P12StockSaveBridge.SellItemRequest(-1, P12WireDecoders.readIntAt(body, 0), 0)));
    }
    if (body.length < 28) {
      return new DecodedSellItems(0, List.of());
    }
    PacketReader reader = new PacketReader(body);
    int fixedNpcHash = (int) reader.u32();
    int itemsTag = reader.u16();
    int itemsType = reader.u16();
    if (itemsTag != TAG_ITEMS || itemsType != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      return new DecodedSellItems(0, List.of());
    }
    long count = reader.u32();
    if (count <= 0L || count > MAX_SELL_BATCH || count * 16L != reader.remaining()) {
      return new DecodedSellItems(0, List.of());
    }
    List<P12StockSaveBridge.SellItemRequest> requests = new ArrayList<>((int) count);
    for (int index = 0; index < count; index++) {
      int elemTag = reader.u16();
      int elemType = reader.u16();
      if (elemTag != P12BinaryWireCodec.itemTag16(index) || elemType != TYPE_SELL_ITEM) {
        return new DecodedSellItems(0, List.of());
      }
      int tab = (int) reader.u32();
      int slot = (int) reader.u32();
      int qty = (int) reader.u32();
      if (tab < 0 || slot < 0 || qty <= 0) {
        return new DecodedSellItems(0, List.of());
      }
      requests.add(new P12StockSaveBridge.SellItemRequest(tab, slot, qty));
    }
    return new DecodedSellItems(fixedNpcHash, List.copyOf(requests));
  }
}
