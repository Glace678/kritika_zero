// 【模块职责】把 P12 波次业务路由给领域服务及审计。
// 【上游入口与下游输出】P12WaveRouter 提供请求和上下文，再派发动作、经济或社会模块。
// 【线程模型与不变量】处理语义以领域服务为准；路由命中不等于持久化成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】更新分流后核对独立客户端回执与失败不写。

package org.jfzr.feature;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard.VerifiedEnvelope;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Thin Wave 1-5 business logic coordinator delegating to modular domain services.
 *
 * <p>Symbol table:
 * C2S = client-to-server opcode; S2C = server-to-client reply opcode;
 * DAO = SQLite WAL persistence object ({@link P12WaveStateDao});
 * Result = 0 indicates protocol success (verified from capture census).
 */
public final class P12WaveHandlers {
  public static final int OP_ROLL_DICE = P12ProgressionMiscService.OP_ROLL_DICE;
  public static final int OP_TEMP_RESPONSE = P12ProgressionMiscService.OP_TEMP_RESPONSE;
  public static final int OP_SET_SKILL_INFINITE = P12ProgressionMiscService.OP_SET_SKILL_INFINITE;
  public static final int OP_SELECT_CHAOS_DIFFICULTY =
      P12ProgressionMiscService.OP_SELECT_CHAOS_DIFFICULTY;
  public static final int OP_CASH_EXCHANGE_MY_LIST = P12EconomyService.OP_CASH_EXCHANGE_MY_LIST;
  public static final int OP_CASH_EXCHANGE_GOLD_LIST =
      P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST;
  public static final int OP_ADD_FRIEND = P12SocialService.OP_ADD_FRIEND;
  public static final int OP_DELETE_FRIEND = P12SocialService.OP_DELETE_FRIEND;
  public static final int OP_ADD_BLOCKING = P12SocialService.OP_ADD_BLOCKING;
  public static final int OP_DELETE_BLOCKING = P12SocialService.OP_DELETE_BLOCKING;
  public static final int OP_CHANGE_MEMO = P12SocialService.OP_CHANGE_MEMO;
  public static final int OP_UPDATE_FRIEND_OPTION = P12SocialService.OP_UPDATE_FRIEND_OPTION;
  public static final int OP_SET_AGGRO_TARGET = P12ProgressionMiscService.OP_SET_AGGRO_TARGET;
  public static final int OP_CHANGE_SKILL_TAB = P12ProgressionMiscService.OP_CHANGE_SKILL_TAB;
  public static final int OP_SET_ALLOW_DISPLAY_INFO =
      P12ProgressionMiscService.OP_SET_ALLOW_DISPLAY_INFO;
  public static final int OP_SET_ANONYMITY_STATE = P12ProgressionMiscService.OP_SET_ANONYMITY_STATE;
  public static final int OP_UPDATE_CUSTOM_CUT_MENU =
      P12ProgressionMiscService.OP_UPDATE_CUSTOM_CUT_MENU;
  public static final int OP_SCHOOL_ATTENDANCE_V2 =
      P12ProgressionMiscService.OP_SCHOOL_ATTENDANCE_V2;

  private P12WaveHandlers() {}

  public static Map<String, Object> applyBusinessLogic(
      P12WaveStateDao stateDao,
      Session clientSession,
      P12BinaryWireCodec.RouteSchema routeSchema,
      Packet packet) {
    return applyBusinessLogic(null, stateDao, clientSession, routeSchema, packet);
  }

  public static Map<String, Object> applyBusinessLogic(
      GameContext context,
      P12WaveStateDao stateDao,
      Session clientSession,
      P12BinaryWireCodec.RouteSchema routeSchema,
      Packet packet) {
    LinkedHashMap<String, Object> overrides = new LinkedHashMap<>();
    int characterId = Math.max(0, clientSession.characterId());
    populateCommonIdentity(overrides, clientSession);
    if (routeContractAndLucky(stateDao, characterId, clientSession, packet, overrides)) {
      return overrides;
    }
    switch (routeSchema.wave()) {
      case 1 ->
          P12CombatStageService.handleWave1(
              context,
              stateDao,
              characterId,
              clientSession,
              routeSchema.systemName(),
              packet,
              overrides);
      case 2 ->
          P12EconomyService.handleWave2(
              stateDao, characterId, clientSession, routeSchema.systemName(), packet, overrides);
      case 3 ->
          P12SocialService.handleWave3(
              stateDao, characterId, clientSession, routeSchema.systemName(), packet, overrides);
      case 4 ->
          P12ProgressionMiscService.handleWave4(
              stateDao, characterId, clientSession, routeSchema.systemName(), packet, overrides);
      default ->
          P12EventSessionService.handleWave5(
              stateDao, characterId, clientSession, routeSchema.systemName(), packet, overrides);
    }
    return overrides;
  }

