// 【模块职责】实现宝石打孔(0x0459)、升孔(0x8CA4)、镶嵌(0xF1D8)与合成升级(0xCC18)及双孔查询服务。
// 【上游入口与下游输出】P12InventoryTransformService 派发请求；在单 SQLite 事务内更新角色金币、库存与 p12_item_jewel_sockets。
// 【线程模型与不变量】所有真实写经 stateDao.runAtomic 串行执行；协议双孔硬上限 2，缺配或校验失败整事务回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】改后运行 JewelSocketServiceRegression、P12AllWavesRegression 与 ZenithLedgerRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.feature.JewelSocketSchema.InventoryItemRow;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class JewelSocketService {
  public static final int MAX_SOCKETS = 2;
  private static final Logger log = LoggerFactory.getLogger(JewelSocketService.class);

  private JewelSocketService() {}

  public record ItemSocketState(
      int characterId, long itemRowId, int socketCount, String primarySocketShapeId,
      String secondarySocketShapeId, String primaryJewelId, String secondaryJewelId, long updatedAt) {}

  private record SocketOpRequest(
      int equipTab, int equipSlot, int socketIndex, int materialTab, int materialSlot) {}

  private record InsertJewelRequest(
      int equipTab, int equipSlot, int socketIndex, int jewelTab, int jewelSlot) {}

  private record CombineJewelRequest(
      int jewelTab, int jewelSlot, int materialTab, int materialSlot) {}

  private record MutationOutcome(
      long goldCost, List<InventorySlotSync> syncedSlots, boolean equippedTarget) {}

  private record CombineOutcome(
      String outputJewelId, int outputCount, long goldCost, List<InventorySlotSync> syncedSlots) {}

  public static byte[] encodeSocketRequest(
      int equipTab, int equipSlot, int socketIndex, int materialTab, int materialSlot) {
    return new PacketWriter()
        .u32(equipTab).u32(equipSlot).u32(socketIndex).u32(materialTab).u32(materialSlot)
        .toByteArray();
  }

  public static byte[] encodeInsertRequest(
      int equipTab, int equipSlot, int socketIndex, int jewelTab, int jewelSlot) {
    return new PacketWriter()
        .u32(equipTab).u32(equipSlot).u32(socketIndex).u32(jewelTab).u32(jewelSlot)
        .toByteArray();
  }

  public static byte[] encodeCombineRequest(
      int jewelTab, int jewelSlot, int materialTab, int materialSlot) {
    return new PacketWriter()
        .u32(jewelTab).u32(jewelSlot).u32(materialTab).u32(materialSlot)
        .toByteArray();
  }

  public static Optional<ItemSocketState> loadItemSocketState(
      P12WaveStateDao stateDao, int characterId, long itemRowId) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || itemRowId <= 0L) {
      return Optional.empty();
    }
    JewelSocketSchema.ensureJewelSchema(stateDao);
    stateDao.flush();
    try (Connection connection = stateDao.database().open()) {
      return JewelSocketSchema.readSocketState(connection, characterId, itemRowId);
    } catch (SQLException failure) {
      log.warn("Failed to load jewel socket state for item {}: {}", itemRowId, failure.getMessage());
      return Optional.empty();
    }
  }

  public static Map<Long, ItemSocketState> loadCharacterSocketStates(
      Connection connection, int characterId) throws SQLException {
    return JewelSocketSchema.readAllSocketStates(connection, characterId);
  }

  public static Map<Long, ItemSocketState> loadCharacterSocketStates(
      P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0) {
      return Map.of();
    }
    if (stateDao.usesBatchEngine()) {
      stateDao.flush();
    }
    try (Connection connection = stateDao.database().open()) {
      return JewelSocketSchema.readAllSocketStates(connection, characterId);
    } catch (SQLException failure) {
      log.warn("Failed to batch load jewel sockets for character {}: {}", characterId, failure.getMessage());
      return Map.of();
    }
  }

  public static Optional<ItemSocketState> loadItemSocketStateByRowId(
      Connection connection, long itemRowId) throws SQLException {
    return JewelSocketSchema.readSocketStateByRowId(connection, itemRowId);
  }

  public static void makeJewelSocket(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (handleNonStockMode(stateDao, clientSession, packet, overrides, false)) {
      return;
    }
    JewelSocketSchema.ensureJewelSchema(stateDao);
    SocketOpRequest req = decodeSocketRequest(clientSession, packet);
    JewelRuleCatalog.Rules rules = JewelRuleCatalog.current();
    if (req == null || rules.socketRules().isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    executeSimpleMutation(stateDao, overrides, conn -> applyMakeSocketInTx(conn, characterId, req, rules));
  }

  public static void upgradeJewelSocket(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (handleNonStockMode(stateDao, clientSession, packet, overrides, false)) {
      return;
    }
    JewelSocketSchema.ensureJewelSchema(stateDao);
    SocketOpRequest req = decodeSocketRequest(clientSession, packet);
    JewelRuleCatalog.Rules rules = JewelRuleCatalog.current();
    if (req == null || rules.upgradeRules().isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    executeSimpleMutation(stateDao, overrides, conn -> applyUpgradeSocketInTx(conn, characterId, req, rules));
  }

  public static void insertJewelItem(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (handleNonStockMode(stateDao, clientSession, packet, overrides, false)) {
      return;
    }
    JewelSocketSchema.ensureJewelSchema(stateDao);
    InsertJewelRequest req = decodeInsertRequest(clientSession, packet);
    JewelRuleCatalog.Rules rules = JewelRuleCatalog.current();
    if (req == null || rules.jewels().isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    executeSimpleMutation(stateDao, overrides, conn -> applyInsertJewelInTx(conn, characterId, req, rules));
  }

  public static void upgradeJewelItem(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (handleNonStockMode(stateDao, clientSession, packet, overrides, true)) {
      return;
    }
    JewelSocketSchema.ensureJewelSchema(stateDao);
    CombineJewelRequest req = decodeCombineRequest(clientSession, packet);
    JewelRuleCatalog.Rules rules = JewelRuleCatalog.current();
    if (req == null || rules.combineRecipes().isEmpty()) {
      rejectCombine(overrides);
      return;
    }
    try {
      CombineOutcome outcome =
          stateDao.runAtomic(true, conn -> applyCombineInTx(conn, characterId, req, rules));
      publishSync(overrides, outcome.goldCost(), outcome.syncedSlots(), false);
      overrides.put("Result", 0);
      overrides.put("OutputJewelId", outcome.outputJewelId());
      overrides.put("StackCount", (long) outcome.outputCount());
    } catch (BusinessRejectionException rejected) {
      rejectCombine(overrides);
    }
  }

  private static void executeSimpleMutation(
      P12WaveStateDao stateDao, Map<String, Object> overrides,
      P12WaveStateDao.SqlWriteWork<MutationOutcome> work) {
    try {
      MutationOutcome outcome = stateDao.runAtomic(true, work);
      publishSync(overrides, outcome.goldCost(), outcome.syncedSlots(), outcome.equippedTarget());
      overrides.put("Result", 0);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
    }
  }

  private static void publishSync(
      Map<String, Object> overrides,
      long goldCost,
      List<InventorySlotSync> syncedSlots,
      boolean equippedTarget) {
    if (goldCost > 0L) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!syncedSlots.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, syncedSlots);
    }
    if (equippedTarget) {
      overrides.put(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY, Boolean.TRUE);
    }
  }

  private static boolean handleNonStockMode(
      P12WaveStateDao stateDao, Session clientSession, Packet packet,
      Map<String, Object> overrides, boolean isCombine) {
    boolean offline = clientSession == null || clientSession.channel() == null;
    if (stateDao == null || stateDao.database() == null || !hasStockTables(stateDao)) {
      int code = offline && (packet == null || packet.bodyLength() == 0) ? 0 : 1;
      overrides.put("Result", code);
      if (isCombine) {
        overrides.put("OutputJewelId", "");
        overrides.put("StackCount", 0L);
      }
      return true;
    }
    if (!P12StockSaveBridge.isEnabled() || clientSession == null || clientSession.characterId() <= 0) {
      overrides.put("Result", 1);
      if (isCombine) {
        overrides.put("OutputJewelId", "");
        overrides.put("StackCount", 0L);
      }
      return true;
    }
    return false;
  }

  private static boolean hasStockTables(P12WaveStateDao stateDao) {
    return JewelSocketSchema.hasStockTables(stateDao);
  }

  private static MutationOutcome applyMakeSocketInTx(
      Connection conn, int characterId, SocketOpRequest req, JewelRuleCatalog.Rules rules)
      throws SQLException {
    requireStockCharacter(conn, characterId);
    InventoryItemRow equip = loadSingleStackEquipment(conn, characterId, req.equipTab(), req.equipSlot());
    JewelRuleCatalog.SocketRule rule = rules.findSocketRule(equip.itemId(), req.socketIndex());
    if (rule == null) {
      throw new BusinessRejectionException("No socket rule for equipment");
    }
    ItemSocketState current = readOrDefaultState(conn, characterId, equip.id());
    validateMakeSocketTarget(current, req.socketIndex());
    List<InventorySlotSync> synced = consumeOptionalMaterial(conn, characterId, equip.id(),
        req.materialTab(), req.materialSlot(), rule.materialItemId(), rule.materialCount());
    deductGoldIfPositive(conn, characterId, rule.goldCost());
    String primary = req.socketIndex() == 0 ? rule.initialShapeId() : current.primarySocketShapeId();
    String secondary = req.socketIndex() == 1 ? rule.initialShapeId() : current.secondarySocketShapeId();
    JewelSocketSchema.upsertSocketState(conn, characterId, equip.id(), current.socketCount() + 1,
        primary, secondary, current.primaryJewelId(), current.secondaryJewelId());
    boolean equippedTarget = isEquippedInTx(conn, characterId, equip.id());
    return new MutationOutcome(rule.goldCost(), synced, equippedTarget);
  }

  private static MutationOutcome applyUpgradeSocketInTx(
      Connection conn, int characterId, SocketOpRequest req, JewelRuleCatalog.Rules rules)
      throws SQLException {
    requireStockCharacter(conn, characterId);
    InventoryItemRow equip = loadSingleStackEquipment(conn, characterId, req.equipTab(), req.equipSlot());
    ItemSocketState current = readOrDefaultState(conn, characterId, equip.id());
    String currentShape = shapeAt(current, req.socketIndex());
    if (currentShape.isEmpty()) {
      throw new BusinessRejectionException("Socket slot is not opened");
    }
    if (!jewelAt(current, req.socketIndex()).isEmpty()) {
      throw new BusinessRejectionException("Cannot upgrade occupied socket");
    }
    JewelRuleCatalog.SocketUpgradeRule rule = rules.findUpgradeRule(currentShape);
    if (rule == null) {
      throw new BusinessRejectionException("No upgrade rule for socket shape");
    }
    List<InventorySlotSync> synced = consumeOptionalMaterial(conn, characterId, equip.id(),
        req.materialTab(), req.materialSlot(), rule.materialItemId(), rule.materialCount());
    deductGoldIfPositive(conn, characterId, rule.goldCost());
    String primary = req.socketIndex() == 0 ? rule.toShapeId() : current.primarySocketShapeId();
    String secondary = req.socketIndex() == 1 ? rule.toShapeId() : current.secondarySocketShapeId();
    JewelSocketSchema.upsertSocketState(conn, characterId, equip.id(), current.socketCount(),
        primary, secondary, current.primaryJewelId(), current.secondaryJewelId());
    boolean equippedTarget = isEquippedInTx(conn, characterId, equip.id());
    return new MutationOutcome(rule.goldCost(), synced, equippedTarget);
  }

  private static MutationOutcome applyInsertJewelInTx(
      Connection conn, int characterId, InsertJewelRequest req, JewelRuleCatalog.Rules rules)
      throws SQLException {
    requireStockCharacter(conn, characterId);
    InventoryItemRow equip = loadSingleStackEquipment(conn, characterId, req.equipTab(), req.equipSlot());
    InventoryItemRow jewel = JewelSocketSchema.loadOwnedItem(
        conn, characterId, req.jewelTab(), req.jewelSlot(), true, true);
    if (jewel.id() == equip.id()) {
      throw new BusinessRejectionException("Jewel row cannot be target equipment");
    }
    ItemSocketState current = readOrDefaultState(conn, characterId, equip.id());
    if (!jewelAt(current, req.socketIndex()).isEmpty()) {
      throw new BusinessRejectionException("Target socket already contains a jewel");
    }
    String socketShape = shapeAt(current, req.socketIndex());
    JewelRuleCatalog.JewelSpec spec = rules.findJewel(jewel.itemId());
    if (socketShape.isEmpty() || spec == null || !isCompatible(spec, socketShape, equip.itemId())) {
      throw new BusinessRejectionException("Target socket unopened or jewel incompatible");
    }
    JewelSocketSchema.consumeStackAtomic(conn, characterId, jewel.id(), jewel.stackCount(), 1);
    deductGoldIfPositive(conn, characterId, spec.insertGoldCost());
    String primaryJewel = req.socketIndex() == 0 ? jewel.itemId() : current.primaryJewelId();
    String secondaryJewel = req.socketIndex() == 1 ? jewel.itemId() : current.secondaryJewelId();
    JewelSocketSchema.upsertSocketState(conn, characterId, equip.id(), current.socketCount(),
        current.primarySocketShapeId(), current.secondarySocketShapeId(), primaryJewel, secondaryJewel);
    boolean equippedTarget = isEquippedInTx(conn, characterId, equip.id());
    return new MutationOutcome(
        spec.insertGoldCost(),
        List.of(new InventorySlotSync(jewel.tab(), jewel.slotIndex(), 0)),
        equippedTarget);
  }

  private static CombineOutcome applyCombineInTx(
      Connection conn, int characterId, CombineJewelRequest req, JewelRuleCatalog.Rules rules)
      throws SQLException {
    requireStockCharacter(conn, characterId);
    InventoryItemRow input = JewelSocketSchema.loadOwnedItem(
        conn, characterId, req.jewelTab(), req.jewelSlot(), true, true);
    JewelRuleCatalog.CombineRecipe recipe = rules.findCombineRecipe(input.itemId());
    if (recipe == null || input.stackCount() < recipe.inputCount()) {
      throw new BusinessRejectionException("Combine recipe missing or insufficient input jewel");
    }
    List<InventorySlotSync> synced = new ArrayList<>(3);
    consumeCombineInputs(conn, characterId, input, req, recipe, synced);
    deductGoldIfPositive(conn, characterId, recipe.goldCost());
    synced.add(JewelSocketSchema.grantOutputJewelInTx(
        conn, characterId, recipe.outputJewelId(), recipe.outputCount(), recipe.outputTab()));
    return new CombineOutcome(
        recipe.outputJewelId(), recipe.outputCount(), recipe.goldCost(), List.copyOf(synced));
  }

  private static void consumeCombineInputs(
      Connection conn, int characterId, InventoryItemRow input,
      CombineJewelRequest req, JewelRuleCatalog.CombineRecipe recipe,
      List<InventorySlotSync> synced) throws SQLException {
    if (recipe.materialCount() <= 0) {
      JewelSocketSchema.consumeStackAtomic(
          conn, characterId, input.id(), input.stackCount(), recipe.inputCount());
      synced.add(new InventorySlotSync(input.tab(), input.slotIndex(), 0));
      return;
    }
    if (req.materialTab() < 0 || req.materialSlot() < 0) {
      throw new BusinessRejectionException("Missing combine material slot");
    }
    InventoryItemRow mat = JewelSocketSchema.loadOwnedItem(
        conn, characterId, req.materialTab(), req.materialSlot(), true, true);
    if (!recipe.materialItemId().equals(mat.itemId())) {
      throw new BusinessRejectionException("Combine material item mismatch");
    }
    if (mat.id() == input.id()) {
      JewelSocketSchema.consumeStackAtomic(
          conn, characterId, input.id(), input.stackCount(),
          recipe.inputCount() + recipe.materialCount());
      synced.add(new InventorySlotSync(input.tab(), input.slotIndex(), 0));
      return;
    }
    JewelSocketSchema.consumeStackAtomic(
        conn, characterId, input.id(), input.stackCount(), recipe.inputCount());
    synced.add(new InventorySlotSync(input.tab(), input.slotIndex(), 0));
    JewelSocketSchema.consumeStackAtomic(
        conn, characterId, mat.id(), mat.stackCount(), recipe.materialCount());
    synced.add(new InventorySlotSync(mat.tab(), mat.slotIndex(), 0));
  }

  private static List<InventorySlotSync> consumeOptionalMaterial(
      Connection conn, int characterId, long equipRowId, int matTab, int matSlot,
      String expectedItemId, int requiredCount) throws SQLException {
    if (requiredCount <= 0) {
      return List.of();
    }
    if (matTab < 0 || matSlot < 0 || expectedItemId == null || expectedItemId.isEmpty()) {
      throw new BusinessRejectionException("Missing required material slot");
    }
    InventoryItemRow mat = JewelSocketSchema.loadOwnedItem(
        conn, characterId, matTab, matSlot, true);
    if (mat.id() == equipRowId || !expectedItemId.equals(mat.itemId())) {
      throw new BusinessRejectionException("Material item mismatch");
    }
    JewelSocketSchema.consumeStackAtomic(
        conn, characterId, mat.id(), mat.stackCount(), requiredCount);
    return List.of(new InventorySlotSync(mat.tab(), mat.slotIndex(), 0));
  }

  private static ItemSocketState readOrDefaultState(
      Connection conn, int characterId, long itemRowId) throws SQLException {
    return JewelSocketSchema.readSocketState(conn, characterId, itemRowId)
        .orElse(new ItemSocketState(characterId, itemRowId, 0, "", "", "", "", 0L));
  }

  private static void validateMakeSocketTarget(ItemSocketState current, int socketIndex) {
    if (current.socketCount() >= MAX_SOCKETS || !shapeAt(current, socketIndex).isEmpty()) {
      throw new BusinessRejectionException("Socket limit reached or slot already opened");
    }
    if (socketIndex == 1 && current.primarySocketShapeId().isEmpty()) {
      throw new BusinessRejectionException("Primary socket must be opened before secondary");
    }
  }

  private static InventoryItemRow loadSingleStackEquipment(
      Connection conn, int characterId, int equipTab, int equipSlot) throws SQLException {
    InventoryItemRow equip = JewelSocketSchema.loadOwnedItem(conn, characterId, equipTab, equipSlot, false);
    if (equip.stackCount() != 1) {
      throw new BusinessRejectionException("Target equipment must be single-stack");
    }
    return equip;
  }

  private static boolean isEquippedInTx(Connection conn, int characterId, long itemRowId)
      throws SQLException {
    String sql = "SELECT equipped FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, itemRowId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) == 1;
      }
    }
  }

  private static String shapeAt(ItemSocketState state, int socketIndex) {
    return socketIndex == 0 ? state.primarySocketShapeId() : state.secondarySocketShapeId();
  }

  private static String jewelAt(ItemSocketState state, int socketIndex) {
    String jewel = socketIndex == 0 ? state.primaryJewelId() : state.secondaryJewelId();
    return jewel == null ? "" : jewel;
  }

  private static boolean isCompatible(
      JewelRuleCatalog.JewelSpec spec, String socketShape, String equipItemId) {
    if (!spec.compatibleShapes().contains(socketShape)) {
      return false;
    }
    return spec.compatibleEquipIds().isEmpty() || spec.compatibleEquipIds().contains(equipItemId);
  }

  private static void requireStockCharacter(Connection conn, int characterId) throws SQLException {
    if (!StockLedgerRows.hasStockCharacter(conn, characterId)) {
      throw new BusinessRejectionException("Unknown stock character");
    }
  }

  private static void deductGoldIfPositive(Connection conn, int characterId, long goldCost)
      throws SQLException {
    if (goldCost > 0L) {
      StockLedgerRows.adjustCharacterWallet(conn, characterId, -goldCost, 0L);
    }
  }

  private static SocketOpRequest decodeSocketRequest(Session clientSession, Packet packet) {
    byte[] body = packet == null ? null : EconomyEnvelope.body(clientSession, packet, 12, 20);
    if (body == null || (body.length != 12 && body.length != 20)) {
      return null;
    }
    int equipTab = P12WireDecoders.readIntAt(body, 0);
    int equipSlot = P12WireDecoders.readIntAt(body, 4);
    int socketIndex = P12WireDecoders.readIntAt(body, 8);
    int matTab = body.length == 20 ? P12WireDecoders.readIntAt(body, 12) : -1;
    int matSlot = body.length == 20 ? P12WireDecoders.readIntAt(body, 16) : -1;
    if (equipTab < 0 || equipSlot < 0 || socketIndex < 0 || socketIndex >= MAX_SOCKETS
        || matTab < -1 || matSlot < -1) {
      return null;
    }
    return new SocketOpRequest(equipTab, equipSlot, socketIndex, matTab, matSlot);
  }

  private static InsertJewelRequest decodeInsertRequest(Session clientSession, Packet packet) {
    byte[] body = packet == null ? null : EconomyEnvelope.body(clientSession, packet, 20, 20);
    if (body == null || body.length != 20) {
      return null;
    }
    int equipTab = P12WireDecoders.readIntAt(body, 0);
    int equipSlot = P12WireDecoders.readIntAt(body, 4);
    int socketIndex = P12WireDecoders.readIntAt(body, 8);
    int jewelTab = P12WireDecoders.readIntAt(body, 12);
    int jewelSlot = P12WireDecoders.readIntAt(body, 16);
    if (equipTab < 0 || equipSlot < 0 || jewelTab < 0 || jewelSlot < 0
        || socketIndex < 0 || socketIndex >= MAX_SOCKETS) {
      return null;
    }
    return new InsertJewelRequest(equipTab, equipSlot, socketIndex, jewelTab, jewelSlot);
  }

  private static CombineJewelRequest decodeCombineRequest(Session clientSession, Packet packet) {
    byte[] body = packet == null ? null : EconomyEnvelope.body(clientSession, packet, 8, 16);
    if (body == null || (body.length != 8 && body.length != 16)) {
      return null;
    }
    int jewelTab = P12WireDecoders.readIntAt(body, 0);
    int jewelSlot = P12WireDecoders.readIntAt(body, 4);
    int matTab = body.length == 16 ? P12WireDecoders.readIntAt(body, 8) : -1;
    int matSlot = body.length == 16 ? P12WireDecoders.readIntAt(body, 12) : -1;
    if (jewelTab < 0 || jewelSlot < 0 || matTab < -1 || matSlot < -1) {
      return null;
    }
    return new CombineJewelRequest(jewelTab, jewelSlot, matTab, matSlot);
  }

  private static void rejectCombine(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("OutputJewelId", "");
    overrides.put("StackCount", 0L);
  }
}
