/* 【职责】无状态拍卖金币税与双边 DIA 交易税防拆单计税守卫，提供防溢出向上取整基点计税、最低 1 单位保底税额与守恒校验。
 * 【上下游】独立零冲突防御胶囊；供次日接线 Phase9Auction、AuctionEscrow、TradeJournal、StockTradeSettlement 单行调用。
 * 【线程/不变量】纯无状态静态方法，线程安全；当税率 > 0 时要求成交额 >= 2 以保障卖家净得严格大于 0 且 sellerNet + fee == buyerPaid；显式 0 bps 保持 0 税。
 * 【验证入口】执行 L068_AuctionMarketExploitFuzzTest 验证拆单逃税拦截、边界防溢出与全量资金守恒。
 */
package org.jfzr.redteam.guards;

public final class L068_AuctionFeeGuard {
  public static final int BPS_DENOMINATOR = 10_000;
  public static final int DEFAULT_AUCTION_FEE_BPS = 500;
  public static final int MAX_AUCTION_FEE_BPS = 5_000;
  public static final int BILATERAL_DIA_FEE_BPS = 500;
  public static final long MIN_FLOOR_FEE = 1L;
  public static final long MIN_TAXED_GROSS = 2L;

  public record FeeBreakdown(long buyerPaid, long fee, long sellerNet) {
    public static final FeeBreakdown ZERO = new FeeBreakdown(0L, 0L, 0L);

    public FeeBreakdown {
      if (buyerPaid < 0L || fee < 0L || sellerNet < 0L) {
        throw new IllegalArgumentException(
            "Fee breakdown cannot contain negative values: buyerPaid="
                + buyerPaid
                + ", fee="
                + fee
                + ", sellerNet="
                + sellerNet);
      }
      if (Math.addExact(sellerNet, fee) != buyerPaid) {
        throw new IllegalStateException(
            "Currency conservation violated: sellerNet="
                + sellerNet
                + ", fee="
                + fee
                + ", buyerPaid="
                + buyerPaid);
      }
    }
  }

  private L068_AuctionFeeGuard() {}

  /**
   * 计算防溢出向上取整基点手续费：
   * - 显式 0 bps 或非正金额返回 0（不强收保底税）；
   * - 税率 > 0 且金额 > 0 时，采用 (gross / 10000) * safeBps + ceil((gross % 10000) * safeBps / 10000)
   *   防溢出拆分算法，并强制执行最低 1 单位保底税额。
   */
  public static long calculateFeeCeil(long gross, int bps) {
    if (gross <= 0L || bps <= 0) {
      return 0L;
    }
    int safeBps = Math.min(MAX_AUCTION_FEE_BPS, bps);
    long quotient = gross / BPS_DENOMINATOR;
    long remainder = gross % BPS_DENOMINATOR;
    long remNumerator = remainder * (long) safeBps;
    long remCeil =
        remNumerator == 0L ? 0L : (remNumerator + (BPS_DENOMINATOR - 1L)) / BPS_DENOMINATOR;
    long fee = Math.addExact(Math.multiplyExact(quotient, (long) safeBps), remCeil);
    return Math.max(MIN_FLOOR_FEE, fee);
  }

  /** 返回在指定税率下保障卖家净得严格大于 0 的最小合法成交价。 */
  public static long minValidGross(int bps) {
    if (bps < 0) {
      throw new IllegalArgumentException("Fee bps cannot be negative: " + bps);
    }
    return bps == 0 ? 1L : MIN_TAXED_GROSS;
  }

  /** 校验单笔拍卖成交额满足最低有效门槛（税率 > 0 时至少 2 单位，避免 gross == 1 触发 net == 0）。 */
  public static void requireValidTaxedGross(long gross, int bps) {
    long minGross = minValidGross(bps);
    if (gross < minGross) {
      throw new IllegalArgumentException(
          "Gross amount "
              + gross
              + " is below minimum valid threshold "
              + minGross
              + " for feeBps="
              + bps);
    }
  }

