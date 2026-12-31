/* 【模块职责】提供染色点购买防重放键校验、载荷空值与 CRC-16 尾帧校验及在线城镇存活门禁的无状态只读防线胶囊。
 * 【上游入口与下游输出】供 DyePointService、DyePointCodec 与 PlayerEquipInfoBuilder 在次日合并窗口单行接入，复用 SessionValuesDao 与 NativeRequestEnvelope。
 * 【线程模型与不变量】全静态无状态纯校验，不修改数据库与输入数组；在线城镇存活口径对齐 P12InventoryTransformService.isOnlineTownAlive。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后必须重新编译并运行 L070_DyeReplayAndTownGateFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.util.Arrays;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

/**
 * 零冲突独立防御胶囊：统一覆盖 0xE036 染色点购买幂等防重放、空载荷/CRC-16 尾帧完整性与 0xB566 在线城镇存活门禁。
 */
public final class L070_DyeReplayAndTownGateGuard {
  public static final int OP_DYE_PURCHASE = DyePointCodec.REQUEST;
  public static final int OP_DYE_AVATAR = 0xB566;
  public static final int MAX_DYE_PAYLOAD_BYTES = 2048;

  private static final int PURCHASE_RAW_BYTES = 4;
  private static final int PURCHASE_FRAMED_BYTES = 7;
  private static final int LEGACY_TRAILER_BYTES = 3;
  private static final byte LEGACY_MAGIC_HI = (byte) 0xAA;
  private static final byte LEGACY_MAGIC_LO = (byte) 0x55;

  private L070_DyeReplayAndTownGateGuard() {}

  /** 只读校验结果载体，供调用方分支判断或经 require* 转为 IllegalArgumentException 拒绝。 */
  public record GuardVerdict(boolean allowed, String code, String detail) {
    public static GuardVerdict allow() {
      return new GuardVerdict(true, "OK", "Eligible dye operation");
    }

    public static GuardVerdict reject(String code, String detail) {
      return new GuardVerdict(false, code, detail);
    }
  }

  /**
   * 校验 0xE036 购买会话前置条件并复用 SessionValuesDao.resolveDyeRequestKey 生成 dye-e036 同窗口幂等键。
   */
  public static String resolveValidatedDyeRequestKey(
      CashPointJournal.ReplayKeyWindow window,
      long accountId,
      long characterId,
      long product,
      boolean roleSelected) {
    if (!roleSelected) {
      throw new IllegalArgumentException("ROLE_NOT_SELECTED: Role must be selected to purchase dye");
    }
    if (window == null) {
      throw new IllegalArgumentException("MISSING_REPLAY_WINDOW: ReplayKeyWindow is required");
    }
    if (accountId <= 0L) {
      throw new IllegalArgumentException("INVALID_ACCOUNT_ID: accountId must be positive");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("INVALID_CHARACTER_ID: characterId must be positive");
    }
    if (product <= 0L) {
      throw new IllegalArgumentException("INVALID_PRODUCT_ID: product must be positive");
    }
    String key = SessionValuesDao.resolveDyeRequestKey(window, accountId, characterId, product);
    if (key == null || key.isBlank()) {
      throw new IllegalArgumentException("EMPTY_REPLAY_KEY: Failed to resolve dye request key");
    }
    return key;
  }

  /**
   * 严格解码 0xE036 染色点商品 ID：拦截 null、非法长度、商品 ID 为 0 及 7 字节尾帧 CRC-16 篡改。
   */
  public static long decodePurchaseProductStrict(byte[] payload) {
    if (payload == null) {
      throw new IllegalArgumentException("Missing dye purchase payload");
    }
    byte[] raw;
    if (payload.length == PURCHASE_FRAMED_BYTES) {
      raw =
          NativeRequestEnvelope.payload(
              new Packet(OP_DYE_PURCHASE, payload), PURCHASE_RAW_BYTES, PURCHASE_RAW_BYTES);
    } else if (payload.length == PURCHASE_RAW_BYTES) {
      raw = payload;
    } else {
      throw new IllegalArgumentException("Invalid dye purchase request length: " + payload.length);
    }
    long productId = new PacketReader(raw).u32();
    if (productId == 0L) {
      throw new IllegalArgumentException("Missing dye product");
    }
    return productId;
  }

  /**
   * 校验并剥离 0xB566 染色载荷：限制长度 <= 2048，对末尾 0xAA 0x55 尾帧强制验证 NativeRequestEnvelope CRC-16。
   */
  public static byte[] stripVerifiedDyePayload(byte[] body) {
    if (body == null || body.length > MAX_DYE_PAYLOAD_BYTES) {
      throw new IllegalArgumentException("Missing or oversized dye appearance request");
    }
    if (hasLegacyMagicTrailer(body)) {
      return NativeRequestEnvelope.payload(
          new Packet(OP_DYE_AVATAR, body), 0, MAX_DYE_PAYLOAD_BYTES);
    }
    return Arrays.copyOf(body, body.length);
  }

  /**
   * 对齐 P12InventoryTransformService.isOnlineTownAlive(L209-L217) 校验 0xB566 在线城镇存活门禁。
   */
  public static GuardVerdict verifyTownAliveForDye(
      boolean roleSelected,
      boolean hasNetworkChannel,
      boolean villageEntry,
      int characterId,
      double combatPlayerHp) {
    if (!roleSelected) {
      return GuardVerdict.reject("ROLE_NOT_SELECTED", "No selected role for dye operation");
    }
    if (characterId <= 0) {
      return GuardVerdict.reject("INVALID_CHARACTER_ID", "Invalid characterId=" + characterId);
    }
    if (!hasNetworkChannel) {
      return GuardVerdict.allow();
    }
    if (!villageEntry) {
      return GuardVerdict.reject("NOT_IN_TOWN", "Dye operation requires villageEntry=true");
    }
    if (!Double.isFinite(combatPlayerHp) || combatPlayerHp <= 0.0) {
      return GuardVerdict.reject(
          "CHARACTER_NOT_ALIVE", "Dye operation requires positive combatPlayerHp");
    }
    return GuardVerdict.allow();
  }

  /**
   * 单行热点接线便捷入口：在线城镇存活门禁拒绝时抛出 IllegalArgumentException，复用 DyePointService.apply 失败回执。
   */
  public static void requireTownAliveForDye(
      boolean roleSelected,
      boolean hasNetworkChannel,
      boolean villageEntry,
      int characterId,
      double combatPlayerHp) {
    GuardVerdict verdict =
        verifyTownAliveForDye(
            roleSelected, hasNetworkChannel, villageEntry, characterId, combatPlayerHp);
    if (!verdict.allowed()) {
      throw new IllegalArgumentException(verdict.code() + ": " + verdict.detail());
    }
  }

  private static boolean hasLegacyMagicTrailer(byte[] body) {
    return body.length >= LEGACY_TRAILER_BYTES
        && body[body.length - 2] == LEGACY_MAGIC_HI
        && body[body.length - 1] == LEGACY_MAGIC_LO;
  }
}
