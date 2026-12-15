// 【模块职责】按原资源文件和实体 ID 提取怪物自身与种族属性增幅。
// 【上游入口与下游输出】FormulaTables 建索引，NPC 属性解析使用 Npc.IncreaseStatusRate 与 RaceInfo.StatusIncreaseRate。
// 【线程模型与不变量】并发缓存按资源路径和来源类型区分；路径不得离开数据库资源目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】只扩有明确来源的属性键；测试同 ID 跨文件以及 NPC、Race 不串读。

package org.jfzr.combat;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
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
  private final Path databaseRoot;
  private final Map<Source, Map<String, Map<String, Double>>> cache = new ConcurrentHashMap<>();

  NativeNpcModifiers(Path resourceRoot) {
    databaseRoot = resourceRoot.resolve("Common/Database").normalize();
  }

  Map<String, Double> factors(String file, Kind kind, String id) {
    if (file == null || file.isBlank() || id == null) {
      return Map.of();
    }

    Path path = databaseRoot.resolve(file).normalize();
    if (!path.startsWith(databaseRoot)) {
      throw new IllegalArgumentException("NPC source outside resource root");
    }

    return cache
        .computeIfAbsent(new Source(path, kind), NativeNpcModifiers::read)
        .getOrDefault(id, Map.of());
  }

  private static Map<String, Map<String, Double>> read(Source source) {
    try {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      NodeList nodes =
          factory.newDocumentBuilder().parse(source.file().toFile()).getElementsByTagName("item");
      Map<String, Map<String, Double>> result = new HashMap<>();
      for (int i = 0; i < nodes.getLength(); i++) {
        Element row = (Element) nodes.item(i);
        if (!source.kind.type.equals(row.getAttribute("type"))) {
          continue;
        }

        Element id = direct(row, "Id"), rates = direct(row, source.kind.map);
        if (id == null || rates == null) {
          continue;
        }

        Map<String, Double> factors = new HashMap<>();
        for (Node child = rates.getFirstChild(); child != null; child = child.getNextSibling()) {
          if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
            continue;
          }

          Element currentElement = direct(item, "key"), localElement = direct(item, "value");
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

  private static Element direct(Element parent, String name) {
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && name.equals(currentElement.getTagName())) {
        return currentElement;
      }
    }

    return null;
  }
}
