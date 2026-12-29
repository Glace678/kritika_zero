// 【模块职责】按原资源文件和实体 ID 提取怪物自身与种族属性增幅。
// 【上游入口与下游输出】FormulaTables 建索引，NPC 属性解析使用 Npc.IncreaseStatusRate 与 RaceInfo.StatusIncreaseRate。
// 【线程模型与不变量】并发缓存按资源路径和来源类型区分；路径不得离开数据库资源目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】只扩有明确来源的属性键；测试同 ID 跨文件以及 NPC、Race 不串读。

package org.jfzr.combat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.w3c.dom.*;

/**
 * The relational import retains only the first element of several nested maps. Read all combat keys
 * in the actual per-race/per-NPC definition selected by SQLite. Only small numeric maps survive the
 * parse, once per source per resource root.
 */
final class NativeNpcModifiers {
  enum Kind {
    NPC("Apple::Sdb::Npc", "IncreaseStatusRate"),
    RACE("Apple::Sdb::RaceInfo", "StatusIncreaseRate");
    final String type, map;

    Kind(String type, String map) {
      this.type = type;
      this.map = map;
    }
  }

  private record Source(Path file, Kind kind) {}

  private static final Set<String> KEYS =
      Set.of(
          "MaxHp",
          "AttackPower",
          "Armor",
          "HitRating",
          "CriticalRating",
          "EvadeCriticalRating",
          "EvadeRating",
          "DamageFloatingRange",
          "Resist_Fire",
          "Resist_Ice",
          "Resist_Elec",
          "Resist_Dark",
          "Resist_Poison");
  private final Path resourceRoot;
  private final Path databaseRoot;
  private final Map<Source, Map<String, Map<String, Double>>> cache = new ConcurrentHashMap<>();

  NativeNpcModifiers(Path resourceRoot) {
    this.resourceRoot = resourceRoot.toAbsolutePath().normalize();
    databaseRoot = this.resourceRoot.resolve("Common/Database").normalize();
  }

  Map<String, Double> factors(String file, Kind kind, String id) {
    if (file == null || file.isBlank() || id == null) {
      return Map.of();
    }

    Path realPath = resolveSafePath(file);
    return cache
        .computeIfAbsent(new Source(realPath, kind), NativeNpcModifiers::read)
        .getOrDefault(id, Map.of());
  }

  private Path resolveSafePath(String file) {
    Path path = databaseRoot.resolve(file).normalize();
    if (!path.startsWith(databaseRoot)) {
      throw new IllegalArgumentException("NPC source outside resource root");
    }
    try {
      Path realBase = resourceRoot.toRealPath();
      Path realDatabase = realBase.resolve("Common/Database").toRealPath();
      if (!realDatabase.startsWith(realBase)) {
        throw new IllegalArgumentException("NPC database outside resource root");
      }
      Path realPath = path.toRealPath();
      if (!realPath.startsWith(realDatabase)) {
        throw new IllegalArgumentException("NPC source outside resource root");
      }
      return realPath;
    } catch (IOException failure) {
      throw new IllegalArgumentException("Cannot resolve NPC source path", failure);
    }
  }

  private static Map<String, Map<String, Double>> read(Source source) {
    try {
      NodeList nodes =
          CombatXml.load(source.file()).getOwnerDocument().getElementsByTagName("item");
      Map<String, Map<String, Double>> result = new HashMap<>();
      for (int i = 0; i < nodes.getLength(); i++) {
        Element row = (Element) nodes.item(i);
        if (!source.kind.type.equals(row.getAttribute("type"))) {
          continue;
        }

        Element id = CombatXml.child(row, "Id"), rates = CombatXml.child(row, source.kind.map);
        if (id == null || rates == null) {
          continue;
        }

        Map<String, Double> factors = new HashMap<>();
        for (Element item : CombatXml.children(rates, "item")) {
          Element currentElement = CombatXml.child(item, "key"),
              localElement = CombatXml.child(item, "value");
          if (currentElement == null || !KEYS.contains(currentElement.getAttribute("value"))) {
            continue;
          }

          if (localElement == null) {
            throw new IllegalArgumentException("Absent numeric combat modifier");
          }

          double value = Double.parseDouble(localElement.getAttribute("value"));
          if (!Double.isFinite(value)
              || (value < 0 && !currentElement.getAttribute("value").startsWith("Resist_"))) {
            throw new IllegalArgumentException("Invalid combat modifier");
          }

          factors.put(currentElement.getAttribute("value"), value);
        }
        if (!factors.isEmpty()) {
          result.putIfAbsent(id.getAttribute("value"), Map.copyOf(factors));
        }
      }
      return Map.copyOf(result);
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Invalid " + source.kind + " definition: " + source.file.getFileName(), failure);
    }
  }
}
