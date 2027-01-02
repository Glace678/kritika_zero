// 【模块职责】0x4977（OP_CASHSHOP_VIP_BOOST）VIP 加速直购时长权威推导、空包穿透阻断与价时一致性守卫胶囊（L066）。
// 【上游入口与下游输出】供 P12EntitlementCatalogGuard.lookupEntitlementOffer 与 P12EntitlementTransactions.executePurchaseInTx 1 行接线调用，无外部 I/O 副作用。
// 【线程模型与不变量】纯无状态静态方法、线程安全；直购 3/7/14 天白名单严格绑定 150 点券/天，空包或非法 OID 一律 fail-closed 抛 BusinessRejectionException。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅依赖 JDK 21 与 BusinessRejectionException，修改后以 L066_VipBoostArbitrageFuzzTest 验证。
package org.jfzr.redteam.guards;

import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * VIP 加速时长守卫（L066）：防止 {@code 0x4977} 空包或 {@code oidProduct <= 0} 穿透至官方 3 天直购档位
 * {@code 104100401}（450 点券）却按旧表默认 30 天发放时长，形成 10 倍时长经济套利。
 */
public final class L066_VipBoostDurationGuard {
  public static final int OP_CASHSHOP_VIP_BOOST = 0x4977;
  public static final long DAY_MS = 86_400_000L;
  public static final long POINTS_PER_DAY = 150L;

  public static final long OID_VIP_BOOST_3D = 104_100_401L;
  public static final long OID_VIP_BOOST_7D = 104_100_402L;
  public static final long OID_VIP_BOOST_14D = 104_100_403L;

  public static final long DURATION_3D_MS = 3L * DAY_MS;
  public static final long DURATION_7D_MS = 7L * DAY_MS;
  public static final long DURATION_14D_MS = 14L * DAY_MS;

  public static final long PRICE_3D_POINTS = 450L;
  public static final long PRICE_7D_POINTS = 1_050L;
  public static final long PRICE_14D_POINTS = 2_100L;

  private record DirectVipBoostTier(long oidProduct, int durationDays, long expectedPoints) {
    long durationMs() {
      return durationDays * DAY_MS;
    }
  }

  private static final DirectVipBoostTier TIER_3D =
      new DirectVipBoostTier(OID_VIP_BOOST_3D, 3, PRICE_3D_POINTS);
  private static final DirectVipBoostTier TIER_7D =
      new DirectVipBoostTier(OID_VIP_BOOST_7D, 7, PRICE_7D_POINTS);
  private static final DirectVipBoostTier TIER_14D =
      new DirectVipBoostTier(OID_VIP_BOOST_14D, 14, PRICE_14D_POINTS);

  private L066_VipBoostDurationGuard() {}

  /**
   * 判断在旧 {@code cash_product} 表未命中后，是否应阻断 {@code 0x4977} 穿透回落至直购表。
   *
   * <p>与 {@code OP_CASHSHOP_PERIOD_PKG}（{@code P12EntitlementCatalogGuard.java:L196}）语义对齐：
   * 当 {@code opcode == 0x4977} 且 {@code requestedOid <= 0L} 时返回 {@code true}，调用方应立即返回 {@code null}。
   *
   * @param opcode 请求协议号
   * @param requestedOid 客户端上报的商品 OID（空包时为 0）
   * @return 若需 fail-closed 阻断直购穿透则返回 {@code true}
   */
  public static boolean rejectDirectFallbackOnOidZero(int opcode, long requestedOid) {
    return opcode == OP_CASHSHOP_VIP_BOOST && requestedOid <= 0L;
  }