  private static boolean routeContractAndLucky(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (!ContractAndLuckyService.supports(opcode)
        || opcode == ContractAndLuckyService.OP_DEADLY_MODE_CHANGE
        || opcode == ContractAndLuckyService.OP_SERVANT_RIDE
        || opcode == ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE
        || opcode == ContractAndLuckyService.OP_DEADLY_FULL_GAUGE) {
      return false;
    }
    if (characterId <= 0 || stateDao == null) {
      overrides.put("Result", 1);
      return true;
    }
    Packet dispatchPacket = packet;
    VerifiedEnvelope envelope = null;
    if (P12EconomyService.isLuckyWriteOpcode(opcode)) {
      envelope = P12EconomyService.verifyLuckyWriteEnvelope(clientSession, opcode, packet);
      if (envelope == null) {
        overrides.put("Result", 1);
        return true;
      }
      dispatchPacket = new Packet(opcode, envelope.payload());
    }
    try {
      var res =
          ContractAndLuckyService.handlePacket(
              stateDao.database(),
              characterId,
              dispatchPacket,
              System.currentTimeMillis() / 1000L,
              envelope);
      overrides.put("Result", res.accepted() ? 0 : 1);
      overrides.putAll(res.fields());
      return true;
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException(
          "ContractAndLuckyService failed for opcode=0x" + Integer.toHexString(opcode), failure);
    }
  }

  static void collectStockSync(
      Map<String, Object> overrides,
      java.util.concurrent.atomic.AtomicBoolean stockWalletDirty,
      java.util.List<FeatureDb.InventoryChange> acquiredItems) {
    collectStockSync(overrides, stockWalletDirty, null, acquiredItems);
  }

  static void collectStockSync(
      Map<String, Object> overrides,
      java.util.concurrent.atomic.AtomicBoolean stockWalletDirty,
      java.util.concurrent.atomic.AtomicBoolean stockCashDirty,
      java.util.List<FeatureDb.InventoryChange> acquiredItems) {
    if (stockWalletDirty != null
        && Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY))) {
      stockWalletDirty.set(true);
    }
    if (stockCashDirty != null
        && Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY))) {
      stockCashDirty.set(true);
    }
    if (acquiredItems != null
        && overrides.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof java.util.List<?> items) {
      for (Object item : items) {
        if (item instanceof FeatureDb.InventoryChange change) {
          acquiredItems.add(change);
        }
      }
    }
  }

  static void syncStockAssets(
      org.jfzr.game.GameContext context,
      Session clientSession,
      boolean goldDirty,
      java.util.List<FeatureDb.InventoryChange> acquiredItems) {
    syncStockAssets(context, clientSession, goldDirty, false, acquiredItems);
  }

  static void syncStockAssets(
      org.jfzr.game.GameContext context,
      Session clientSession,
      boolean goldDirty,
      boolean cashDirty,
      java.util.List<FeatureDb.InventoryChange> acquiredItems) {
    for (FeatureDb.InventoryChange change : acquiredItems) {
      context.sendPacket(clientSession, new Packet(60812, BackpackSender.buildAcquired(change)));
    }
    if (goldDirty) {
      GoldSender.sendVerbatim(context, clientSession);
    }
    if (cashDirty) {
      P12StockSyncSender.sendCashInfo(context, clientSession);
    }
  }

  private static void populateCommonIdentity(
      Map<String, Object> overrides, Session clientSession) {
    String accountName = clientSession.account();
    String safeAccount = accountName == null ? "" : accountName;
    overrides.put("Result", 0);
    overrides.put("PlayerSerial", clientSession.playerSerial());
    overrides.put("RequesterPlayerId", safeAccount);
    overrides.put("RequesterAccountId", safeAccount);
    overrides.put("OidPlayer", (long) Math.max(0, clientSession.characterId()));
  }
}
