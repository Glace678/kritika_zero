// 【职责】提供 0xD73C 一体化重鉴定回包协议判定、账本 opcode 归一化、60812 同步判定与预览 Status 合并纯函数胶囊。
// 【上下游】供 EconomyPacketRouter 与 RepairAndOptionService 后续 1 行接线调用，零外部 I/O、零数据库副作用。
// 【线程模型与不变量】无状态纯函数，线程安全；拒绝非法协议号与非有限浮点值，返回不可变 Status 列表并保留非鉴定基础属性。
// 【修改指南】任何规则变更后必须运行 L064_ReidentifyAllInOneSyncGuardTest 与 server-source/test.py --skip-probes。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class L064_ReidentifyAllInOneSyncGuard {
  public static final int OP_REIDENTIFY_ALL_IN_ONE_REQ = 0xD73C;
  public static final int OP_REIDENTIFY_ALL_IN_ONE_RES = 0xE45E;
  public static final int OP_REIDENTIFY_LEGACY_REQ = 0xDAFF;
  public static final int OP_REIDENTIFY_LEGACY_RES = 0x3234;
  public static final int OP_REASSIGN_OPTION_REQ = 0xCA0C;
  public static final int OP_BAG_EQUIPMENT_SYNC = 60812;

  private L064_ReidentifyAllInOneSyncGuard() {}

  public static int resolveReplyOpcode(int requestOpcode) {
    if (requestOpcode == OP_REIDENTIFY_ALL_IN_ONE_REQ) {
      return OP_REIDENTIFY_ALL_IN_ONE_RES;
    }
    if (requestOpcode == OP_REIDENTIFY_LEGACY_REQ) {
      return OP_REIDENTIFY_LEGACY_RES;
    }
    throw new IllegalArgumentException(
        "Unsupported reidentify request opcode: 0x" + Integer.toHexString(requestOpcode));
  }

  public static int resolveJournalOpcode(int requestOpcode, boolean reassign) {
    if (reassign) {
      return OP_REASSIGN_OPTION_REQ;
    }
    if (requestOpcode == OP_REIDENTIFY_ALL_IN_ONE_REQ) {
      return OP_REIDENTIFY_ALL_IN_ONE_REQ;
    }
    return OP_REIDENTIFY_LEGACY_REQ;
  }

  public static boolean requiresBagEquipmentSync(boolean appliedImmediately) {
    return appliedImmediately;
  }

  public static List<Map<String, Object>> mergePreviewStatuses(
      List<Map<String, Object>> existingStatuses,
      Map<String, Double> candidateOptions,
      Set<String> identifiedOptionKeys) {
    List<Map<String, Object>> validatedCandidates = buildValidatedCandidates(candidateOptions);
    Set<String> removedKeys = collectRemovedKeys(identifiedOptionKeys, candidateOptions);
    List<Map<String, Object>> merged = new ArrayList<>();
    appendPreservedBaseStatuses(existingStatuses, removedKeys, merged);
    merged.addAll(validatedCandidates);
    return List.copyOf(merged);
  }

  private static List<Map<String, Object>> buildValidatedCandidates(
      Map<String, Double> candidateOptions) {
    if (candidateOptions == null || candidateOptions.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> out = new ArrayList<>(candidateOptions.size());
    for (Map.Entry<String, Double> entry : candidateOptions.entrySet()) {
      String key = entry.getKey();
      if (key == null || key.isBlank()) {
        throw new IllegalArgumentException("Candidate option key must not be blank");
      }
      float value = requireFiniteFloat(entry.getValue(), key);
      out.add(Map.of("Key", key, "Value", value));
    }
    return out;
  }

  private static Set<String> collectRemovedKeys(
      Set<String> identifiedOptionKeys, Map<String, Double> candidateOptions) {
    Set<String> removed = new HashSet<>();
    if (identifiedOptionKeys != null) {
      for (String key : identifiedOptionKeys) {
        if (key != null && !key.isBlank()) {
          removed.add(key);
        }
      }
    }
    if (candidateOptions != null) {
      removed.addAll(candidateOptions.keySet());
    }
    return removed;
  }

  private static void appendPreservedBaseStatuses(
      List<Map<String, Object>> existingStatuses,
      Set<String> removedKeys,
      List<Map<String, Object>> target) {
    if (existingStatuses == null || existingStatuses.isEmpty()) {
      return;
    }
    for (Map<String, Object> entry : existingStatuses) {
      if (entry == null) {
        continue;
      }
      Object keyObj = entry.get("Key");
      if (!(keyObj instanceof String key) || key.isBlank()) {
        continue;
      }
      if (removedKeys.contains(key)) {
        continue;
      }
      float value = requireFiniteNumber(entry.get("Value"), key);
      target.add(Map.of("Key", key, "Value", value));
    }
  }

  private static float requireFiniteFloat(Double rawValue, String key) {
    if (rawValue == null || !Double.isFinite(rawValue)) {
      throw new IllegalArgumentException("Non-finite candidate option value for key: " + key);
    }
    float narrowed = rawValue.floatValue();
    if (!Float.isFinite(narrowed)) {
      throw new IllegalArgumentException("Candidate option value overflows float for key: " + key);
    }
    return narrowed;
  }

  private static float requireFiniteNumber(Object rawValue, String key) {
    if (!(rawValue instanceof Number num)) {
      throw new IllegalArgumentException("Invalid existing status value for key: " + key);
    }
    double d = num.doubleValue();
    if (!Double.isFinite(d)) {
      throw new IllegalArgumentException("Non-finite existing status value for key: " + key);
    }
    float narrowed = num.floatValue();
    if (!Float.isFinite(narrowed)) {
      throw new IllegalArgumentException("Existing status value overflows float for key: " + key);
    }
    return narrowed;
  }
}
