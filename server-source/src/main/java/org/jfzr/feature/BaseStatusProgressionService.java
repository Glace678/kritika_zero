// 【模块职责】执行基础属性提升(0x3028)、覆盖(0x3161)与变更(0xEF6B)的外部XML校验、扣费冷却与STATUS终值落盘。
// 【上游入口与下游输出】P12InventoryTransformService 委托调用；单事务更新 p12_base_status_state、扣资源并同步 equipment_instance_status。
// 【线程模型与不变量】先独立提交建表再进入业务事务；绝不直写 kind='BASE'，绝不覆盖他源鉴定词条，缺 XML 即 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动解包或落盘后运行 BaseStatusProgressionRegression、P12AllWavesRegression 与 ZenithLedgerRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.feature.BaseStatusPersistence.BaseStatusState;
import org.jfzr.feature.BaseStatusPersistence.OwnedEquipment;
import org.jfzr.feature.BaseStatusXmlCatalog.BaseStatusRule;
import org.jfzr.feature.BaseStatusXmlCatalog.OverrideRule;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class BaseStatusProgressionService {
  private static final int MAX_VALID_TAB = 255;

  private BaseStatusProgressionService() {}

  private record TargetSlot(int tab, int slot) {}

  private record OverrideRequest(
      int targetTab, int targetSlot, int stoneTab, int stoneSlot, String stoneItemId) {}

  private record ChangeRequest(int targetTab, int targetSlot, String statusId) {}

  private record MutationResult(
      String statusId,
      float value,
      long blockExpirationMs,
      boolean goldSpent,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots,
      long equipStatusRefreshTargetId) {}

  static void handleIncrease(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (isIsolatedCompatibilityMode(stateDao, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    byte[] body = EconomyEnvelope.body(clientSession, packet, 12, 12);
    TargetSlot req = decodeIncreaseRequest(body);
    Map<String, Map<String, BaseStatusRule>> baseRuleCatalog =
        BaseStatusXmlCatalog.loadBaseStatusRules(stateDao.database());
    if (req == null || baseRuleCatalog.isEmpty() || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    BaseStatusSchema.ensureBaseStatusSchema(stateDao);
    long nowMs = System.currentTimeMillis();
    try {
      MutationResult result =
          stateDao.runAtomic(
              true, conn -> executeIncreaseTx(conn, characterId, req, baseRuleCatalog, nowMs));
      overrides.put("Result", 0);
      overrides.put("Value", result.value());
      publishStockSync(overrides, result);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
    }
  }

  static void handleOverride(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (isIsolatedCompatibilityMode(stateDao, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    byte[] body = EconomyEnvelope.body(clientSession, packet, 16, 512);
    OverrideRequest req = decodeOverrideRequest(body);
    Map<String, Map<String, BaseStatusRule>> baseRuleCatalog =
        BaseStatusXmlCatalog.loadBaseStatusRules(stateDao.database());
    Map<String, OverrideRule> overrideRules =
        BaseStatusXmlCatalog.loadOverrideRules(stateDao.database());
    if (req == null || baseRuleCatalog.isEmpty() || overrideRules.isEmpty() || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    BaseStatusSchema.ensureBaseStatusSchema(stateDao);
    long nowMs = System.currentTimeMillis();
    try {
      MutationResult result =
          stateDao.runAtomic(
              true,
              conn ->
                  executeOverrideTx(conn, characterId, req, baseRuleCatalog, overrideRules, nowMs));
      overrides.put("Result", 0);
      overrides.put("StatusId", result.statusId());
      overrides.put("Value", result.value());
      publishStockSync(overrides, result);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
    }
  }

  static void handleChange(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (isIsolatedCompatibilityMode(stateDao, clientSession)) {
      String statusId = P12WireDecoders.tryReadWideStringAt(packet.body(), 12);
      String safeId = statusId.isEmpty() ? "STR" : statusId;
      overrides.put("ChangedBaseStatusId", safeId);
      stateDao.upsertProgressionState(characterId, "base_status_id", safeId, 1);
      return;
    }
    byte[] body = EconomyEnvelope.body(clientSession, packet, 16, 512);
    ChangeRequest req = decodeChangeRequest(body);
    Map<String, Map<String, BaseStatusRule>> baseRuleCatalog =
        BaseStatusXmlCatalog.loadBaseStatusRules(stateDao.database());
    if (req == null || baseRuleCatalog.isEmpty() || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    BaseStatusSchema.ensureBaseStatusSchema(stateDao);
    long nowMs = System.currentTimeMillis();
    try {
      MutationResult result =
          stateDao.runAtomic(
              true, conn -> executeChangeTx(conn, characterId, req, baseRuleCatalog, nowMs));
      overrides.put("Result", 0);
      overrides.put("ChangedBaseStatusId", result.statusId());
      overrides.put("BlockExpiration", toAppleMicros(result.blockExpirationMs()));
      publishStockSync(overrides, result);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
    }
  }

  private static void publishStockSync(Map<String, Object> overrides, MutationResult result) {
    if (result.goldSpent()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (result.syncedSlots() != null && !result.syncedSlots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, result.syncedSlots());
    }
    if (result.equipStatusRefreshTargetId() > 0L) {
      overrides.put(
          P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY,
          result.equipStatusRefreshTargetId());
    }
  }

  private static MutationResult buildMutationResult(
      String statusId,
      float value,
      long blockExpirationMs,
      boolean goldSpent,
      List<P12StockSaveBridge.InventorySlotSync> materialSlots,
      OwnedEquipment target) {
    if (target.equipped()) {
      return new MutationResult(
          statusId, value, blockExpirationMs, goldSpent, materialSlots, target.instanceId());
    }
    LinkedHashSet<P12StockSaveBridge.InventorySlotSync> merged = new LinkedHashSet<>(materialSlots);
    if (target.slotIndex() >= 0) {
      merged.add(new P12StockSaveBridge.InventorySlotSync(target.tab(), target.slotIndex(), 0));
    }
    return new MutationResult(
        statusId, value, blockExpirationMs, goldSpent, List.copyOf(merged), 0L);
  }

  private static boolean isIsolatedCompatibilityMode(P12WaveStateDao stateDao, Session session) {
    if (session == null || session.channel() != null) {
      return false;
    }
    if (stateDao == null || stateDao.database() == null) {
      return true;
    }
    try (Connection conn = stateDao.database().open()) {
      boolean hasChar = TradeModels.tableExists(conn, "game_character");
      boolean hasInv = TradeModels.tableExists(conn, "character_inventory");
      return !hasChar && !hasInv;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect stock tables", failure);
    }
  }

  private static MutationResult executeIncreaseTx(
      Connection conn,
      int characterId,
      TargetSlot req,
      Map<String, Map<String, BaseStatusRule>> baseRuleCatalog,
      long nowMs)
      throws SQLException {
    BaseStatusPersistence.requireStockTables(conn);
    OwnedEquipment target =
        BaseStatusPersistence.resolveOwnedEquipmentInstance(conn, characterId, req.tab(), req.slot());
    Map<String, BaseStatusRule> tierRules =
        requireTierRules(baseRuleCatalog, target.baseStatusGroupId());
    long instanceId = target.instanceId();
    BaseStatusState current = BaseStatusPersistence.loadState(conn, characterId, instanceId);
    String statusId = resolveCurrentStatusId(current, tierRules);
    BaseStatusRule rule = tierRules.get(statusId);
    if (rule == null) {
      throw new BusinessRejectionException("Base status rule not configured for tier: " + statusId);
    }
    int steps = current != null ? current.increaseSteps() : 0;
    if (rule.maxSteps() > 0 && steps >= rule.maxSteps()) {
      throw new BusinessRejectionException("Increase step cap reached");
    }
    float currentVal = current != null ? current.currentValue() : rule.initialValue();
    if (currentVal >= rule.maxValue()) {
      throw new BusinessRejectionException("Increase value cap reached");
    }
    float nextVal = Math.min(rule.maxValue(), currentVal + rule.increaseStep());
    if (nextVal <= currentVal) {
      throw new BusinessRejectionException("No positive increase delta");
    }
    boolean goldSpent = BaseStatusPersistence.deductGold(conn, characterId, rule.increaseGoldCost());
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots =
        BaseStatusPersistence.consumeMaterialById(
            conn, characterId, instanceId, rule.increaseMaterialItemId(), rule.increaseMaterialCount());
    int overridesCount = current != null ? current.overrideCount() : 0;
    long blockExp = current != null ? current.blockExpirationMs() : 0L;
    BaseStatusPersistence.upsertState(
        conn, characterId, instanceId, statusId, nextVal, steps + 1, overridesCount, blockExp, nowMs);
    BaseStatusPersistence.syncInstanceStatus(conn, instanceId, statusId, nextVal);
    return buildMutationResult(statusId, nextVal, blockExp, goldSpent, syncedSlots, target);
  }

  private static MutationResult executeOverrideTx(
      Connection conn,
      int characterId,
      OverrideRequest req,
      Map<String, Map<String, BaseStatusRule>> baseRuleCatalog,
      Map<String, OverrideRule> overrideRules,
      long nowMs)
      throws SQLException {
    BaseStatusPersistence.requireStockTables(conn);
    OwnedEquipment target =
        BaseStatusPersistence.resolveOwnedEquipmentInstance(
            conn, characterId, req.targetTab(), req.targetSlot());
    Map<String, BaseStatusRule> tierRules =
        requireTierRules(baseRuleCatalog, target.baseStatusGroupId());
    long instanceId = target.instanceId();
    String stoneItemId = resolveOverrideStoneId(conn, characterId, instanceId, req);
    OverrideRule overrideRule = overrideRules.get(stoneItemId);
    if (overrideRule == null) {
      throw new BusinessRejectionException("Unknown override stone: " + stoneItemId);
    }
    BaseStatusRule targetBaseRule = tierRules.get(overrideRule.statusId());
    if (targetBaseRule == null) {
      throw new BusinessRejectionException("Override target status not in equipment tier whitelist");
    }
    float nextVal = Math.min(targetBaseRule.maxValue(), overrideRule.value());
    if (nextVal < overrideRule.minValue() || nextVal > overrideRule.maxValue()) {
      throw new BusinessRejectionException("Override value out of configured bounds");
    }
    boolean goldSpent = BaseStatusPersistence.deductGold(conn, characterId, overrideRule.goldCost());
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots =
        consumeOverrideStone(
            conn, characterId, instanceId, req, stoneItemId, overrideRule.materialCount());
    BaseStatusState current = BaseStatusPersistence.loadState(conn, characterId, instanceId);
    int steps = current != null ? current.increaseSteps() : 0;
    int nextOverrides = (current != null ? current.overrideCount() : 0) + 1;
    long blockExp = current != null ? current.blockExpirationMs() : 0L;
    BaseStatusPersistence.upsertState(
        conn, characterId, instanceId, overrideRule.statusId(), nextVal,
        steps, nextOverrides, blockExp, nowMs);
    BaseStatusPersistence.syncInstanceStatus(conn, instanceId, overrideRule.statusId(), nextVal);
    return buildMutationResult(
        overrideRule.statusId(), nextVal, blockExp, goldSpent, syncedSlots, target);
  }

  private static MutationResult executeChangeTx(
      Connection conn,
      int characterId,
      ChangeRequest req,
      Map<String, Map<String, BaseStatusRule>> baseRuleCatalog,
      long nowMs)
      throws SQLException {
    BaseStatusPersistence.requireStockTables(conn);
    OwnedEquipment target =
        BaseStatusPersistence.resolveOwnedEquipmentInstance(
            conn, characterId, req.targetTab(), req.targetSlot());
    Map<String, BaseStatusRule> tierRules =
        requireTierRules(baseRuleCatalog, target.baseStatusGroupId());
    BaseStatusRule targetRule = tierRules.get(req.statusId());
    if (targetRule == null || targetRule.cooldownMs() <= 0L) {
      throw new BusinessRejectionException("Change target status not allowed for equipment tier");
    }
    long instanceId = target.instanceId();
    BaseStatusState current = BaseStatusPersistence.loadState(conn, characterId, instanceId);
    if (current != null && nowMs < current.blockExpirationMs()) {
      throw new BusinessRejectionException("Base status change cooldown active");
    }
    if (targetRule.cooldownMs() <= 0L || nowMs > Long.MAX_VALUE - targetRule.cooldownMs()) {
      throw new BusinessRejectionException("Base status change cooldown overflow");
    }
    if (current != null && targetRule.statusId().equals(current.baseStatusId())) {
      throw new BusinessRejectionException("Base status already active");
    }
    long nextBlockExp = nowMs + targetRule.cooldownMs();
    float nextVal = targetRule.initialValue();
    boolean goldSpent = BaseStatusPersistence.deductGold(conn, characterId, targetRule.changeGoldCost());
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots =
        BaseStatusPersistence.consumeMaterialById(
            conn, characterId, instanceId, targetRule.changeMaterialItemId(), targetRule.changeMaterialCount());
    int steps = 0;
    int overridesCount = current != null ? current.overrideCount() : 0;
    BaseStatusPersistence.upsertState(
        conn, characterId, instanceId, targetRule.statusId(), nextVal,
        steps, overridesCount, nextBlockExp, nowMs);
    BaseStatusPersistence.syncInstanceStatus(conn, instanceId, targetRule.statusId(), nextVal);
    return buildMutationResult(
        targetRule.statusId(), nextVal, nextBlockExp, goldSpent, syncedSlots, target);
  }

  private static Map<String, BaseStatusRule> requireTierRules(
      Map<String, Map<String, BaseStatusRule>> catalog, String baseStatusGroupId) {
    Map<String, BaseStatusRule> tierRules = catalog.get(baseStatusGroupId);
    if (tierRules == null || tierRules.isEmpty()) {
      throw new BusinessRejectionException(
          "Base status tier not configured in catalog: " + baseStatusGroupId);
    }
    return tierRules;
  }

  private static String resolveOverrideStoneId(
      Connection conn, int characterId, long instanceId, OverrideRequest req) throws SQLException {
    if (req.stoneItemId() != null && !req.stoneItemId().isBlank()) {
      return req.stoneItemId();
    }
    return BaseStatusPersistence.resolveStoneItemIdAtSlot(
        conn, characterId, instanceId, req.stoneTab(), req.stoneSlot());
  }

  private static List<P12StockSaveBridge.InventorySlotSync> consumeOverrideStone(
      Connection conn,
      int characterId,
      long instanceId,
      OverrideRequest req,
      String stoneItemId,
      int materialCount)
      throws SQLException {
    if (req.stoneItemId() != null && !req.stoneItemId().isBlank()) {
      return BaseStatusPersistence.consumeMaterialById(
          conn, characterId, instanceId, stoneItemId, materialCount);
    }
    return BaseStatusPersistence.consumeStoneAtSlot(
        conn, characterId, instanceId, req.stoneTab(), req.stoneSlot(), stoneItemId, materialCount);
  }

  private static String resolveCurrentStatusId(
      BaseStatusState current, Map<String, BaseStatusRule> tierRules) {
    if (current != null && current.baseStatusId() != null && !current.baseStatusId().isBlank()) {
      return current.baseStatusId();
    }
    return tierRules.keySet().iterator().next();
  }

  private static long toAppleMicros(long epochMs) {
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }

  private static TargetSlot decodeIncreaseRequest(byte[] body) {
    if (body == null || body.length != 12) {
      return null;
    }
    int tab = P12WireDecoders.readIntAt(body, 6);
    int slot = readI16(body, 10);
    return tab >= 0 && tab <= MAX_VALID_TAB && slot >= 0 ? new TargetSlot(tab, slot) : null;
  }

  private static OverrideRequest decodeOverrideRequest(byte[] body) {
    if (body == null || body.length < 16) {
      return null;
    }
    int targetTab = P12WireDecoders.readIntAt(body, 6);
    int targetSlot = readI16(body, 10);
    if (targetTab < 0 || targetTab > MAX_VALID_TAB || targetSlot < 0) {
      return null;
    }
    if (body.length == 18) {
      int stoneTab = P12WireDecoders.readIntAt(body, 12);
      int stoneSlot = readI16(body, 16);
      if (stoneTab >= 0 && stoneTab <= MAX_VALID_TAB && stoneSlot >= 0) {
        return new OverrideRequest(targetTab, targetSlot, stoneTab, stoneSlot, null);
      }
    }
    if (P12WireDecoders.nextWideStringOffset(body, 12) != body.length) {
      return null;
    }
    String stoneItemId = P12WireDecoders.tryReadWideStringAt(body, 12);
    return stoneItemId.isEmpty() ? null : new OverrideRequest(targetTab, targetSlot, -1, -1, stoneItemId);
  }

  private static ChangeRequest decodeChangeRequest(byte[] body) {
    if (body == null || body.length < 16) {
      return null;
    }
    int targetTab = P12WireDecoders.readIntAt(body, 6);
    int targetSlot = readI16(body, 10);
    if (targetTab < 0 || targetTab > MAX_VALID_TAB || targetSlot < 0) {
      return null;
    }
    if (P12WireDecoders.nextWideStringOffset(body, 12) != body.length) {
      return null;
    }
    String statusId = P12WireDecoders.tryReadWideStringAt(body, 12);
    return statusId.isEmpty() ? null : new ChangeRequest(targetTab, targetSlot, statusId);
  }

  private static int readI16(byte[] body, int offset) {
    return (short) ((body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8));
  }
}
