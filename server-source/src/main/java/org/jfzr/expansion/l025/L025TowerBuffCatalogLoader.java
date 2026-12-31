// 【模块职责】解析混沌之塔 Buff 配置 XML，按 (BuffId, Level) 复合键索引并对脚本型与延迟型 Buff 做结构化分类。
// 【上游入口与下游输出】供 L025TowerBuffPoolStore.loadCatalog 调用；读取 ChaosTowerInfo/StageBuff/StatusDeltaInfo XML。
// 【线程模型与不变量】无共享可变状态，每次加载构建独立安全 XML 解析器；复合键冲突显式记录且同 BuffId 按等级确定性排序。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止静默覆盖同 BuffId 多等级条目或丢弃脚本/延迟 Buff；变更后运行 L025HiddenFloorAndBuffPoolTest。

package org.jfzr.expansion.l025;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.BuffCatalog;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.BuffEntry;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.BuffKey;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.BuffKind;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.DuplicateBuffConflict;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/** XML loader and classifier for L025 Chaos Tower buff definitions. */
final class L025TowerBuffCatalogLoader {
  private static final double MAX_DURATION_SECONDS = 86400.0;
  private static final Map<String, String> SCRIPT_CONDITION_WHITELIST =
      Map.of(
          "OnHit", "TRIGGER_ON_HIT",
          "OnKill", "TRIGGER_ON_KILL",
          "OnCrit", "TRIGGER_ON_CRIT",
          "OnDamaged", "TRIGGER_ON_DAMAGED",
          "OnSkill", "TRIGGER_ON_SKILL");

  private L025TowerBuffCatalogLoader() {}

  static BuffCatalog load(Path resourceRoot) {
    Objects.requireNonNull(resourceRoot, "resourceRoot");
    try {
      Path dbDir = resourceRoot.toAbsolutePath().normalize().resolve("Common/Database");
      Element cfg = child(loadXml(dbDir.resolve("ChaosTowerInfo_CN.xml")), "ChaosTowerInfo");
      Map<Integer, List<String>> floorPools = parseFloorPools(cfg);
      Map<String, Element> stageBuffs = indexById(loadXml(dbDir.resolve("Buff/StageBuff.xml")));
      Map<String, Element> statusDeltas = indexById(loadXml(dbDir.resolve("StatusDeltaInfo.xml")));
      return parseBuffTable(cfg, floorPools, stageBuffs, statusDeltas);
    } catch (Exception ex) {
      throw new IllegalStateException("Failed to load L025 buff catalog from " + resourceRoot, ex);
    }
  }

  private static BuffCatalog parseBuffTable(
      Element cfg,
      Map<Integer, List<String>> floorPools,
      Map<String, Element> stageBuffs,
      Map<String, Element> statusDeltas) {
    Map<BuffKey, BuffEntry> byKey = new TreeMap<>();
    List<BuffEntry> unsupported = new ArrayList<>();
    List<DuplicateBuffConflict> conflicts = new ArrayList<>();
    for (Element row : children(child(cfg, "BuffTable"), "item")) {
      BuffEntry entry = classifyBuffRow(row, stageBuffs, statusDeltas);
      BuffKey key = entry.key();
      BuffEntry existing = byKey.putIfAbsent(key, entry);
      if (existing != null) {
        conflicts.add(new DuplicateBuffConflict(key, existing, entry));
        continue;
      }
      if (entry.kind() == BuffKind.RECORDED_UNSUPPORTED) {
        unsupported.add(entry);
      }
    }
    Map<String, List<BuffEntry>> byBuffId = groupByBuffIdSorted(byKey);
    Map<String, BuffEntry> primaryByBuffId = buildPrimaryByBuffId(byBuffId);
    return new BuffCatalog(
        Map.copyOf(floorPools),
        Collections.unmodifiableMap(new LinkedHashMap<>(byKey)),
        byBuffId,
        primaryByBuffId,
        List.copyOf(unsupported),
        List.copyOf(conflicts));
  }

