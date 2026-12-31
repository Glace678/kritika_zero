/* 【模块职责】统一 NPC 单卖(0xBE87)与批量卖(0xFA1F)的禁售标志解析、反套利上限校验与部分堆叠同步契约。
 * 【上游入口与下游输出】供 TownShopSync、P12TownConvenienceService、P12ContentCatalogDao 挂载调用，输出布尔判定或 InventorySlotSync。
 * 【线程模型与不变量】无状态纯函数工具类，线程安全；拒绝 false/no/n/0 禁售标志、合成宠物/宝石超上限、售价超买价及非法堆叠扣减。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或规则后须复跑 L066_ShopBuyBackSellFuzzTest 及 6 项既有商店/回购独立回归测试。
 */

package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.OptionalLong;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;

/**
 * Dual-route parity guard unifying {@code 0xBE87} single-sell, {@code 0xFA1F} batch-sell, and
 * catalog fingerprint sellability/anti-arbitrage/stack-sync invariants.
 */
public final class L066_DualRouteShopParityGuard {
  /** Synthetic pet sell ceiling aligned with {@code P12StockSaveBridge.PET_ADOPT_GOLD_COST}. */
  public static final long PET_ADOPT_GOLD_CEILING = 500L;

  /** Synthetic jewel sell ceiling aligned with {@code P12StockSaveBridge.JEWEL_UPGRADE_GOLD_COST}. */
  public static final long JEWEL_UPGRADE_GOLD_CEILING = 250L;

  /**
   * Canonical SQLite fingerprint aggregate for {@code ItemInfo.CanSellTotheShop}, aligned with
   * {@link #isSellableFlag(String)} (including {@code TRIM()} and {@code 'n'}).
   */
  public static final String CAN_SELL_SQL_SUM_EXPR =
      "COALESCE(SUM(CASE WHEN LOWER(TRIM(COALESCE(CanSellTotheShop,''))) "
          + "IN ('false','no','n','0') THEN 0 ELSE 1 END), 0)";

  private static final String PET_ITEM_PREFIX = "P12_Pet_";
  private static final String JEWEL_ITEM_PREFIX = "Jewel_Tier_";
  private static final Set<String> UNSELLABLE_TOKENS = Set.of("false", "no", "n", "0");

  private L066_DualRouteShopParityGuard() {}

  /**
   * Returns {@code true} when {@code CanSellTotheShop} permits selling to an NPC shop.
   * Rejects {@code false}, {@code no}, {@code n}, and {@code 0} (case-insensitive, trimmed).
   */
  public static boolean isSellableFlag(String raw) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    String normalized = raw.trim().toLowerCase(Locale.ROOT);
    return !UNSELLABLE_TOKENS.contains(normalized);
  }

  /**
   * Inverse helper for single-sell callers ({@code TownShopSync.isUnsellableFlag}).
   */
  public static boolean isUnsellableFlag(String raw) {
    return !isSellableFlag(raw);
  }

  /**
   * Blocks synthetic pet ({@code P12_Pet_*}) and jewel ({@code Jewel_Tier_*}) sell arbitrage
   * across both {@code 0xBE87} and {@code 0xFA1F}.
   */
  public static void enforceAntiArbitrageCeiling(String itemId, long unitPrice) {
    if (itemId == null) {
      return;
    }
    if (itemId.startsWith(PET_ITEM_PREFIX) && unitPrice > PET_ADOPT_GOLD_CEILING) {
      throw new BusinessRejectionException("Synthetic pet sell arbitrage blocked: " + itemId);
    }
    if (itemId.startsWith(JEWEL_ITEM_PREFIX) && unitPrice > JEWEL_UPGRADE_GOLD_CEILING) {
      throw new BusinessRejectionException("Synthetic jewel sell arbitrage blocked: " + itemId);
    }
  }

  /**
   * Enforces positive sell price, synthetic pet/jewel anti-arbitrage ceilings, and the shop
   * minimum buy-price floor in one authoritative check.
   */
  public static void enforceUnifiedAntiArbitrage(
      String itemId, long unitPrice, OptionalLong minUnitBuyGold) {
    if (unitPrice <= 0L) {
      throw new BusinessRejectionException("Non-positive sell price rejected");
    }
    enforceAntiArbitrageCeiling(itemId, unitPrice);
    if (minUnitBuyGold != null
        && minUnitBuyGold.isPresent()
        && unitPrice > minUnitBuyGold.getAsLong()) {
      throw new BusinessRejectionException("Sell price exceeds shop buy price");
    }
  }

  /**
   * Computes exact post-sale remaining stack count for {@link InventorySlotSync}, preventing
   * hardcoded-zero client desynchronization on partial stack sales.
   */
  public static int safeRemainingStack(int beforeStack, int soldCount) {
    if (beforeStack <= 0 || soldCount <= 0 || soldCount > beforeStack) {
      throw new BusinessRejectionException(
          "Invalid stack deduction: before=" + beforeStack + ", sold=" + soldCount);
    }
    return beforeStack - soldCount;
  }

  /**
   * Constructs an {@link InventorySlotSync} with the exact remaining stack count.
   */
  public static InventorySlotSync buildSlotSync(
      int tab, int slotIndex, int beforeStack, int soldCount) {
    if (tab < 0 || slotIndex < 0) {
      throw new BusinessRejectionException(
          "Invalid inventory slot coordinates: tab=" + tab + ", slot=" + slotIndex);
    }
    return new InventorySlotSync(tab, slotIndex, safeRemainingStack(beforeStack, soldCount));
  }
}
