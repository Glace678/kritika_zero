/* 【模块职责】从 NPC 原始定义中提取所属条目中的选定属性。
 * 【上游入口与下游输出】NpcClassifier 与 WaveSpawner 读取 NpcList 下基础或具名 NPC 的定义片段。
 * 【线程模型与不变量】按目录冻结解析快照；只认归属当前条目的字段，不误采引用内嵌的另一个 NPC。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改解析后跑 RecoveryRegression、ToughnessRegression 与关卡全量静态检查。
 */

package org.jfzr.protocol;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

  static final List<String> FIELD_ORDER =
      List.of(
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
  static final Set<String> FIELDS = Set.copyOf(FIELD_ORDER);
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
    for (String name : FIELD_ORDER) {
      var field = fields.get(name);
      if (field == null) {
        continue;
      }
      selected
          .append('<')
          .append(name)
          .append(" type=\"")
          .append(escape(field.type))
          .append("\" value=\"")
          .append(escape(field.value))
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
    return spawnTraits(index(root), id);
  }

  // A wave view projects many identities. Resolve one resource generation lazily and keep it.
  static final class SpawnLookup {
    private final String root;
    private Data source;
    private final Map<String, NpcSpawnTraits> byId = new HashMap<>();

    SpawnLookup(String root) {
      this.root = root;
    }

    NpcSpawnTraits get(String id) {
      if (id == null || id.isEmpty()) {
        return NpcSpawnTraits.DEFAULT;
      }
      if (source == null) {
        source = index(root);
      }
      return byId.computeIfAbsent(id, key -> spawnTraits(source, key));
    }
  }

  private static NpcSpawnTraits spawnTraits(Data source, String id) {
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

  private static List<Path> definitionFiles(Path directory) throws java.io.IOException {
    try (var files = Files.find(directory, Integer.MAX_VALUE, (path, attributes) -> {
      if (!path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".xml")) {
        return false;
      }
      // Do not descend links to folders. XML file links were accepted by the original loader.
      return attributes.isRegularFile() || (attributes.isSymbolicLink() && Files.isRegularFile(path));
    })) {
      return files.sorted().toList();
    }
  }

  private static synchronized Data load(Path directory) {
    if (cached != null && cached.directory.equals(directory)) {
      return cached;
    }

    if (!Files.isDirectory(directory)) {
      cached = new Data(directory, Map.of(), Map.of(), new ConcurrentHashMap<>());
      return cached;
    }
    try {
      var snapshot = snapshot(directory, definitionFiles(directory));
      cached = new Data(directory, Map.copyOf(snapshot.base()), Map.copyOf(snapshot.named()),
          new ConcurrentHashMap<>());
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot index configured NPC definitions at " + directory, failure);
    }
    return cached;
  }

  record Fragment(Map<String, Map<String, Field>> base, Map<String, Map<String, Field>> named,
      byte[] fingerprint) {}

  private static Fragment snapshot(Path directory, List<Path> files) throws Exception {
    var store = new NpcProjectionStore(directory);
    var found = store.read(files);
    if (found != null) {
      return found;
    }
    var base = new HashMap<String, Map<String, Field>>();
    var named = new HashMap<String, Map<String, Field>>();
    var fingerprints = new ArrayList<byte[]>(files.size());
    org.jfzr.data.OrderedXmlBatch.<Fragment>visit(files, () -> {
      var parser = XMLInputFactory.newFactory();
      parser.setProperty(XMLInputFactory.SUPPORT_DTD, false);
      parser.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
      return path -> fragment(parser, path);
    }, part -> {
      part.base().forEach(base::putIfAbsent);
      part.named().forEach(named::putIfAbsent);
      fingerprints.add(part.fingerprint());
    });
    byte[] summary = store.sources(files, fingerprints);
    store.save(summary, base, named);
    return new Fragment(base, named, summary);
  }

  private static Fragment fragment(XMLInputFactory xml, Path path) {
    var base = new HashMap<String, Map<String, Field>>();
    var named = new HashMap<String, Map<String, Field>>();
    var digest = NpcProjectionStore.digest();
    try (var raw = Files.newInputStream(path);
        var input = new java.security.DigestInputStream(raw, digest)) {
      // The caller owns the stream; do not let a StAX implementation close it before final hashing.
      var parserInput = new java.io.FilterInputStream(input) {
        @Override public void close() {
          // The outer try-with-resources closes the underlying file.
        }
      };
      var reader = xml.createXMLStreamReader(parserInput);
      try {
        read(reader, base, named);
        input.transferTo(java.io.OutputStream.nullOutputStream());
      } finally {
        reader.close();
      }
      return new Fragment(base, named, digest.digest());
    } catch (Exception failure) {
      throw new IllegalArgumentException("Invalid NPC document " + path.getFileName(), failure);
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
      if (event == XMLStreamConstants.END_ELEMENT) {
        if (depth == recordDepth) {
          storeNpc(isNamed ? named : base, fields);
          fields = null;
          recordDepth = -1;
        }
        depth--;
        continue;
      }
      if (event != XMLStreamConstants.START_ELEMENT) {
        continue;
      }
      depth++;
      String tag = reader.getLocalName();
      if (fields != null) {
        if (depth == recordDepth + 1 && FIELDS.contains(tag)) {
          fields.putIfAbsent(tag, new Field(attribute(reader, "type"), attribute(reader, "value")));
        }
        continue;
      }
      if (!tag.equals("item")) {
        continue;
      }
      String type = attribute(reader, "type");
      if ("Apple::Sdb::Npc".equals(type) || "Apple::Sdb::NamedNpc".equals(type)) {
        recordDepth = depth;
        isNamed = type.endsWith("::NamedNpc");
        fields = new LinkedHashMap<>();
      }
    }
  }

  private static String attribute(XMLStreamReader reader, String name) {
    String value = reader.getAttributeValue(null, name);
    return value == null ? "" : value;
  }

  private static void storeNpc(Map<String, Map<String, Field>> target, Map<String, Field> fields) {
    Field id = fields.get("Id");
    if (id != null && !id.value.isBlank()) {
      target.putIfAbsent(id.value, Map.copyOf(fields));
    }
  }
}