  private static Map<String, List<BuffEntry>> groupByBuffIdSorted(Map<BuffKey, BuffEntry> byKey) {
    Map<String, List<BuffEntry>> grouped = new TreeMap<>();
    for (BuffEntry entry : byKey.values()) {
      grouped.computeIfAbsent(entry.buffId(), unused -> new ArrayList<>()).add(entry);
    }
    Map<String, List<BuffEntry>> immutable = new LinkedHashMap<>();
    for (var item : grouped.entrySet()) {
      immutable.put(item.getKey(), List.copyOf(item.getValue()));
    }
    return Collections.unmodifiableMap(immutable);
  }

  private static Map<String, BuffEntry> buildPrimaryByBuffId(
      Map<String, List<BuffEntry>> byBuffId) {
    Map<String, BuffEntry> primary = new LinkedHashMap<>();
    for (var item : byBuffId.entrySet()) {
      if (!item.getValue().isEmpty()) {
        primary.put(item.getKey(), item.getValue().get(0));
      }
    }
    return Collections.unmodifiableMap(primary);
  }

  private static BuffEntry classifyBuffRow(
      Element row, Map<String, Element> stageBuffs, Map<String, Element> statusDeltas) {
    String id = val(row, "BuffId");
    String lv = val(row, "Level");
    String cond = val(row, "ConditionFunc");
    double start = parseDouble(val(row, "StartTime"), 0.0);
    double duration = parseDouble(val(row, "Duration"), -1.0);
    Map<String, Double> deltas = extractDeltas(stageBuffs.get(id), lv, statusDeltas);
    boolean validStart = Double.isFinite(start) && start >= 0.0;
    boolean validDuration =
        Double.isFinite(duration)
            && (duration == -1.0 || (duration > 0.0 && duration <= MAX_DURATION_SECONDS));

    if (!validStart || !validDuration || deltas.isEmpty()) {
      return new BuffEntry(
          id, lv, BuffKind.RECORDED_UNSUPPORTED, cond, "", start, duration, Map.of(),
          "MISSING_DEFINITION_OR_INVALID_DURATION");
    }
    if (!cond.isBlank()) {
      String trigger = SCRIPT_CONDITION_WHITELIST.get(cond);
      if (trigger != null) {
        return new BuffEntry(
            id, lv, BuffKind.SCRIPT_WHITELISTED, cond, trigger, start, duration, deltas,
            "WHITELISTED_SCRIPT_BUFF");
      }
      return new BuffEntry(
          id, lv, BuffKind.RECORDED_UNSUPPORTED, cond, "", start, duration, deltas,
          "UNMAPPED_CONDITION_FUNC:" + cond);
    }
    if (start > 0.0) {
      return new BuffEntry(
          id, lv, BuffKind.DELAYED_SCHEDULED, "", "DELAYED_START", start, duration, deltas,
          "DELAYED_STAT_BUFF");
    }
    return new BuffEntry(
        id, lv, BuffKind.IMMEDIATE_STAT, "", "IMMEDIATE", 0.0, duration, deltas, "IMMEDIATE_BUFF");
  }

  private static Map<String, Double> extractDeltas(
      Element def, String lv, Map<String, Element> statusDeltas) {
    if (def == null) {
      return Map.of();
    }
    Element levelNode = findLevelNode(def, lv);
    if (levelNode == null) {
      return Map.of();
    }
    Map<String, Double> add = new TreeMap<>();
    Element source = statusDeltas.get(val(def, "StatusDeltaInfoId"));
    if (source != null && "BUFF_LEVEL_ADD".equals(val(source, "StatusDeltaType"))) {
      String prefix = pairs(child(source, "StringParams")).get(lv);
      if (prefix != null && !prefix.isBlank()) {
        collectPrefixedDeltas(pairs(child(source, "NumberParams")), prefix, add);
      }
    } else if ("Buff_SetStatusDelta".equals(val(def, "StateId"))) {
      Map<String, String> params = pairs(child(levelNode, "Params"));
      if (params.containsKey("StatusId") && params.containsKey("StatusDeltaValue")) {
        add.put(params.get("StatusId"), parseDouble(params.get("StatusDeltaValue"), Double.NaN));
      }
    }
    boolean allFinite = !add.isEmpty() && add.values().stream().allMatch(Double::isFinite);
    return allFinite ? Map.copyOf(add) : Map.of();
  }

