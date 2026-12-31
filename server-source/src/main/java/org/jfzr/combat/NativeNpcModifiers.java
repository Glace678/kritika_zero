// 【模块职责】按原资源文件和实体 ID 提取怪物自身与种族属性增幅。
// 【上游入口与下游输出】FormulaTables 建索引，NPC 属性解析使用 Npc.IncreaseStatusRate 与 RaceInfo.StatusIncreaseRate。
// 【线程模型与不变量】并发缓存按资源路径和来源类型区分；路径不得离开数据库资源目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】只扩有明确来源的属性键；测试同 ID 跨文件以及 NPC、Race 不串读。

package org.jfzr.combat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.helpers.DefaultHandler;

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
      var factory = SAXParserFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      var parser = factory.newSAXParser();
      parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      var handler = new ModifierRows(source.kind);
      parser.parse(source.file().toFile(), handler);
      return handler.finish();
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Invalid " + source.kind + " definition: " + source.file.getFileName(), failure);
    }
  }

  // Retain only the two direct fields relevant to each typed row. SAX still reads
  // and validates the complete XML before factors are parsed in original pre-order.
  private static final class ModifierRows extends DefaultHandler {
    final Kind kind;
    final List<ModifierRow> rows = new ArrayList<>();
    final ArrayDeque<ModifierRow> active = new ArrayDeque<>();
    int depth;

    ModifierRows(Kind kind) {
      this.kind = kind;
    }

    @Override
    public void startElement(String uri, String localName, String name, Attributes attributes) {
      depth++;
      for (ModifierRow row : active) {
        row.accept(depth, name, attributes, kind);
      }
      if ("item".equals(name) && kind.type.equals(attributes.getValue("type"))) {
        var row = new ModifierRow(depth);
        active.addLast(row);
        rows.add(row);
      }
    }

    @Override
    public void endElement(String uri, String localName, String name) {
      for (ModifierRow row : active) {
        row.leave(depth);
      }
      if (!active.isEmpty() && active.peekLast().depth == depth) {
        active.removeLast();
      }
      depth--;
    }

    Map<String, Map<String, Double>> finish() {
      Map<String, Map<String, Double>> result = new HashMap<>();
      for (ModifierRow row : rows) {
        if (row.id != null && row.ratesSeen) {
          var factors = row.values();
          if (!factors.isEmpty()) {
            result.putIfAbsent(row.id, Map.copyOf(factors));
          }
        }
      }
      return Map.copyOf(result);
    }
  }

  private static final class ModifierRow {
    final int depth;
    final List<Factor> factors = new ArrayList<>();
    String id;
    boolean ratesSeen;
    int rateDepth;
    Factor current;

    ModifierRow(int depth) {
      this.depth = depth;
    }

    void accept(int at, String name, Attributes attributes, Kind kind) {
      if (at == depth + 1) {
        if (id == null && "Id".equals(name)) {
          id = attribute(attributes);
        }
        if (!ratesSeen && kind.map.equals(name)) {
          ratesSeen = true;
          rateDepth = at;
        }
      }
      if (rateDepth == 0) {
        return;
      }
      if (at == rateDepth + 1 && "item".equals(name)) {
        current = new Factor();
        factors.add(current);
      } else if (at == rateDepth + 2 && current != null) {
        current.accept(name, attributes);
      }
    }

    void leave(int at) {
      if (rateDepth != 0 && at == rateDepth + 1) {
        current = null;
      }
      if (at == rateDepth) {
        rateDepth = 0;
      }
    }

    Map<String, Double> values() {
      Map<String, Double> result = new HashMap<>();
      for (Factor factor : factors) {
        if (factor.key != null && KEYS.contains(factor.key)) {
          result.put(factor.key, factor.number());
        }
      }
      return result;
    }
  }

  private static final class Factor {
    String key, value;

    void accept(String name, Attributes attributes) {
      if (key == null && "key".equals(name)) {
        key = attribute(attributes);
      }
      if (value == null && "value".equals(name)) {
        value = attribute(attributes);
      }
    }

    double number() {
      if (value == null) {
        throw new IllegalArgumentException("Absent numeric combat modifier");
      }
      double parsed = Double.parseDouble(value);
      if (!Double.isFinite(parsed) || (parsed < 0 && !key.startsWith("Resist_"))) {
        throw new IllegalArgumentException("Invalid combat modifier");
      }
      return parsed;
    }
  }

  private static String attribute(Attributes attributes) {
    String value = attributes.getValue("value");
    return value == null ? "" : value;
  }
}
