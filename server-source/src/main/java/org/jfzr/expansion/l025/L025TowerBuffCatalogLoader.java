// 【模块职责】解析混沌之塔 Buff 配置 XML，并对脚本型与延迟型 Buff 做显式白名单映射与结构化记录。
// 【上游入口与下游输出】供 L025TowerBuffPoolStore.loadCatalog 调用；读取 ChaosTowerInfo/StageBuff/StatusDeltaInfo XML。
// 【线程模型与不变量】无共享可变状态，每次加载构建独立安全 XML 解析器，禁止外部 DTD/Schema。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止静默丢弃脚本或延迟 Buff；变更后运行 L025HiddenFloorAndBuffPoolTest。

package org.jfzr.expansion.l025;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.BuffCatalog;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.BuffEntry;
import org.jfzr.expansion.l025.L025TowerBuffPoolStore.BuffKind;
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
    Map<String, BuffEntry> entries = new HashMap<>();
    List<BuffEntry> unsupported = new ArrayList<>();
    for (Element row : children(child(cfg, "BuffTable"), "item")) {
      BuffEntry entry = classifyBuffRow(row, stageBuffs, statusDeltas);
      entries.put(entry.buffId(), entry);
      if (entry.kind() == BuffKind.RECORDED_UNSUPPORTED) {
        unsupported.add(entry);
      }
    }
    return new BuffCatalog(Map.copyOf(floorPools), Map.copyOf(entries), List.copyOf(unsupported));
  }

  private static BuffEntry classifyBuffRow(
      Element row, Map<String, Element> stageBuffs, Map<String, Element> statusDeltas) {
    String id = val(row, "BuffId");
    String lv = val(row, "Level");
    String cond = val(row, "ConditionFunc");
    double start = parseDouble(val(row, "StartTime"), 0.0);
    double duration = parseDouble(val(row, "Duration"), -1.0);
    Map<String, Double> deltas = extractDeltas(stageBuffs.get(id), lv, statusDeltas);
    boolean validDuration =
        Double.isFinite(duration)
            && (duration == -1.0 || (duration > 0.0 && duration <= MAX_DURATION_SECONDS));

    if (!validDuration || deltas.isEmpty()) {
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
}
