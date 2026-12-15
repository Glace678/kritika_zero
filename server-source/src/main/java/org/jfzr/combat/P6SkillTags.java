// 【模块职责】读取已核对的技能破韧类别。
// 【上游入口与下游输出】ToughnessEngine 查询包内 p6-verified-skill-tags.tsv；返回 EX、GRAB、CRASH 或普通技能类别。
// 【线程模型与不变量】类初始化建不可变映射；重复 ID 和未知类别不静默接收。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增标签要有原始动作或表关联，再跑 ToughnessRegression，不据技能名称猜测。

package org.jfzr.combat;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Immutable server-side classifications generated from trusted native SDB joins. */
final class P6SkillTags {
  private static final Map<String, String> TAGS = load();

  private P6SkillTags() {}

  static String forSkill(String id) {
    return id == null ? "SKILL" : TAGS.getOrDefault(id, "SKILL");
  }

  private static Map<String, String> load() {
    var src = P6SkillTags.class.getResourceAsStream("/p6-verified-skill-tags.tsv");
    if (src == null) {
      return Map.of();
    }

    var map = new HashMap<String, String>();
    try (var input = new BufferedReader(new InputStreamReader(src, StandardCharsets.UTF_8))) {
      for (String line; (line = input.readLine()) != null; ) {
        if (line.isBlank() || line.startsWith("#")) {
          continue;
        }

        var split = line.split("\\t", -1);
        if (split.length != 2
            || split[0].isBlank()
            || !Set.of("EX", "GRAB", "CRASH").contains(split[1])
            || map.putIfAbsent(split[0], split[1]) != null) {
          throw new IOException("Invalid P6 skill tags");
        }
      }
    } catch (IOException ioException) {
      throw new IllegalStateException("Cannot load P6 skill tags", ioException);
    }
    return Map.copyOf(map);
  }
}