  /** 校验挂单的一口价与起拍价满足防逃税下限及 32 位钱包上限。 */
  public static void requireValidListingPrices(long buyoutPrice, long startBid, int bps) {
    long minGross = minValidGross(bps);
    if (buyoutPrice < 0L || startBid < 0L || (buyoutPrice == 0L && startBid == 0L)) {
      throw new IllegalArgumentException(
          "Invalid listing prices: buyoutPrice=" + buyoutPrice + ", startBid=" + startBid);
    }
    if (buyoutPrice > Integer.MAX_VALUE || startBid > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Auction price exceeds 32-bit wallet maximum");
    }
    if (buyoutPrice > 0L && buyoutPrice < minGross) {
      throw new IllegalArgumentException(
          "Buyout price " + buyoutPrice + " is below minimum valid price " + minGross);
    }
    if (startBid > 0L && startBid < minGross) {
      throw new IllegalArgumentException(
          "Start bid " + startBid + " is below minimum valid price " + minGross);
    }
    if (buyoutPrice > 0L && startBid >= buyoutPrice) {
      throw new IllegalArgumentException("Start bid must be strictly less than buyout price");
    }
  }

  /** 执行完整拍卖计税结算并校验 sellerNet > 0 与 sellerNet + fee == buyerPaid 守恒。 */
  public static FeeBreakdown settleAuction(long gross, int bps) {
    requireValidTaxedGross(gross, bps);
    long fee = calculateFeeCeil(gross, bps);
    long sellerNet = Math.subtractExact(gross, fee);
    assertConservation(gross, fee, sellerNet);
    return new FeeBreakdown(gross, fee, sellerNet);
  }

  /** 计算双边面对面交易单侧 DIA 5% 向上取整保底手续费；0 DIA 视为该侧未出资返回 0，1 DIA 明确拒单。 */
  public static long calculateBilateralDiaFee(long grossDia) {
    if (grossDia == 0L) {
      return 0L;
    }
    requireValidTaxedGross(grossDia, BILATERAL_DIA_FEE_BPS);
    return calculateFeeCeil(grossDia, BILATERAL_DIA_FEE_BPS);
  }

  /** 计算双边面对面交易单侧 DIA 扣税后净额，可直接单行替换 TradeJournal / StockTradeSettlement 的向下取整除法。 */
  public static long netBilateralDia(long grossDia) {
    return settleBilateralDia(grossDia).sellerNet();
  }

  /** 执行双边面对面交易单侧 DIA 计税结算并校验守恒；0 DIA 返回零分解，1 DIA 明确拒单。 */
  public static FeeBreakdown settleBilateralDia(long grossDia) {
    if (grossDia == 0L) {
      return FeeBreakdown.ZERO;
    }
    requireValidTaxedGross(grossDia, BILATERAL_DIA_FEE_BPS);
    long fee = calculateFeeCeil(grossDia, BILATERAL_DIA_FEE_BPS);
    long sellerNet = Math.subtractExact(grossDia, fee);
    assertConservation(grossDia, fee, sellerNet);
    return new FeeBreakdown(grossDia, fee, sellerNet);
  }

  /** 强断言单笔成交满足 sellerNet > 0、fee >= 0 且 sellerNet + fee == buyerPaid。 */
  public static void assertConservation(long buyerPaid, long fee, long sellerNet) {
    if (buyerPaid <= 0L || fee < 0L || sellerNet <= 0L) {
      throw new IllegalStateException(
          "Invalid settlement amounts: buyerPaid="
              + buyerPaid
              + ", fee="
              + fee
              + ", sellerNet="
              + sellerNet);
    }
    if (Math.addExact(sellerNet, fee) != buyerPaid) {
      throw new IllegalStateException(
          "Settlement conservation failed: sellerNet="
              + sellerNet
              + " + fee="
              + fee
              + " != buyerPaid="
              + buyerPaid);
    }
  }
}
