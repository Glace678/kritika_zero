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
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.feature.BaseStatusPersistence.BaseStatusState;
import org.jfzr.feature.BaseStatusPersistence.OwnedEquipment;
import org.jfzr.feature.BaseStatusXmlCatalog.BaseStatusCatalog;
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
      String statusId, float value, long blockExpirationMs, boolean goldSpent) {}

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
    BaseStatusCatalog baseCatalog = BaseStatusXmlCatalog.loadBaseStatusCatalog(stateDao.database());
    if (req == null || baseCatalog.isEmpty() || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    BaseStatusSchema.ensureBaseStatusSchema(stateDao);
    long nowMs = System.currentTimeMillis();
    try {
      MutationResult result =
          stateDao.runAtomic(
              true, conn -> executeIncreaseTx(conn, characterId, req, baseCatalog, nowMs));
      overrides.put("Result", 0);
      overrides.put("Value", result.value());
      if (result.goldSpent()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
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
    Map<String, BaseStatusRule> baseRules =
        BaseStatusXmlCatalog.loadBaseStatusCatalog(stateDao.database()).rules();
    Map<String, OverrideRule> overrideRules =
        BaseStatusXmlCatalog.loadOverrideRules(stateDao.database());
    if (req == null || baseRules.isEmpty() || overrideRules.isEmpty() || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    BaseStatusSchema.ensureBaseStatusSchema(stateDao);
    long nowMs = System.currentTimeMillis();
    try {
      MutationResult result =
          stateDao.runAtomic(
              true,
              conn -> executeOverrideTx(conn, characterId, req, baseRules, overrideRules, nowMs));
      overrides.put("Result", 0);
      overrides.put("StatusId", result.statusId());
      overrides.put("Value", result.value());
      if (result.goldSpent()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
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
    Map<String, BaseStatusRule> baseRules =
        BaseStatusXmlCatalog.loadBaseStatusCatalog(stateDao.database()).rules();
    if (req == null || baseRules.isEmpty() || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    BaseStatusRule targetRule = baseRules.get(req.statusId());
    if (targetRule == null || targetRule.cooldownMs() <= 0L) {
      overrides.put("Result", 1);
      return;
    }
    BaseStatusSchema.ensureBaseStatusSchema(stateDao);
    long nowMs = System.currentTimeMillis();
    try {
      MutationResult result =
          stateDao.runAtomic(true, conn -> executeChangeTx(conn, characterId, req, targetRule, nowMs));
      overrides.put("Result", 0);
      overrides.put("ChangedBaseStatusId", result.statusId());
      overrides.put("BlockExpiration", toAppleMicros(result.blockExpirationMs()));
      if (result.goldSpent()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
    }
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
      BaseStatusCatalog baseCatalog,
      long nowMs)
      throws SQLException {
    BaseStatusPersistence.requireStockTables(conn);
    OwnedEquipment owned =
        BaseStatusPersistence.resolveOwnedEquipmentInstance(conn, characterId, req.tab(), req.slot());
    long instanceId = owned.instanceId();
    BaseStatusState current = BaseStatusPersistence.loadState(conn, characterId, instanceId);
    String statusId = resolveCurrentStatusId(current, owned.baseStatusId(), baseCatalog);
    BaseStatusRule rule = baseCatalog.rules().get(statusId);
    if (rule == null) {
      throw new BusinessRejectionException("Base status rule not configured: " + statusId);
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
    BaseStatusPersistence.consumeMaterialById(
        conn, characterId, instanceId, rule.increaseMaterialItemId(), rule.increaseMaterialCount());
    int overridesCount = current != null ? current.overrideCount() : 0;
    long blockExp = current != null ? current.blockExpirationMs() : 0L;
    BaseStatusPersistence.upsertState(
        conn, characterId, instanceId, statusId, nextVal, steps + 1, overridesCount, blockExp, nowMs);
    BaseStatusPersistence.syncInstanceStatus(conn, instanceId, statusId, nextVal);
    return new MutationResult(statusId, nextVal, blockExp, goldSpent);
  }

  private static MutationResult executeOverrideTx(
      Connection conn,
      int characterId,
      OverrideRequest req,
      Map<String, BaseStatusRule> baseRules,
      Map<String, OverrideRule> overrideRules,
      long nowMs)
      throws SQLException {
    BaseStatusPersistence.requireStockTables(conn);
    long instanceId =
        BaseStatusPersistence.resolveOwnedEquipmentInstance(
                conn, characterId, req.targetTab(), req.targetSlot())
            .instanceId();
    String stoneItemId =
        req.stoneItemId() != null && !req.stoneItemId().isBlank()
            ? req.stoneItemId()
            : BaseStatusPersistence.resolveStoneItemIdAtSlot(
                conn, characterId, instanceId, req.stoneTab(), req.stoneSlot());
    OverrideRule overrideRule = overrideRules.get(stoneItemId);
    if (overrideRule == null) {
      throw new BusinessRejectionException("Unknown override stone: " + stoneItemId);
    }
    BaseStatusRule targetBaseRule = baseRules.get(overrideRule.statusId());
    if (targetBaseRule == null) {
      throw new BusinessRejectionException("Override target status not in whitelist");
    }
    float nextVal = Math.min(targetBaseRule.maxValue(), overrideRule.value());
    if (nextVal < overrideRule.minValue() || nextVal > overrideRule.maxValue()) {
      throw new BusinessRejectionException("Override value out of configured bounds");
    }
    boolean goldSpent = BaseStatusPersistence.deductGold(conn, characterId, overrideRule.goldCost());
    if (req.stoneItemId() != null && !req.stoneItemId().isBlank()) {
      BaseStatusPersistence.consumeMaterialById(
          conn, characterId, instanceId, stoneItemId, overrideRule.materialCount());
    } else {
      BaseStatusPersistence.consumeStoneAtSlot(
          conn, characterId, instanceId, req.stoneTab(), req.stoneSlot(),
          stoneItemId, overrideRule.materialCount());
    }
    BaseStatusState current = BaseStatusPersistence.loadState(conn, characterId, instanceId);
    int steps = current != null ? current.increaseSteps() : 0;
    int nextOverrides = (current != null ? current.overrideCount() : 0) + 1;
    long blockExp = current != null ? current.blockExpirationMs() : 0L;
    BaseStatusPersistence.upsertState(
        conn, characterId, instanceId, overrideRule.statusId(), nextVal,
        steps, nextOverrides, blockExp, nowMs);
    BaseStatusPersistence.syncInstanceStatus(conn, instanceId, overrideRule.statusId(), nextVal);
    return new MutationResult(overrideRule.statusId(), nextVal, blockExp, goldSpent);
  }

  private static MutationResult executeChangeTx(
      Connection conn,
      int characterId,
      ChangeRequest req,
      BaseStatusRule targetRule,
      long nowMs)
      throws SQLException {
    BaseStatusPersistence.requireStockTables(conn);
    long instanceId =
        BaseStatusPersistence.resolveOwnedEquipmentInstance(
                conn, characterId, req.targetTab(), req.targetSlot())
            .instanceId();
    BaseStatusState current = BaseStatusPersistence.loadState(conn, characterId, instanceId);
    if (current != null && nowMs < current.blockExpirationMs()) {
      throw new BusinessRejectionException("Base status change cooldown active");
    }
    float nextVal =
        current != null && current.currentValue() > 0f
            ? Math.min(targetRule.maxValue(), Math.max(targetRule.initialValue(), current.currentValue()))
            : targetRule.initialValue();
    boolean goldSpent = BaseStatusPersistence.deductGold(conn, characterId, targetRule.changeGoldCost());
    BaseStatusPersistence.consumeMaterialById(
        conn, characterId, instanceId, targetRule.changeMaterialItemId(), targetRule.changeMaterialCount());
    long nextBlockExp = nowMs + targetRule.cooldownMs();
    int steps = current != null ? current.increaseSteps() : 0;
    int overridesCount = current != null ? current.overrideCount() : 0;
    BaseStatusPersistence.upsertState(
        conn, characterId, instanceId, targetRule.statusId(), nextVal,
        steps, overridesCount, nextBlockExp, nowMs);
    BaseStatusPersistence.syncInstanceStatus(conn, instanceId, targetRule.statusId(), nextVal);
    return new MutationResult(targetRule.statusId(), nextVal, nextBlockExp, goldSpent);
  }

  private static String resolveCurrentStatusId(
      BaseStatusState current, String itemBaseStatusId, BaseStatusCatalog baseCatalog) {
    if (current != null && current.baseStatusId() != null && !current.baseStatusId().isBlank()) {
      return current.baseStatusId();
    }
    Map<String, BaseStatusRule> baseRules = baseCatalog.rules();
    String normalized = itemBaseStatusId != null ? itemBaseStatusId.trim() : "";
    if (!normalized.isEmpty()) {
      if (baseRules.containsKey(normalized)) {
        return normalized;
      }
      String mapped = baseCatalog.detailStatusIds().get(normalized);
      if (mapped != null && baseRules.containsKey(mapped)) {
        return mapped;
      }
      throw new BusinessRejectionException("Unknown equipment base status id: " + normalized);
    }
    if (baseRules.size() == 1) {
      return baseRules.keySet().iterator().next();
    }
    throw new BusinessRejectionException("Missing EquipInfo_BaseStatusId in multi-rule catalog");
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
