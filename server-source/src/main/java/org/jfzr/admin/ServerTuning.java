// 【模块职责】为游戏运行路径读取每库的配置倍率与静音状态。
// 【上游入口与下游输出】管理生命周期绑定/移除相应配置，业务入口查询当前因子。
// 【线程模型与不变量】配置按数据库隔离，读取不得串到其他运行实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认值时验证两个相互隔离的合法配置实例。
package org.jfzr.admin;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.data.Database;

/** Values are scoped to a Database and remain neutral unless the opt-in admin plane is active. */
public final class ServerTuning {
  private static final Map<Database, ServerTuning> ACTIVE =
      Collections.synchronizedMap(new WeakHashMap<>());
  static final Map<String, Double> DEFAULT =
      Map.ofEntries(
          Map.entry("experience", 1.),
          Map.entry("gold", 1.),
          Map.entry("drop", 1.),
          Map.entry("enhance", 1.),
          Map.entry("raid", 1.),
          Map.entry("water", 1.),
          Map.entry("fishing", 1.),
          Map.entry("fatigue", 0.),
          Map.entry("observe", 30.),
          Map.entry("correct", 60.),
          Map.entry("quarantine", 85.),
          Map.entry("suspend", 100.),
          Map.entry("enforce", 1.));
  public static final Set<String> SECURITY_POLICY_KEYS =
      Set.of("enforce", "observe", "correct", "quarantine", "suspend");
  static final Set<String> TOGGLE_KEYS = Set.of("water", "fishing", "fatigue", "enforce");
  static final Set<String> THRESHOLD_KEYS = Set.of("observe", "correct", "quarantine", "suspend");
  private volatile Map<String, Double> values = DEFAULT;
  private final Map<Long, Long> mutes = new ConcurrentHashMap<>();

  public static boolean isSecurityPolicyKey(String key) {
    return key != null && SECURITY_POLICY_KEYS.contains(key);
  }

  public static boolean silenced(Database db, long role) {
    var serverTuning = ACTIVE.get(db);
    return serverTuning != null && serverTuning.mutes.getOrDefault(role, 0L) > AdminSupport.now();
  }

  void applyMute(long charId, long until) {
    if (until <= 0L) {
      mutes.remove(charId);
    } else {
      mutes.put(charId, until);
    }
  }

  void replaceMutes(Map<Long, Long> activeMutes) {
    if (activeMutes == null || activeMutes.isEmpty()) {
      mutes.clear();
      return;
    }
    for (var entry : activeMutes.entrySet()) {
      Long until = entry.getValue();
      applyMute(entry.getKey(), until == null ? 0L : until);
    }
    mutes.keySet().removeIf(id -> !activeMutes.containsKey(id));
  }

  public static Map<String, Double> snapshot(Database db) {
    var serverTuning = ACTIVE.get(db);
    return serverTuning == null ? DEFAULT : serverTuning.values;
  }

  public static double factor(Database db, String name) {
    return snapshot(db).getOrDefault(name, 1.);
  }

  static void bind(Database db, ServerTuning tuning) {
    ACTIVE.put(db, tuning);
  }

  static void remove(Database db) {
    ACTIVE.remove(db);
  }

  Map<String, Double> snapshot() {
    return values;
  }

  static Map<String, Double> snapshotInTx(Connection connection) throws SQLException {
    Map<String, Double> merged = new LinkedHashMap<>(DEFAULT);
    for (var row : AdminSupport.rows(connection, "SELECT key,value FROM p9_server_live_config")) {
      String key = String.valueOf(row.get("key"));
      if (!DEFAULT.containsKey(key)) {
        continue;
      }
      if (!(row.get("value") instanceof Number number)) {
        throw new SQLException("Persisted server setting must be numeric: " + key);
      }
      double value = number.doubleValue();
      if (isValidSingleValue(key, value)) {
        merged.put(key, value);
      }
    }
    return Map.copyOf(merged);
  }

  private static boolean isValidSingleValue(String key, double value) {
    if (!DEFAULT.containsKey(key) || !Double.isFinite(value)) {
      return false;
    }
    if (TOGGLE_KEYS.contains(key)) {
      return value == 0 || value == 1;
    }
    if (THRESHOLD_KEYS.contains(key)) {
      return value > 0 && value <= 1000;
    }
    return value >= .1 && value <= 100;
  }

  synchronized void replaceSnapshot(Map<String, Double> candidate) {
    Map<String, Double> merged = validatedCandidate(candidate);
    this.values = Map.copyOf(merged);
  }

  synchronized void applyCommittedKey(String key, double value) {
    Map<String, Double> merged = new LinkedHashMap<>(this.values);
    merged.put(key, value);
    this.values = Map.copyOf(validatedCandidate(merged));
  }

  public static void validateSnapshot(Map<String, Double> snapshot) {
    validatedCandidate(snapshot);
  }

  static void validateSingleValue(String key, Double value) {
    AdminSupport.check(
        key != null && DEFAULT.containsKey(key) && value != null && Double.isFinite(value),
        "setting");
    double v = value;
    if (TOGGLE_KEYS.contains(key)) {
      AdminSupport.check(v == 0 || v == 1, "toggle");
    } else if (THRESHOLD_KEYS.contains(key)) {
      AdminSupport.check(v > 0 && v <= 1000, "threshold_order");
    } else {
      AdminSupport.check(v >= .1 && v <= 100, "multiplier");
    }
  }

  private static Map<String, Double> validatedCandidate(Map<String, Double> snapshot) {
    AdminSupport.check(snapshot != null, "setting");
    Map<String, Double> merged = new LinkedHashMap<>(DEFAULT);
    for (var entry : snapshot.entrySet()) {
      validateSingleValue(entry.getKey(), entry.getValue());
      merged.put(entry.getKey(), entry.getValue());
    }
    validateThresholdOrder(merged);
    return merged;
  }

  private static void validateThresholdOrder(Map<String, Double> candidate) {
    double observe = candidate.get("observe");
    double correct = candidate.get("correct");
    double quarantine = candidate.get("quarantine");
    double suspend = candidate.get("suspend");
    AdminSupport.check(
        observe > 0
            && observe < correct
            && correct < quarantine
            && quarantine < suspend
            && suspend <= 1000,
        "threshold_order");
  }

  void validate(String key, double v) {
    validateSingleValue(key, v);
    if (THRESHOLD_KEYS.contains(key)) {
      var copy = new HashMap<>(values);
      copy.put(key, v);
      validateThresholdOrder(copy);
    }
  }
}
