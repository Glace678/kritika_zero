/*
 * 【模块职责】从当前职业表和服务端实际可解析的主动攻击定义导出本地手柄练习目录。
 * 【上游入口与下游输出】独立进程给定未改写的静态 Resource 根；只打印按职业分组的无符号 32 位标识。
 * 【线程模型与不变量】单次只读加载。类别采用与学习入口相同的精确判断，不把 16 位快速索引当技能标识。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不连接数据库、角色或网络；可学范围不代表已经学习或准予施放。
 */
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import org.jfzr.protocol.ItemHash;
import org.w3c.dom.Element;

public final class PracticePadCatalog {
  private PracticePadCatalog() {}

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new IllegalArgumentException(message);
    }
  }

  private static List<Path> inputs(Path directory) throws Exception {
    require(directory.toRealPath().equals(directory), "resource directory alias");
    List<Path> files = new ArrayList<>();
    try (var tree = Files.walk(directory)) {
      for (Path file : tree.sorted().toList()) {
        require(!Files.isSymbolicLink(file), "symbolic link in static inputs");
        if (file.getFileName().toString().endsWith(".xml")) {
          require(Files.isRegularFile(file) && Files.size(file) <= 32L << 20, "unexpected XML size");
          files.add(file);
        }
      }
    }
    require(!files.isEmpty(), "missing XML catalog");
    return files;
  }

  private static Element single(Element root, String key, boolean required) {
    List<Element> values = CombatXml.children(root, key);
    require(values.size() <= 1, "duplicate field: " + key);
    if (values.isEmpty()) {
      require(!required, "missing field: " + key);
      return null;
    }
    return values.get(0);
  }

  private static String value(Element root, String key) {
    String name = single(root, key, true).getAttribute("value");
    require(!name.isBlank() && name.strip().equals(name), "invalid field: " + key);
    return name;
  }

  static Map<Integer, String> classes(List<Path> paths) throws Exception {
    Map<Integer, String> names = new TreeMap<>();
    Set<String> seen = new HashSet<>();
    for (Path file : paths) {
      Element document = CombatXml.load(file);
      Element list = single(document, "Class", false);
      require(list != null || CombatXml.child(document, "CharacterCreateInfo") != null, "class table");
      for (Element row : CombatXml.children(list, "item")) {
        int number = Integer.parseInt(value(row, "ClassType"));
        String code = value(row, "Id");
        require(number >= 1 && number <= 32, "unexpected class slot");
        require(seen.add(code) && names.putIfAbsent(number, code) == null, "ambiguous class");
      }
    }
    require(names.size() == 32, "incomplete class roster");
    return names;
  }

  // One source repeats both owner nodes verbatim. Never union competing declarations.
  private static Element singleOwner(Element item, String key) {
    Element first = CombatXml.child(item, key);
    for (Element candidate : CombatXml.children(item, key)) {
      require(candidate.isEqualNode(first), "conflicting field: " + key);
    }
    return first;
  }

  static Set<String> owners(Element item) {
    Set<String> types = new HashSet<>();
    Element owner = singleOwner(item, "OwnerClassType");
    if (owner != null) {
      types.add(owner.getAttribute("value"));
    }
    Element usable = singleOwner(item, "UsableClassTypeList");
    for (Element row : CombatXml.children(usable, "item")) {
      types.add(row.getAttribute("value"));
    }
    types.remove("");
    return types;
  }

  private static void include(
      Map<String, Set<String>> groups,
      Set<Integer> identities,
      Map<Integer, SkillCast.Definition> real,
      Element item) {
    Element type = single(item, "SkillType", false);
    if (type == null || !"ACTIVE".equals(type.getAttribute("value"))) {
      return;
    }
    String id = value(item, "Id");
    int key = ItemHash.of(id);
    require(key != 0 && identities.add(key), "zero, repeated or colliding active reference");
    SkillCast.Definition def = real.get(key);
    if (def != null) {
      require(def.id().equals(id), "different record for this key");
      groups.put(id, owners(item));
    }
  }

  static boolean isAuxiliary(Element document) {
    if (CombatXml.child(document, "SkillTooltips") != null) {
      return true;
    }
    if (CombatXml.child(document, "SkillPointInfo") != null) {
      return true;
    }
    return CombatXml.child(document, "SkillViewTemplate") != null
        && CombatXml.child(document, "ForceSkillTemplate") != null;
  }

  private static Map<String, Set<String>> active(
      List<Path> paths, Map<Integer, SkillCast.Definition> real) throws Exception {
    Map<String, Set<String>> entries = new TreeMap<>();
    Set<Integer> all = new HashSet<>();
    for (Path file : paths) {
      Element document = CombatXml.load(file);
      Element list = single(document, "Skills", false);
      if (list == null) {
        require(isAuxiliary(document), "unknown skill catalog");
        continue;
      }
      for (Element item : CombatXml.children(list, "item")) {
        include(entries, all, real, item);
      }
    }
    require(entries.size() == real.size(), "different attack catalog");
    return entries;
  }

  static List<Long> keys(String role, Map<String, Set<String>> entries) {
    List<Long> values = new ArrayList<>();
    for (var pair : entries.entrySet()) {
      if (pair.getValue().contains(role)) {
        values.add(Integer.toUnsignedLong(ItemHash.of(pair.getKey())));
      }
    }
    require(!values.isEmpty(), "class with no eligible attack");
    return List.copyOf(values);
  }

  static String export(Path root) throws Exception {
    Path source = root.toAbsolutePath().normalize();
    Path data = source.resolve("Common/Database");
    var roles = classes(inputs(data.resolve("Class")));
    var skills = inputs(data.resolve("Skill"));
    var entries = active(skills, SkillCast.load(source));
    StringJoiner result = new StringJoiner(",");
    for (var row : roles.entrySet()) {
      List<Long> choices = keys(row.getValue(), entries);
      result.add("{\"id\":" + row.getKey() + ",\"keys\":" + choices + "}");
    }
    String scope = "{\"scope\":\"local-active-skill-catalog-v1\",";
    return scope + "\"formal_acceptance\":false,\"classes\":[" + result + "]}";
  }

  public static void main(String[] args) throws Exception {
    require(args.length == 1, "specify exactly one static Resource root");
    System.out.println(export(Path.of(args[0])));
  }
}
