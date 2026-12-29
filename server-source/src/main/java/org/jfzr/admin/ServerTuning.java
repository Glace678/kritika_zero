// 【模块职责】为游戏运行路径读取每库的配置倍率与静音状态。
// 【上游入口与下游输出】管理生命周期绑定/移除相应配置，业务入口查询当前因子。
// 【线程模型与不变量】配置按数据库隔离，读取不得串到其他运行实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认值时验证两个相互隔离的合法配置实例。
package org.jfzr.admin;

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
  final Map<String, Double> values = new ConcurrentHashMap<>(DEFAULT);
  final Map<Long, Long> mutes = new ConcurrentHashMap<>();

  public static boolean isSecurityPolicyKey(String key) {
    return key != null && SECURITY_POLICY_KEYS.contains(key);
  }

  public static boolean silenced(Database db, long role) {
    var serverTuning = ACTIVE.get(db);
    return serverTuning != null && serverTuning.mutes.getOrDefault(role, 0L) > AdminSupport.now();
  }

  public static double factor(Database db, String name) {
    var serverTuning = ACTIVE.get(db);
    return serverTuning == null
        ? DEFAULT.getOrDefault(name, 1.)
        : serverTuning.values.getOrDefault(name, 1.);
  }

  static void bind(Database db, ServerTuning tuning) {
    ACTIVE.put(db, tuning);
  }

  static void remove(Database db) {
    ACTIVE.remove(db);
  }

  void validate(String key, double v) {
    AdminSupport.check(DEFAULT.containsKey(key) && Double.isFinite(v), "setting");
    if (List.of("water", "fishing", "fatigue", "enforce").contains(key)) {
      AdminSupport.check(v == 0 || v == 1, "toggle");
    } else if (List.of("observe", "correct", "quarantine", "suspend").contains(key)) {
      var copy = new HashMap<>(values);
      copy.put(key, v);
      AdminSupport.check(
          copy.get("observe") > 0
              && copy.get("observe") < copy.get("correct")
              && copy.get("correct") < copy.get("quarantine")
              && copy.get("quarantine") < copy.get("suspend")
              && copy.get("suspend") <= 1000,
          "threshold_order");
    } else {
      AdminSupport.check(v >= .1 && v <= 100, "multiplier");
    }
  }
}
