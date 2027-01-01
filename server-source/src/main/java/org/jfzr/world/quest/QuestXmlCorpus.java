/* 【模块职责】分开统计原始 Quest 类型、道具和启用的任务树；按本地清单选择中文定义。
 * 【上游入口与下游输出】QuestRulesMigration 和审计入口读 QuestList.xml、Quest/*.xml；返回来源和完整树。
 * 【线程模型与不变量】只在启动/离线线程解析；禁用文件和 Items 容器永远不能派发任务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更新容器或优先级后运行 QuestCorpusRegression，核对重复与禁用项。
 */

package org.jfzr.world.quest;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class QuestXmlCorpus {
  private static final String TYPE = "Apple::StaticDatabase::Quest";
  private static final String QUEST_PREFIX = "/Database/Quest/";
  private static final Set<String> CONTAINERS = Set.of("Quests", "Items", "UniqueEquipments");

  public record Definition(String source, QuestRulesDao.Rule rule, String xml) {}

  public record Source(String path, boolean enabled, String container, long bytes, int rows, String sha256) {}

  public record Snapshot(
      List<Source> sources,
      Set<String> rawIds,
      Set<String> questIds,
      Set<String> itemIds,
      Map<String, Definition> enabled,
      List<String> duplicateIds,
      List<String> conflictingIds) {
    public Snapshot {
      sources = List.copyOf(sources);
      rawIds = Set.copyOf(rawIds);
      questIds = Set.copyOf(questIds);
      itemIds = Set.copyOf(itemIds);
      enabled = Collections.unmodifiableMap(new LinkedHashMap<>(enabled));
      duplicateIds = List.copyOf(duplicateIds);
      conflictingIds = List.copyOf(conflictingIds);
    }
  }

  private final List<Source> sources = new ArrayList<>();
  private final Set<String> rawIds = new LinkedHashSet<>();
  private final Set<String> questIds = new LinkedHashSet<>();
  private final Set<String> itemIds = new LinkedHashSet<>();
  private final Map<String, Definition> enabled = new LinkedHashMap<>();
  private final List<String> duplicates = new ArrayList<>();
  private final List<String> conflicts = new ArrayList<>();

  private final QuestRulesDao.XmlWriter writer = new QuestRulesDao.XmlWriter();

  private QuestXmlCorpus() throws Exception {}

  public static Snapshot read(Path root) throws Exception {
    var catalog = new QuestXmlCorpus();
    List<String> active = listedFiles(root);
    for (String file : active) {
      catalog.inspect(root, file, true);
    }
    Set<String> enabledNames = new java.util.HashSet<>(active);
    try (var files = Files.list(root.resolve("Quest"))) {
      for (Path file : files.sorted().toList()) {
        String name = file.getFileName().toString();
        if (name.endsWith(".xml") && !enabledNames.contains(name)) {
          catalog.inspect(root, name, false);
        }
      }
    }
    return catalog.snapshot();
  }

  private Snapshot snapshot() {
    if (enabled.isEmpty()) {
      throw new IllegalArgumentException("No enabled Quest definitions");
    }
    return new Snapshot(sources, rawIds, questIds, itemIds, enabled, duplicates, conflicts);
  }

  private static List<String> listedFiles(Path root) throws Exception {
    Element index = onlyContainer(local(root, "QuestList.xml"));
    if (!index.getTagName().equals("QuestList")) {
      throw new IllegalArgumentException("Expected QuestList");
    }
    var names = new LinkedHashSet<String>();
    for (Element entry : children(index)) {
      String path = entry.getAttribute("value");
      if (!entry.getTagName().equals("item") || !entry.getAttribute("type").equals("resource")
          || !path.startsWith(QUEST_PREFIX)) {
        throw new IllegalArgumentException("Invalid QuestList resource");
      }
      String file = path.substring(QUEST_PREFIX.length());
      if (!file.matches("[A-Za-z0-9_-]+[.]xml") || !names.add(file)) {
        throw new IllegalArgumentException("Invalid or repeated quest filename: " + file);
      }
    }
    // List.sort is stable: same-priority authors retain the order declared in QuestList.xml.
    var ordered = new ArrayList<>(names);
    ordered.sort(Comparator.comparing(name -> !name.endsWith("_CN.xml")));
    return ordered;
  }

  private static Path local(Path root, String relative) throws Exception {
    Path file = root.resolve(relative);
    if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)
        || !file.toRealPath().startsWith(root.toRealPath())) {
      throw new IllegalArgumentException("Missing or external quest resource: " + relative);
    }
    return file;
  }

  private static Element onlyContainer(Path file) throws Exception {
    var root = QuestRulesDao.document(file).getDocumentElement();
    var containers = children(root);
    if (!root.getTagName().equals("allm") || containers.size() != 1) {
      throw new IllegalArgumentException("Unexpected quest document: " + file.getFileName());
    }
    return containers.getFirst();
  }

  private static List<Element> children(Element parent) {
    var elements = new ArrayList<Element>();
    for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child instanceof Element entry) {
        elements.add(entry);
      }
    }
    return elements;
  }

  private void inspect(Path root, String file, boolean listed) throws Exception {
    String source = "Quest/" + file;
    Path path = local(root, source);
    Element group = onlyContainer(path);
    String container = group.getTagName();
    if (!CONTAINERS.contains(container) || (listed && !container.equals("Quests"))) {
      throw new IllegalArgumentException("Unrecognized quest source: " + source);
    }
    var entries = children(group);
    for (Element entry : entries) {
      inspectEntry(source, listed, container, entry);
    }
    sources.add(new Source(source, listed, container, Files.size(path), entries.size(), digest(path)));
  }

  private void inspectEntry(String source, boolean listed, String container, Element entry) throws Exception {
    if (!entry.getTagName().equals("item")) {
      throw new IllegalArgumentException("Unexpected quest element in " + source);
    }
    String type = entry.getAttribute("type");
    String id = field(entry, "Id");
    if (TYPE.equals(type) && !id.isBlank()) {
      rawIds.add(id);
    }
    if (!container.equals("Quests")) {
      if (container.equals("Items") && !id.isBlank()) {
        itemIds.add(id);
      }
      return;
    }
    String category = field(entry, "Category");
    if (!TYPE.equals(type) || id.isBlank() || category.isBlank()) {
      throw new IllegalArgumentException("Malformed quest row in " + source);
    }
    questIds.add(id);
    if (!listed) {
      return;
    }
    var value = QuestRulesDao.read(entry);
    int level = Math.toIntExact(value.number("Level", 1));
    var rule = new QuestRulesDao.Rule(id, category, level, value);
    var previous = enabled.get(id);
    if (previous == null) {
      enabled.put(id, new Definition(source, rule, writer.write(entry)));
      return;
    }
    duplicates.add(id);
    if (!previous.rule().equals(rule)) {
      conflicts.add(id);
    }
  }

  // Only enabled rules keep their full value tree. Metadata uses the same first direct child.
  private static String field(Element row, String name) {
    for (Node child = row.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child instanceof Element element && name.equals(element.getTagName())) {
        return element.getAttribute("value");
      }
    }
    return "";
  }

  public static String digest(Path file) throws Exception {
    return digest(file, MessageDigest.getInstance("SHA-256"), new byte[65536]);
  }

  private static String digest(Path file, MessageDigest digest, byte[] chunk) throws Exception {
    try (InputStream input = Files.newInputStream(file)) {
      int count;
      while ((count = input.read(chunk)) != -1) {
        digest.update(chunk, 0, count);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  /** Sort by declared precedence and hash both filenames and bytes, independent of local timestamps. */
  public static String fingerprint(Path root) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
    byte[] chunk = new byte[65536];
    hashSource(digest, fileDigest, chunk, local(root, "QuestList.xml"));
    for (String name : listedFiles(root)) {
      digest.update(name.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      hashSource(digest, fileDigest, chunk, local(root, "Quest/" + name));
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void hashSource(
      MessageDigest catalog, MessageDigest file, byte[] chunk, Path path) throws Exception {
    // digest() resets the independent per-file SHA; only its buffer is reused across source files.
    catalog.update(digest(path, file, chunk).getBytes(StandardCharsets.US_ASCII));
  }
}
