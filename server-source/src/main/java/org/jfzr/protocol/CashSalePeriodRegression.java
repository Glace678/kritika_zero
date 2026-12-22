// 【模块职责】锁定商品日期在原生商城列表中的微秒值。
// 【上游入口与下游输出】调用生产转换器，比较日期、日期时间与空值结果。
// 【线程模型与不变量】纯内存固定测试；以服务端公历纪元计时、不依赖时区。
// 【安全修改指南】不得通过修改过期哨兵、起始/终止优先级掩盖错误。
package org.jfzr.protocol;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import org.jfzr.feature.FeatureConfig;

public final class CashSalePeriodRegression {
  public static void main(String[] args) {
    LocalDateTime leapMidnight = LocalDateTime.of(2024, 2, 29, 0, 0);
    long midnight = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, leapMidnight);
    check("date only", midnight, null, " 2024-02-29 ");
    check("fallback start", midnight, "2024-02-29", " ");
    check("end wins", midnight, "2021-02-28", "2024-02-29");
    check("seconds", midnight + 86_399_000_000L, null, "2024-02-29 23:59:59");
    check("missing", CashProductCodec.SALE_PERIOD_NONE, null, null);
    check("invalid day", CashProductCodec.SALE_PERIOD_NONE, null, "2023-02-29");
    check("invalid text", CashProductCodec.SALE_PERIOD_NONE, null, "not a date");
    System.out.println("CASH_SALE_PERIOD native catalog boundary 7 cases OK");
  }

  private static void check(String label, long expected, String start, String end) {
    long actual = CashProductCodec.salePeriodFromDb(start, end);
    if (expected != actual) {
      throw new AssertionError(label + " expected " + expected + " got " + actual);
    }
  }
}
