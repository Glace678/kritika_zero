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
