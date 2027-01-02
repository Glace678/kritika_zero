// 【模块职责】提供无状态的 0-based 与 1-based 分页安全偏移与页数计算工具，杜绝 32 位整型乘法回绕。
// 【上游入口与下游输出】PvpMatchViews、PvpPacketHandler、P12RaidQueries 等列表查询调用，返回限幅页长、总页数及 64 位安全偏移。
// 【线程模型与不变量】纯静态无状态方法；所有偏移结果均经 64 位 Math.multiplyExact 校验，绝不返回负数偏移。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改分页边界或饱和策略后，运行 L150Run3PaginationOverflowTest 与既全部 L150 回归测试。
package org.jfzr.util;

import java.util.OptionalLong;

public final class SafePagination {
  private SafePagination() {}

  /** 将无符号 32 位线协议字段安全饱和至非负 int，避免高位 u32 窄化为负数。 */
  public static int saturateU32ToInt(long unsignedValue) {
    if (unsignedValue <= 0L) {
      return 0;
    }
    return unsignedValue >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) unsignedValue;
  }

  /** 将分页大小限幅到 [minSize, maxSize]。 */
  public static int clampPageSize(int pageSize, int minSize, int maxSize) {
    if (minSize < 1 || maxSize < minSize) {
      throw new IllegalArgumentException(
          "Invalid page size bounds: [" + minSize + ", " + maxSize + "]");
    }
    return Math.max(minSize, Math.min(maxSize, pageSize));
  }

  /** 按 64 位算术安全计算总页数，避免 totalItems + pageSize - 1 发生 32 位溢出。 */
  public static int totalPages(int totalItems, int pageSize) {
    if (totalItems <= 0) {
      return 0;
    }
    int safeSize = Math.max(1, pageSize);
    return (int) (((long) totalItems + (long) safeSize - 1L) / (long) safeSize);
  }

  /**
   * 计算 0-based 分页的 64 位安全偏移；负页码按 0 处理。
   * 当偏移超过 {@link Integer#MAX_VALUE} 或发生 64 位溢出时返回空，调用方应直接返回空页。
   */
  public static OptionalLong offsetZeroBased(int page, int pageSize) {
    int safePage = Math.max(0, page);
    int safeSize = Math.max(1, pageSize);
    return safeMultiplyWithinIntMax(safePage, safeSize);
  }

  /**
   * 计算 1-based 分页的 64 位安全偏移；小于 1 的页码按 1 处理。
   * 当无数据、偏移超过 {@link Integer#MAX_VALUE} 或超出总记录数 {@code totalItems} 时返回空。
   */
  public static OptionalLong offsetOneBased(int page, int pageSize, int totalItems) {
    if (totalItems <= 0) {
      return OptionalLong.empty();
    }
    int safePage = Math.max(1, page);
    int safeSize = Math.max(1, pageSize);
    OptionalLong offset = safeMultiplyWithinIntMax(safePage - 1, safeSize);
    if (offset.isEmpty() || offset.getAsLong() >= totalItems) {
      return OptionalLong.empty();
    }
    return offset;
  }

  private static OptionalLong safeMultiplyWithinIntMax(int zeroBasedPage, int safeSize) {
    try {
      long offset = Math.multiplyExact((long) zeroBasedPage, (long) safeSize);
      if (offset < 0L || offset > Integer.MAX_VALUE) {
        return OptionalLong.empty();
      }
      return OptionalLong.of(offset);
    } catch (ArithmeticException overflow) {
      return OptionalLong.empty();
    }
  }
}