  private static void collectPrefixedDeltas(
      Map<String, String> numbers, String prefix, Map<String, Double> out) {
    for (var entry : numbers.entrySet()) {
      if (entry.getKey().startsWith(prefix) && entry.getKey().length() > prefix.length()) {
        out.put(
            entry.getKey().substring(prefix.length()), parseDouble(entry.getValue(), Double.NaN));
      }
    }
  }

  private static Element findLevelNode(Element def, String lv) {
    for (Element item : children(child(def, "Levels"), "item")) {
      if (lv.equals(val(item, "Level"))) {
        return item;
      }
    }
    return null;
  }

  private static Map<Integer, List<String>> parseFloorPools(Element cfg) {
    Map<Integer, List<String>> pools = new HashMap<>();
    for (Element item : children(child(cfg, "SelectBuffListOnFloor"), "item")) {
      List<String> ids = new ArrayList<>();
      for (Element idEl : children(child(item, "value"), "item")) {
        String id = idEl.getAttribute("value");
        if (id != null && !id.isBlank()) {
          ids.add(id);
        }
      }
      if (!ids.isEmpty()) {
        pools.put(Integer.parseInt(val(item, "key")), List.copyOf(ids));
      }
    }
    return pools;
  }

  private static Map<String, Element> indexById(Element root) {
    Map<String, Element> map = new HashMap<>();
    for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element group) {
        for (Element item : children(group, "item")) {
          map.put(val(item, "Id"), item);
        }
      }
    }
    return map;
  }

  private static Element loadXml(Path path) throws Exception {
    String xml = Files.readString(path, StandardCharsets.UTF_8);
    if (!xml.isEmpty() && xml.charAt(0) == '\uFEFF') {
      xml = xml.substring(1);
    }
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    factory.setXIncludeAware(false);
    return factory
        .newDocumentBuilder()
        .parse(new InputSource(new StringReader(xml)))
        .getDocumentElement();
  }

  private static List<Element> children(Element parent, String tag) {
    if (parent == null) {
      return List.of();
    }
    List<Element> out = new ArrayList<>();
    for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element el && el.getTagName().equals(tag)) {
        out.add(el);
      }
    }
    return out;
  }

  private static Element child(Element parent, String tag) {
    List<Element> list = children(parent, tag);
    return list.isEmpty() ? null : list.get(0);
  }

  private static String val(Element parent, String tag) {
    Element el = child(parent, tag);
    return el == null ? "" : el.getAttribute("value");
  }

  private static Map<String, String> pairs(Element parent) {
    Map<String, String> out = new HashMap<>();
    for (Element item : children(parent, "item")) {
      out.put(val(item, "key"), val(item, "value"));
    }
    return out;
  }

  private static double parseDouble(String raw, double fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    return Double.parseDouble(raw);
  }

  static List<String> deterministicDraw(
      List<String> eligible, int characterId, String runId, int floor, int count) {
    List<String> bag = new ArrayList<>(eligible);
    SplittableRandom rng = new SplittableRandom(deriveSeed(characterId, runId, floor));
    int target = Math.min(count, bag.size());
    List<String> chosen = new ArrayList<>(target);
    for (int i = 0; i < target; i++) {
      chosen.add(bag.remove(rng.nextInt(bag.size())));
    }
    return List.copyOf(chosen);
  }

  private static long deriveSeed(int characterId, String runId, int floor) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest =
          md.digest((characterId + "|" + runId + "|" + floor).getBytes(StandardCharsets.UTF_8));
      long seed = 0L;
      for (int i = 0; i < 8; i++) {
        seed = (seed << 8) | (digest[i] & 0xFFL);
      }
      return seed;
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }
}