  /**
   * 推导 {@code 0x4977} 事务内的权威发放时长（毫秒），作为交易层的纵深防御守卫。
   *
   * <p>对非 {@code 0x4977} 协议号原样透传 {@code legacyDefaultDurationMs}；对 {@code 0x4977}：
   * <ul>
   *   <li>若 {@code !fromDirectCatalog}（命中旧 {@code cash_product} 表），保留正值 {@code legacyDefaultDurationMs}；</li>
   *   <li>若 {@code fromDirectCatalog}，强制要求 {@code requestedOid > 0L}、与 {@code matchedOidProduct} 一致且命中官方
   *       3/7/14 天白名单，否则立即抛出 {@link BusinessRejectionException} 阻断事务。</li>
   * </ul>
   *
   * @param opcode 请求协议号
   * @param requestedOid 客户端请求的商品 OID
   * @param fromDirectCatalog 命中的报价是否来自 {@code direct_purchase_product} / 关联直购表
   * @param matchedOidProduct 报价实际命中的商品 OID
   * @param legacyDefaultDurationMs 调用方传入的默认时长（旧表路径通常为 30 天）
   * @return 经守卫裁定后的权威时长（毫秒）
   * @throws BusinessRejectionException 直购空包、OID 不一致、未知直购 OID 或旧表时长非法时抛出
   */
  public static long resolveAuthoritativeDurationMs(
      int opcode,
      long requestedOid,
      boolean fromDirectCatalog,
      long matchedOidProduct,
      long legacyDefaultDurationMs) {
    if (opcode != OP_CASHSHOP_VIP_BOOST) {
      return legacyDefaultDurationMs;
    }
    if (!fromDirectCatalog) {
      if (legacyDefaultDurationMs <= 0L) {
        throw new BusinessRejectionException(
            "Invalid legacy VIP boost durationMs: " + legacyDefaultDurationMs);
      }
      return legacyDefaultDurationMs;
    }
    if (requestedOid <= 0L) {
      throw new BusinessRejectionException(
          "Rejected direct VIP boost fallback on non-positive requestedOid=" + requestedOid);
    }
    DirectVipBoostTier tier = lookupDirectTier(matchedOidProduct);
    if (tier == null) {
      throw new BusinessRejectionException(
          "Unrecognized direct VIP boost oidProduct=" + matchedOidProduct);
    }
    if (requestedOid != matchedOidProduct) {
      throw new BusinessRejectionException(
          "Direct VIP boost requestedOid="
              + requestedOid
              + " does not match offer oidProduct="
              + matchedOidProduct);
    }
    return tier.durationMs();
  }

  /**
   * 校验官方直购 VIP 加速 3/7/14 天档位的扣费点券与发放时长一致性（严格 150 点券/天）。
   *
   * @param matchedOidProduct 命中的官方直购商品 OID
   * @param chargedPoints 实际扣除点券数
   * @param grantedDurationMs 实际发放时长（毫秒）
   * @throws BusinessRejectionException 当 OID 不在白名单、扣费与档位不符或时长偏离 150 点券/天基准时抛出
   */
  public static void verifyPriceDurationParity(
      long matchedOidProduct, long chargedPoints, long grantedDurationMs) {
    DirectVipBoostTier tier = lookupDirectTier(matchedOidProduct);
    if (tier == null) {
      throw new BusinessRejectionException(
          "Unknown direct VIP boost oidProduct for parity check: " + matchedOidProduct);
    }
    long expectedDurationMs = tier.durationMs();
    if (grantedDurationMs != expectedDurationMs) {
      throw new BusinessRejectionException(
          "VIP boost duration mismatch for oidProduct="
              + matchedOidProduct
              + ": expected="
              + expectedDurationMs
              + ", granted="
              + grantedDurationMs);
    }
    long expectedPoints = tier.durationDays() * POINTS_PER_DAY;
    if (chargedPoints <= 0L
        || chargedPoints != tier.expectedPoints()
        || chargedPoints != expectedPoints) {
      throw new BusinessRejectionException(
          "VIP boost price/duration parity violation for oidProduct="
              + matchedOidProduct
              + ": expectedPoints="
              + expectedPoints
              + ", chargedPoints="
              + chargedPoints);
    }
  }

  private static DirectVipBoostTier lookupDirectTier(long oidProduct) {
    if (oidProduct == OID_VIP_BOOST_3D) {
      return TIER_3D;
    }
    if (oidProduct == OID_VIP_BOOST_7D) {
      return TIER_7D;
    }
    if (oidProduct == OID_VIP_BOOST_14D) {
      return TIER_14D;
    }
    return null;
  }
}
