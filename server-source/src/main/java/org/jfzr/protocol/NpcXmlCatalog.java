/* 【模块职责】从 NPC 原始定义中提取所属条目中的选定属性。
 * 【上游入口与下游输出】NpcClassifier 与 WaveSpawner 读取 NpcList 下基础或具名 NPC 的定义片段。
 * 【线程模型与不变量】按目录冻结解析快照；只认归属当前条目的字段，不误采引用内嵌的另一个 NPC。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改解析后跑 RecoveryRegression、ToughnessRegression 与关卡全量静态检查。
 */

package org.jfzr.protocol;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

/** Read selected attributes from the owning record, never from a referenced/embedded NPC. */
final class NpcXmlCatalog {
  record Field(String type, String value) {}

  private record Data(
      Path directory,
      Map<String, Map<String, Field>> base,
      Map<String, Map<String, Field>> named,
      ConcurrentHashMap<String, NpcSpawnTraits> spawnTraits) {}

  private static final Set<String> FIELDS =
      Set.of(
          "Id",
          "BaseNpcId",
          "AiScript",
          "RaceId",
          "Ignorable",
          "HpGaugeLine",
          "Scale",
          "MaxHp",
          "MaxHP",
          "Hp");
  private static volatile Data cached;

  private NpcXmlCatalog() {}

  static Map<String, Field> fields(String root, String id) {
    if (id == null || id.isEmpty()) {
      return null;
    }

    Data index = index(root);

    var fields = index.base.get(id);
    if (fields == null) {
      var alias = index.named.get(id);
      if (alias == null || !alias.containsKey("BaseNpcId")) {
        return null;
      }

      var parent = index.base.get(alias.get("BaseNpcId").value);
      if (parent == null) {
        return null;
      }

      fields = new LinkedHashMap<>(parent);
      fields.put("Id", alias.get("Id"));
      if (alias.containsKey("Ignorable")) {
        fields.put("Ignorable", alias.get("Ignorable"));
      }
    }
    return fields;
  }

  static String segment(String root, String id) {
    var fields = fields(root, id);
    if (fields == null) {
      return null;
    }
    StringBuilder selected = new StringBuilder();
    for (var entry : fields.entrySet()) {
      selected
          .append('<')
          .append(entry.getKey())
          .append(" type=\"")
          .append(escape(entry.getValue().type))
          .append("\" value=\"")
          .append(escape(entry.getValue().value))
          .append("\" />");
    }
    return selected.toString();
  }

  private static Data index(String root) {
    Path directory = Path.of(root, "Common", "Database", "NpcList").toAbsolutePath().normalize();
    Data loaded = cached;
    if (loaded != null && loaded.directory().equals(directory)) {
      return loaded;
    }
    return load(directory);
  }

  /** Spawn geometry is owned by the base NPC, including when the named variant overrides Ignorable. */
  static NpcSpawnTraits spawnTraits(String root, String id) {
    if (id == null || id.isEmpty()) {
      return NpcSpawnTraits.DEFAULT;
    }
    Data source = index(root);
    String owner = id;
    if (!source.base().containsKey(id)) {
      var named = source.named().get(id);
      if (named == null || !named.containsKey("BaseNpcId")) {
        return NpcSpawnTraits.DEFAULT;
      }
      owner = named.get("BaseNpcId").value();
    }
    var fields = source.base().get(owner);
    if (fields == null) {
      return NpcSpawnTraits.DEFAULT;
    }
    // Cache only identities present in this immutable XML snapshot; absent IDs never grow the cache.
    return source.spawnTraits().computeIfAbsent(owner, key -> NpcSpawnTraits.read(key, fields));
  }

  private static String escape(String text) {
    return text.replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;");
  }

  private static synchronized Data load(Path directory) {
    if (cached != null && cached.directory.equals(directory)) {
      return cached;
    }

    var base = new HashMap<String, Map<String, Field>>();
    var named = new HashMap<String, Map<String, Field>>();
    if (Files.isDirectory(directory)) {
      try (var all = Files.walk(directory)) {
        var files = all.filter(Files::isRegularFile)
            .filter(path -> path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".xml"))
            .sorted().toList();
        var fragments = org.jfzr.data.OrderedXmlBatch.read(files, () -> {
          var xml = XMLInputFactory.newFactory();
          xml.setProperty(XMLInputFactory.SUPPORT_DTD, false);
          xml.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
          return path -> fragment(xml, path);
        });
        for (var fragment : fragments) {
          fragment.base().forEach(base::putIfAbsent);
          fragment.named().forEach(named::putIfAbsent);
        }
      } catch (Exception failure) {
        throw new IllegalStateException("Cannot index configured NPC definitions at " + directory, failure);
      }
    }
    cached = new Data(directory, Map.copyOf(base), Map.copyOf(named), new ConcurrentHashMap<>());
    return cached;
  }

  private record Fragment(Map<String, Map<String, Field>> base, Map<String, Map<String, Field>> named) {}

  private static Fragment fragment(XMLInputFactory xml, Path path) {
    var base = new HashMap<String, Map<String, Field>>();
    var named = new HashMap<String, Map<String, Field>>();
    try {
      indexNpcXmlFile(xml, path, base, named);
      return new Fragment(base, named);
    } catch (Exception failure) {
      throw new IllegalArgumentException("Invalid NPC document " + path.getFileName(), failure);
    }
  }

  private static void indexNpcXmlFile(
      XMLInputFactory xml,
      Path file,
      Map<String, Map<String, Field>> base,
      Map<String, Map<String, Field>> named)
      throws Exception {
    try (var in = Files.newInputStream(file)) {
      XMLStreamReader reader = xml.createXMLStreamReader(in);
      try {
        read(reader, base, named);
      } finally {
        reader.close();
      }
    }
  }

  private static void read(
      XMLStreamReader reader,
      Map<String, Map<String, Field>> base,
      Map<String, Map<String, Field>> named)
      throws Exception {
    int depth = 0, recordDepth = -1;
    Map<String, Field> fields = null;
    boolean isNamed = false;
    while (reader.hasNext()) {
      int event = reader.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        depth++;
        String tag = reader.getLocalName();
        if (recordDepth < 0 && tag.equals("item")) {
          String type = reader.getAttributeValue(null, "type");
          if ("Apple::Sdb::Npc".equals(type) || "Apple::Sdb::NamedNpc".equals(type)) {
            recordDepth = depth;
            isNamed = type.endsWith("::NamedNpc");
            fields = new LinkedHashMap<>();
          }
        } else if (fields != null && depth == recordDepth + 1 && FIELDS.contains(tag)) {
          String type = reader.getAttributeValue(null, "type");
          String value = reader.getAttributeValue(null, "value");
          String fieldType = type == null ? "" : type;
          String fieldValue = value == null ? "" : value;
          fields.putIfAbsent(tag, new Field(fieldType, fieldValue));
        }
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        if (depth == recordDepth) {
          Field id = fields.get("Id");
          if (id != null && !id.value.isBlank()) {
            (isNamed ? named : base).putIfAbsent(id.value, Map.copyOf(fields));
          }

          recordDepth = -1;
          fields = null;
        }
        depth--;
      }
    }
  }
}
