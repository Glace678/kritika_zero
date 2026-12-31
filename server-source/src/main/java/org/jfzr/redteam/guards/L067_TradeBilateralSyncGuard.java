/* 【模块职责】为双人面对面交易全生命周期生成符合线协议的响应字段补全表、双边资产同步标志与对手方 S2C 推送计划。
 * 【上游入口与下游输出】供 P12SocialService.delegateLiveTrade 与 onCharacterDisconnect 一行接入；输出 overrides 与 PeerPushCommand。
 * 【线程模型与不变量】无状态纯函数，返回不可变记录与拷贝映射；SecondConfirm 强制校验 Confirmer/Result/DiaToGive/DiaFee 四字段齐备。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 p12_wire_schemas.tsv:477-483 与 p12_s2c_catalog.tsv:896-904 后运行 TradeEscrowTamperFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;

public final class L067_TradeBilateralSyncGuard {
  public static final int S2C_TRADE_CANCEL = 15596;
  public static final int S2C_TRADE_BEGIN = 21893;
  public static final int S2C_TRADE_BEGIN_RESULT = 26749;
  public static final int S2C_TRADE_PUT_GOLD = 29341;
  public static final int S2C_TRADE_FIRST_CONFIRM = 30206;
  public static final int S2C_TRADE_SECOND_CONFIRM = 45829;
  public static final int S2C_TRADE_PUT_ITEM = P12ConditionalS2cCodec.OP_TRADE_PUT_ITEM;

  public static final String TRADE_INVENTORY_SYNC_FLAG_KEY = "_p12TradeInventorySync";
  public static final String TRADE_BILATERAL_PLAN_KEY = "_p12TradeBilateralSyncPlan";

  private static final long MAX_U32 = 0xFFFF_FFFFL;
  private static final List<String> SECOND_CONFIRM_REQUIRED_FIELDS =
      List.of("Confirmer", "Result", "DiaToGive", "DiaFee");

  private L067_TradeBilateralSyncGuard() {}

  public enum TradeOp {
    BEGIN(P12SocialService.OP_TRADE_BEGIN, S2C_TRADE_BEGIN),
    ANSWER(P12SocialService.OP_TRADE_ANSWER, S2C_TRADE_BEGIN_RESULT),
    PUT_ITEM(P12SocialService.OP_TRADE_PUT_ITEM, S2C_TRADE_PUT_ITEM),
    PUT_GOLD(P12SocialService.OP_TRADE_PUT_GOLD, S2C_TRADE_PUT_GOLD),
    FIRST_CONFIRM(P12SocialService.OP_TRADE_FIRST_CONFIRM, S2C_TRADE_FIRST_CONFIRM),
    SECOND_CONFIRM(P12SocialService.OP_TRADE_SECOND_CONFIRM, S2C_TRADE_SECOND_CONFIRM),
    CANCEL(P12SocialService.OP_TRADE_CANCEL, S2C_TRADE_CANCEL),
    DISCONNECT(0, S2C_TRADE_CANCEL);

    private final int c2sOpcode;
    private final int defaultS2cOpcode;

    TradeOp(int c2sOpcode, int defaultS2cOpcode) {
      this.c2sOpcode = c2sOpcode;
      this.defaultS2cOpcode = defaultS2cOpcode;
    }

    public int c2sOpcode() {
      return c2sOpcode;
    }

    public int defaultS2cOpcode() {
      return defaultS2cOpcode;
    }

    public static TradeOp fromC2sOpcode(int opcode) {
      for (TradeOp op : values()) {
        if (op.c2sOpcode != 0 && op.c2sOpcode == opcode) {
          return op;
        }
      }
      throw new IllegalArgumentException("Unsupported trade C2S opcode: 0x" + Integer.toHexString(opcode));
    }
  }

  public record SyncDirective(boolean needInventorySync, boolean needGoldSync) {
    public static final SyncDirective NONE = new SyncDirective(false, false);
    public static final SyncDirective INVENTORY_ONLY = new SyncDirective(true, false);
    public static final SyncDirective GOLD_ONLY = new SyncDirective(false, true);
    public static final SyncDirective BOTH = new SyncDirective(true, true);
  }

  public record PeerPushCommand(
      long peerCharacterId,
      int s2cOpcode,
      Map<String, Object> payloadFields,
      SyncDirective peerSync) {
    public PeerPushCommand {
      if (peerCharacterId <= 0L) {
        throw new IllegalArgumentException("peerCharacterId must be positive: " + peerCharacterId);
      }
      if (s2cOpcode <= 0) {
        throw new IllegalArgumentException("s2cOpcode must be positive: " + s2cOpcode);
      }
      payloadFields = immutableOrderedMap(payloadFields);
      peerSync = Objects.requireNonNull(peerSync, "peerSync");
    }
  }

  public record BilateralSyncPlan(
      TradeOp operation,
      long actorCharacterId,
      Map<String, Object> actorOverrides,
      SyncDirective actorSync,
      List<PeerPushCommand> peerPushes) {
    public BilateralSyncPlan {
      operation = Objects.requireNonNull(operation, "operation");
      actorOverrides = immutableOrderedMap(actorOverrides);
      actorSync = Objects.requireNonNull(actorSync, "actorSync");
      peerPushes = peerPushes == null ? List.of() : List.copyOf(peerPushes);
    }

    public boolean hasPeerPush() {
      return !peerPushes.isEmpty();
    }
  }

  public static long resolvePeerCharacterId(
      TradeModels.TradeSession session, long actorCharacterId) {
    if (session == null || actorCharacterId <= 0L) {
      return 0L;
    }
    if (session.initiatorId() == actorCharacterId) {
      return Math.max(0L, session.partnerId());
    }
    if (session.partnerId() == actorCharacterId) {
      return Math.max(0L, session.initiatorId());
    }
    return 0L;
  }

  public static BilateralSyncPlan planBegin(
      long actorCharacterId, long peerCharacterId, String requesterName, String targetName) {
    String safeRequester = safeName(requesterName);
    String safeTarget = safeName(targetName);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Requester", safeRequester);
    fields.put("Target", safeTarget);
    List<PeerPushCommand> pushes =
        buildPeerPush(peerCharacterId, S2C_TRADE_BEGIN, fields, SyncDirective.NONE);
    return new BilateralSyncPlan(
        TradeOp.BEGIN, actorCharacterId, fields, SyncDirective.NONE, pushes);
  }

  public static BilateralSyncPlan planAnswer(
      long actorCharacterId, long peerCharacterId, String targetName, boolean accepted) {
    int resultCode = accepted ? 0 : 1;
    int s2cOpcode = accepted ? S2C_TRADE_BEGIN_RESULT : S2C_TRADE_CANCEL;
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", resultCode);
    if (accepted) {
      fields.put("Target", safeName(targetName));
      fields.put("BlockLevel", 0);
      fields.put("IsTargetNewbie", Boolean.FALSE);
    }
    SyncDirective sync = accepted ? SyncDirective.NONE : SyncDirective.BOTH;
    List<PeerPushCommand> pushes = buildPeerPush(peerCharacterId, s2cOpcode, fields, sync);
    return new BilateralSyncPlan(TradeOp.ANSWER, actorCharacterId, fields, sync, pushes);
  }

  public static BilateralSyncPlan planPutItem(
      long actorCharacterId, long peerCharacterId, int tab, int slot, int quantity, long itemUid) {
    if (quantity <= 0) {
      throw new IllegalArgumentException("PutItem quantity must be positive: " + quantity);
    }
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("Tab", tab);
    fields.put("Slot", slot);
    fields.put("Quantity", quantity);
    fields.put("ItemUid", itemUid);
    List<PeerPushCommand> pushes =
        buildPeerPush(peerCharacterId, S2C_TRADE_PUT_ITEM, fields, SyncDirective.INVENTORY_ONLY);
    return new BilateralSyncPlan(
        TradeOp.PUT_ITEM, actorCharacterId, fields, SyncDirective.INVENTORY_ONLY, pushes);
  }

  public static BilateralSyncPlan planPutGold(
      long actorCharacterId, long peerCharacterId, long gold, long dia) {
    if (gold < 0L || dia < 0L) {
      throw new IllegalArgumentException("PutGold amounts must be non-negative");
    }
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("Gold", clampI32(gold));
    fields.put("Dia", clampI32(dia));
    List<PeerPushCommand> pushes =
        buildPeerPush(peerCharacterId, S2C_TRADE_PUT_GOLD, fields, SyncDirective.GOLD_ONLY);
    return new BilateralSyncPlan(
        TradeOp.PUT_GOLD, actorCharacterId, fields, SyncDirective.GOLD_ONLY, pushes);
  }

  public static BilateralSyncPlan planFirstConfirm(
      long actorCharacterId, long peerCharacterId, String confirmerName) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Confirmer", safeName(confirmerName));
    fields.put("Result", 0);
    List<PeerPushCommand> pushes =
        buildPeerPush(peerCharacterId, S2C_TRADE_FIRST_CONFIRM, fields, SyncDirective.NONE);
    return new BilateralSyncPlan(
        TradeOp.FIRST_CONFIRM, actorCharacterId, fields, SyncDirective.NONE, pushes);
  }

  public static BilateralSyncPlan planSecondConfirm(
      long actorCharacterId,
      long peerCharacterId,
      String confirmerName,
      TradeModels.SettlementResult settlement,
      long totalGrossDia) {
    Objects.requireNonNull(settlement, "settlement");
    return planSecondConfirm(
        actorCharacterId, peerCharacterId, confirmerName, totalGrossDia, settlement.diaFee());
  }

  public static BilateralSyncPlan planSecondConfirm(
      long actorCharacterId,
      long peerCharacterId,
      String confirmerName,
      long totalGrossDia,
      long diaFee) {
    if (totalGrossDia < 0L || diaFee < 0L) {
      throw new IllegalArgumentException("Dia values must be non-negative");
    }
    if (diaFee > totalGrossDia) {
      throw new IllegalArgumentException("DiaFee cannot exceed totalGrossDia");
    }
    long diaToGive = totalGrossDia - diaFee;
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Confirmer", safeName(confirmerName));
    fields.put("Result", 0);
    fields.put("DiaToGive", clampU32(diaToGive));
    fields.put("DiaFee", clampU32(diaFee));
    validateSecondConfirmOverrides(fields);
    List<PeerPushCommand> pushes =
        buildPeerPush(peerCharacterId, S2C_TRADE_SECOND_CONFIRM, fields, SyncDirective.BOTH);
    return new BilateralSyncPlan(
        TradeOp.SECOND_CONFIRM, actorCharacterId, fields, SyncDirective.BOTH, pushes);
  }

  public static BilateralSyncPlan planCancel(long actorCharacterId, long peerCharacterId) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    List<PeerPushCommand> pushes =
        buildPeerPush(peerCharacterId, S2C_TRADE_CANCEL, fields, SyncDirective.BOTH);
    return new BilateralSyncPlan(
        TradeOp.CANCEL, actorCharacterId, fields, SyncDirective.BOTH, pushes);
  }

  public static BilateralSyncPlan planDisconnect(long disconnectedCharId, long peerCharacterId) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    List<PeerPushCommand> pushes =
        buildPeerPush(peerCharacterId, S2C_TRADE_CANCEL, fields, SyncDirective.BOTH);
    return new BilateralSyncPlan(
        TradeOp.DISCONNECT, disconnectedCharId, fields, SyncDirective.BOTH, pushes);
  }

  public static void applyToOverrides(BilateralSyncPlan plan, Map<String, Object> overrides) {
    Objects.requireNonNull(plan, "plan");
    Objects.requireNonNull(overrides, "overrides");
    if (plan.operation() == TradeOp.SECOND_CONFIRM) {
      validateSecondConfirmOverrides(plan.actorOverrides());
    }
    overrides.putAll(plan.actorOverrides());
    if (plan.actorSync().needGoldSync()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (plan.actorSync().needInventorySync()) {
      overrides.put(TRADE_INVENTORY_SYNC_FLAG_KEY, Boolean.TRUE);
    }
    overrides.put(TRADE_BILATERAL_PLAN_KEY, plan);
  }

  public static int dispatchPeerPushes(
      BilateralSyncPlan plan, P12SocialService.SocialPacketPusher pusher) {
    if (plan == null || pusher == null || plan.peerPushes().isEmpty()) {
      return 0;
    }
    int sent = 0;
    for (PeerPushCommand push : plan.peerPushes()) {
      if (push.peerCharacterId() <= 0L || push.peerCharacterId() > Integer.MAX_VALUE) {
        continue;
      }
      if (!P12BinaryWireCodec.supportsS2c(push.s2cOpcode())) {
        continue;
      }
      Packet encoded = P12BinaryWireCodec.encodeS2c(push.s2cOpcode(), push.payloadFields());
      pusher.pushToCharacter((int) push.peerCharacterId(), encoded.opcode(), encoded.body());
      sent++;
    }
    return sent;
  }

  public static boolean hasRequiredSecondConfirmFields(Map<String, Object> overrides) {
    if (overrides == null) {
      return false;
    }
    for (String required : SECOND_CONFIRM_REQUIRED_FIELDS) {
      if (!overrides.containsKey(required) || overrides.get(required) == null) {
        return false;
      }
    }
    if (!(overrides.get("Confirmer") instanceof String)) {
      return false;
    }
    return isValidI32(overrides.get("Result"))
        && isValidU32(overrides.get("DiaToGive"))
        && isValidU32(overrides.get("DiaFee"));
  }

  public static void validateSecondConfirmOverrides(Map<String, Object> overrides) {
    if (!hasRequiredSecondConfirmFields(overrides)) {
      throw new IllegalArgumentException(
          "SecondConfirm overrides must contain valid Confirmer, Result, DiaToGive, and DiaFee");
    }
  }

  private static List<PeerPushCommand> buildPeerPush(
      long peerCharacterId, int s2cOpcode, Map<String, Object> fields, SyncDirective peerSync) {
    if (peerCharacterId <= 0L) {
      return List.of();
    }
    return List.of(new PeerPushCommand(peerCharacterId, s2cOpcode, fields, peerSync));
  }

  private static Map<String, Object> immutableOrderedMap(Map<String, Object> source) {
    if (source == null || source.isEmpty()) {
      return Map.of();
    }
    return Collections.unmodifiableMap(new LinkedHashMap<>(source));
  }

  private static String safeName(String name) {
    return name == null ? "" : name.trim();
  }

  private static int clampI32(long value) {
    return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, value));
  }

  private static long clampU32(long value) {
    return Math.min(MAX_U32, Math.max(0L, value));
  }

  private static boolean isValidI32(Object value) {
    if (!(value instanceof Number number)) {
      return false;
    }
    long raw = number.longValue();
    return raw >= Integer.MIN_VALUE && raw <= Integer.MAX_VALUE;
  }

  private static boolean isValidU32(Object value) {
    if (!(value instanceof Number number)) {
      return false;
    }
    long raw = number.longValue();
    return raw >= 0L && raw <= MAX_U32;
  }
}
