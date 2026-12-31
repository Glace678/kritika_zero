// 【职责】收敛 SDB 强化基础概率与符文加成的有限值校验、显式零值生效、跨页签一致换算与防溢出封顶契约。
// 【上下游】供 EnhanceItemCatalog.rateToBps、EnhanceService.parseGuardBonusBps 与 EnhanceService.readSdbEnhanceChanceBps 次日单行委托复用。
// 【线程模型与不变量】无状态纯静态函数，线程安全且无任何数据库写操作；符文加成遇非有限/非正值一律 fail-closed 返回 0，基础概率遇非有限/负数一律抛 IllegalArgumentException。
// 【安全修改指南】调整换算规则或 val == 1.0 口径后，必须运行 L064_EnhanceSdbRateContractTest 并同步核对 EnhanceSdbChanceGuardsRegression、L127EnhanceItemCatalogFailClosedTest 与 EnhanceSdbRecognitionRegression。
package org.jfzr.redteam.guards;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class L064_EnhanceSdbRateContractGuard {
  public static final int MAX_BPS = 10000;
  public static final int MIN_POSITIVE_BASE_BPS = 1;

  /**
   * 非 bps 键在边界值 {@code val == 1.0} 处的默认符文加成换算基点（默认按小数比例口径 {@code 1.0 -> 10000 bps}）。
   *
   * <p>历史测试契约分叉说明：
   * {@code EnhanceSdbRecognitionRegression(L298-L317)} 断言 {@code 1 -> 100 bps, 2 -> 200 bps}（百分比口径），
   * 而 {@code EnhanceSdbChanceGuardsRegression(L77-L78)} 断言 {@code 0.5 -> 5000 bps, 1.0 -> 10000 bps}（小数/基点口径）。
   * 次日主干接线前需由主干负责人拍板 {@code val == 1.0} 与 {@code val > 1.0} 的最终唯一口径，并同步统一本常量与存量测试预期。
   */
  public static final int UNIT_ONE_RUNE_BONUS_BPS = MAX_BPS;

  public static final List<String> BONUS_RATE_KEYS =
      List.of(
          "bonusbps",
          "successratebps",
          "addsuccessrate",
          "successrate",
          "bonusrate",
          "enhancerate",
          "increaserate",
          "addrate");

  private L064_EnhanceSdbRateContractGuard() {}

  /**
   * 符文加成统一换算入口（fail-closed）：供 {@code EnhanceItemCatalog.rateToBps} 与
   * {@code EnhanceService.parseGuardBonusBps} 跨 {@code CONSUME_TAB}/{@code MATERIAL_TAB} 共用。
   */
  public static int parseRuneBonusBps(String key, double val) {
    if (!Double.isFinite(val) || val <= 0.0) {
      return 0;
    }
    String normKey = normalizeKey(key);
    if (normKey.endsWith("bps")) {
      return clampNonNegativeBps(val);
    }
    if (val < 1.0) {
      return clampNonNegativeBps(val * 10000.0);
    }
    if (val == 1.0) {
      return UNIT_ONE_RUNE_BONUS_BPS;
    }
    if (val <= 100.0) {
      return clampNonNegativeBps(val * 100.0);
    }
    return MAX_BPS;
  }

  /**
   * 从 SDB 道具参数表解析符文加成基点（fail-closed）：按 {@link #BONUS_RATE_KEYS} 优先级匹配首条非空键。
   */
  public static int parseRuneBonusBps(Map<String, String> params) {
    if (params == null || params.isEmpty()) {
      return 0;
    }
    Map<String, String> normalized = normalizeParams(params);
    for (String key : BONUS_RATE_KEYS) {
      String raw = normalized.get(key);
      if (raw == null || raw.isEmpty()) {
        continue;
      }
      return parseRuneBonusRaw(key, raw);
    }
    return 0;
  }

  /**
   * 强化基础概率统一解析入口（显式 0.0 生效 + 非有限/负数 fail-fast）：供
   * {@code EnhanceService.readSdbEnhanceChanceBps} 复用。
   */
  public static int parseEnhanceBaseChanceBps(String col, double raw, int level) {
    if (!Double.isFinite(raw) || raw < 0.0) {
      throw new IllegalArgumentException(
          "Invalid SDB enhance success rate for level "
              + level
              + " ("
              + normalizeKey(col)
              + "): "
              + raw);
    }
    if (raw == 0.0) {
      return 0;
    }
    String normCol = normalizeKey(col);
    double scaled = (!normCol.endsWith("bps") && raw <= 1.0) ? raw * 10000.0 : raw;
    if (scaled >= MAX_BPS) {
      return MAX_BPS;
    }
    return (int) Math.clamp(Math.round(scaled), MIN_POSITIVE_BASE_BPS, MAX_BPS);
  }

  private static int parseRuneBonusRaw(String key, String raw) {
    try {
      return parseRuneBonusBps(key, Double.parseDouble(raw));
    } catch (NumberFormatException ex) {
      return 0;
    }
  }

  private static int clampNonNegativeBps(double scaled) {
    if (scaled >= MAX_BPS) {
      return MAX_BPS;
    }
    return (int) Math.clamp(Math.round(scaled), 0L, MAX_BPS);
  }

  private static Map<String, String> normalizeParams(Map<String, String> params) {
    Map<String, String> normalized = new HashMap<>(params.size() * 2);
    for (Map.Entry<String, String> entry : params.entrySet()) {
      String normKey = normalizeKey(entry.getKey());
      if (normKey.isEmpty() || entry.getValue() == null) {
        continue;
      }
      normalized.putIfAbsent(normKey, entry.getValue().trim());
    }
    return normalized;
  }

  private static String normalizeKey(String key) {
    return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
  }
}
