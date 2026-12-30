// 【模块职责】统一维护角色面板与穿戴词条的数值上下界、非有限值拦截与线型安全钳制规则。
// 【上游入口与下游输出】WornOptionAudit、StatusItemProjection、PlayerStatusCalculator 共用；无数据库写入。
// 【线程模型与不变量】无状态纯规则函数；Int/Int64 无 Range 时禁止静默饱和至整型极值；同口径判定审计与面板拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认兜底阈值后运行 WornOptionAuditRegression 与 Phase19StatusProjectionProof。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.game.PlayerStatusCalculator.Metadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StatusStatBounds {
  private static final Logger LOG = LoggerFactory.getLogger(StatusStatBounds.class);

  static final Pattern RANGE_PATTERN =
      Pattern.compile(
          "\\(\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)"
              + "\\s*,\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*\\)");

  static final double DEFAULT_FLOAT_MAX = 1_000_000_000.0;
  static final double DEFAULT_INT_MAX = 1_000_000_000.0;
  static final double DEFAULT_INT64_MAX = 100_000_000_000.0;
  private static final double SAFE_INT_CEIL = (double) (Integer.MAX_VALUE - 1);
  private static final double SAFE_INT64_CEIL = 9_000_000_000_000_000.0;

  public static final String PROP_FLOAT_MAX = "jfzr.status.bounds.floatMax";
  public static final String PROP_INT_MAX = "jfzr.status.bounds.intMax";
  public static final String PROP_INT64_MAX = "jfzr.status.bounds.int64Max";

  public enum Disposition {
    OK,
    REJECTED_NON_FINITE,
    REJECTED_UNSUPPORTED_TYPE,
    REJECTED_OUT_OF_BOUNDS,
    CLAMPED_OUT_OF_BOUNDS
  }

  public record Range(double min, double max) {}

  public record CheckResult(Disposition disposition, double value, double min, double max) {
    public boolean ok() {
      return disposition == Disposition.OK;
    }
  }

  private StatusStatBounds() {}

  public static Range effectivePanelRange(String type, Double explicitMin, Double explicitMax) {
    double fallbackMax = defaultMaxForType(type);
    double hardCeil = hardCeilForType(type);
    double lower = explicitMin != null ? Math.max(-hardCeil, explicitMin) : -fallbackMax;
    double upper = explicitMax != null ? Math.min(hardCeil, explicitMax) : fallbackMax;
    if (lower > upper) {
      return new Range(-fallbackMax, fallbackMax);
    }
    return new Range(lower, upper);
  }

  public static Range effectiveItemRange(String type, Double explicitMin, Double explicitMax) {
    Range panel = effectivePanelRange(type, explicitMin, explicitMax);
    double itemMin = explicitMin != null ? Math.min(0.0, panel.min()) : panel.min();
    return new Range(itemMin, panel.max());
  }

  public static CheckResult checkItemValue(
      String stat, double value, Metadata metadata, String fallbackType, boolean requireKnownType) {
    String type = metadata != null ? metadata.type() : fallbackType;
    if (type != null && !PlayerStatusCalculator.numeric(type)) {
      return new CheckResult(Disposition.REJECTED_UNSUPPORTED_TYPE, value, 0.0, 0.0);
    }
    if (type == null && requireKnownType) {
      return new CheckResult(Disposition.REJECTED_UNSUPPORTED_TYPE, value, 0.0, 0.0);
    }
    String effectiveType = type != null ? type : "Float";
    Double explicitMin = metadata != null ? metadata.min() : null;
    Double explicitMax = metadata != null ? metadata.max() : null;
    Range range = effectiveItemRange(effectiveType, explicitMin, explicitMax);
    if (!Double.isFinite(value)) {
      return new CheckResult(Disposition.REJECTED_NON_FINITE, value, range.min(), range.max());
    }
    if (value < range.min() || value > range.max()) {
      return new CheckResult(Disposition.REJECTED_OUT_OF_BOUNDS, value, range.min(), range.max());
    }
    return new CheckResult(Disposition.OK, value, range.min(), range.max());
  }

  public static double convertPanelValue(String stat, double amount, Metadata metadata) {
    if (!Double.isFinite(amount)) {
      LOG.warn(
          "[StatBounds] stat={} type={} rawValue={} disposition={}",
          stat, metadata.type(), amount, Disposition.REJECTED_NON_FINITE);
      throw new IllegalArgumentException("Non-finite actor status: " + stat);
    }
    Range range = effectivePanelRange(metadata.type(), metadata.min(), metadata.max());
    double clamped = amount;
    if (amount < range.min() || amount > range.max()) {
      clamped = Math.max(range.min(), Math.min(range.max(), amount));
      LOG.warn(
          "[StatBounds] stat={} type={} rawValue={} clampedValue={} min={} max={} disposition={}",
          stat, metadata.type(), amount, clamped, range.min(), range.max(),
          Disposition.CLAMPED_OUT_OF_BOUNDS);
    }
    if ("Int64".equalsIgnoreCase(metadata.type())) {
      return (double) ((long) clamped);
    }
    if ("Int".equalsIgnoreCase(metadata.type())) {
      return (double) ((int) clamped);
    }
    return clamped;
  }

  static Map<String, Metadata> loadDefaultStatusMetadata(Database db) throws SQLException {
    TreeMap<String, Metadata> result = new TreeMap<>();
    try (Connection connection = db.open()) {
      if (!hasDefaultStatusTable(connection)) {
        return Map.of();
      }
      try (PreparedStatement query =
              connection.prepareStatement(
                  "SELECT Key,StatusType,Range FROM DefaultStatusData ORDER BY row_id");
          ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String key = rows.getString(1);
          String type = rows.getString(2);
          Range parsed = parseRange(key, rows.getString(3));
          result.put(
              key,
              new Metadata(
                  type,
                  parsed == null ? null : parsed.min(),
                  parsed == null ? null : parsed.max()));
        }
      }
    }
    return Map.copyOf(result);
  }

  private static boolean hasDefaultStatusTable(Connection connection) throws SQLException {
    try (PreparedStatement check =
            connection.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='DefaultStatusData'");
        ResultSet rows = check.executeQuery()) {
      return rows.next();
    }
  }

  static Range parseRange(String key, String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    Matcher matcher = RANGE_PATTERN.matcher(text);
    if (!matcher.matches()) {
      throw new IllegalStateException("Invalid actor status range: " + key + "=" + text);
    }
    return new Range(Double.parseDouble(matcher.group(1)), Double.parseDouble(matcher.group(2)));
  }

  private static double defaultMaxForType(String type) {
    if ("Int".equalsIgnoreCase(type)) {
      return readBoundProp(PROP_INT_MAX, DEFAULT_INT_MAX, SAFE_INT_CEIL);
    }
    if ("Int64".equalsIgnoreCase(type)) {
      return readBoundProp(PROP_INT64_MAX, DEFAULT_INT64_MAX, SAFE_INT64_CEIL);
    }
    return readBoundProp(PROP_FLOAT_MAX, DEFAULT_FLOAT_MAX, Float.MAX_VALUE / 2.0);
  }

  private static double hardCeilForType(String type) {
    if ("Int".equalsIgnoreCase(type)) {
      return SAFE_INT_CEIL;
    }
    if ("Int64".equalsIgnoreCase(type)) {
      return SAFE_INT64_CEIL;
    }
    return Float.MAX_VALUE / 2.0;
  }

  private static double readBoundProp(String prop, double fallback, double hardCeil) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      if (Double.isFinite(parsed) && parsed > 0.0) {
        return Math.min(parsed, hardCeil);
      }
    } catch (NumberFormatException ignored) {
      LOG.warn("[StatBounds] Ignoring invalid bound property {}={}", prop, raw);
    }
    return fallback;
  }
}
