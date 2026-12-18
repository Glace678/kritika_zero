/*
 * 【模块职责】从 NPC 所有者直属的原生标量读取出场缩放与显式生命值，不再拼 XML 字符串或正则匹配。
 * 【上游入口与下游输出】NpcXmlCatalog 向 WaveSpawner 提供不可变出场属性；没有声明生命值时保留 0。
 * 【线程模型与不变量】纯解析；具名 NPC 继承基础外形，整数生命值不经过双精度舍入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】换字段先比对 216 份原件、具名引用与实际出场编码；不将 0 当默认血量。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

record NpcSpawnTraits(float sx, float sy, float sz, long explicitHp) {
  static final NpcSpawnTraits DEFAULT = new NpcSpawnTraits(1, 1, 1, 0);
  private static final List<String> LIFE_FIELDS = List.of("MaxHp", "MaxHP", "Hp");

  static NpcSpawnTraits read(String owner, Map<String, NpcXmlCatalog.Field> fields) {
    var scale = fields.get("Scale");
    long life = lifeOf(owner, fields);
    if (scale == null || !"float3".equals(scale.type())) {
      return new NpcSpawnTraits(1, 1, 1, life);
    }
    String text = scale.value().strip();
    if (!text.startsWith("(") || !text.endsWith(")")) {
      throw new IllegalArgumentException("Invalid NPC scale: " + owner);
    }
    String[] axes = text.substring(1, text.length() - 1).split(",", -1);
    if (axes.length != 3) {
      throw new IllegalArgumentException("Invalid NPC scale: " + owner);
    }
    return new NpcSpawnTraits(axis(owner, axes[0]), axis(owner, axes[1]), axis(owner, axes[2]), life);
  }

  private static float axis(String owner, String text) {
    float value = Float.parseFloat(text.strip());
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException("Nonfinite NPC scale: " + owner);
    }
    return value;
  }

  private static long lifeOf(String owner, Map<String, NpcXmlCatalog.Field> fields) {
    long explicit = 0;
    for (String name : LIFE_FIELDS) {
      var field = fields.get(name);
      if (field == null) {
        continue;
      }
      long value = amount(field);
      if (value > 0 && explicit > 0 && value != explicit) {
        throw new IllegalArgumentException("Conflicting explicit NPC life: " + owner);
      }
      explicit = Math.max(explicit, value);
    }
    return explicit;
  }

  private static long amount(NpcXmlCatalog.Field field) {
    String value = field.value().strip();
    return switch (field.type()) {
      case "int64" -> Math.max(0, Long.parseLong(value));
      case "int" -> Math.max(0, Integer.parseInt(value));
      case "uint32" -> Integer.toUnsignedLong(Integer.parseUnsignedInt(value));
      case "float" -> positiveFloatLife(value);
      default -> 0L;
    };
  }

  private static long positiveFloatLife(String text) {
    double value = Double.parseDouble(text);
    if (value > 0.0 && value < 0x1p63) {
      return (long) value;
    }
    return 0L;
  }
}
