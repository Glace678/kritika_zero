// 【模块职责】把混沌塔楼层候选增益解析为允许执行的数值和持续时间。
// 【上游入口与下游输出】ChaosTower 提供楼层配置，读取 StageBuff.xml、StatusDeltaInfo.xml，结果写入房间 CombatModifiers。
// 【线程模型与不变量】候选配置仅构造时填充；本局已领取集合由塔实例传入，单层仅尝试一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】条件脚本和非零起始时间不冒充立即数值增益；复核取样、重复与过期回归。

package org.jfzr.combat;

import java.nio.file.Path;
import java.util.*;
import org.w3c.dom.Element;

/**
 * Tower choices are drawn once per earned floor. Never consume a client-supplied delta or buff id.
 */
final class TowerBuffs {
  private static final double MAX_DURATION_SECONDS = 86400.0;

  private record Effect(Map<String, Double> values, double seconds) {}

  private final Map<Integer, List<String>> pools = new HashMap<>();
  private final Map<String, Effect> effects = new HashMap<>();

  private static Map<String, String> pairs(Element parent) {
    Map<String, String> pairs = new HashMap<>();
    for (var element : CombatXml.children(parent, "item")) {
      pairs.put(CombatXml.val(element, "key"), CombatXml.val(element, "value"));
    }

    return pairs;
  }

  TowerBuffs(Path root, Element cfg) throws Exception {
    readPools(cfg);
    var db = root.resolve("Common/Database");
    var definitions = byId(CombatXml.load(db.resolve("Buff/StageBuff.xml")));
    var deltas = byId(CombatXml.load(db.resolve("StatusDeltaInfo.xml")));
    for (var element : CombatXml.children(CombatXml.child(cfg, "BuffTable"), "item")) {
      readEffect(element, definitions, deltas);
    }
  }

  private void readPools(Element cfg) {
    for (var element : CombatXml.children(CombatXml.child(cfg, "SelectBuffListOnFloor"), "item")) {
      List<String> ids =
          CombatXml.children(CombatXml.child(element, "value"), "item").stream()
              .map(item -> item.getAttribute("value"))
              .toList();
      if (!ids.isEmpty()) {
        pools.put(Integer.parseInt(CombatXml.val(element, "key")), ids);
      }
    }
  }

  private static Map<String, Element> byId(Element root) {
    Map<String, Element> definitions = new HashMap<>();
    for (var element : items(root)) {
      definitions.put(CombatXml.val(element, "Id"), element);
    }
    return definitions;
  }

  private void readEffect(Element element, Map<String, Element> definitions,
      Map<String, Element> deltas) {
    if (!CombatXml.val(element, "ConditionFunc").isBlank()
        || Double.parseDouble(CombatXml.val(element, "StartTime")) != 0) {
      return;
    }
    String id = CombatXml.val(element, "BuffId");
    String level = CombatXml.val(element, "Level");
    var definition = definitions.get(id);
    if (definition == null) {
      return;
    }
    var info = CombatXml.children(CombatXml.child(definition, "Levels"), "item").stream()
        .filter(item -> level.equals(CombatXml.val(item, "Level"))).findFirst();
    if (info.isEmpty()) {
      return;
    }
    var source = deltas.get(CombatXml.val(definition, "StatusDeltaInfoId"));
    var values = effectValues(definition, info.get(), source, level);
    double seconds = Double.parseDouble(CombatXml.val(element, "Duration"));
    if ((seconds == -1 || (seconds > 0 && seconds <= MAX_DURATION_SECONDS)) && !values.isEmpty()
        && values.values().stream().allMatch(Double::isFinite)) {
      effects.put(id, new Effect(Map.copyOf(values), seconds));
    }
  }

  private static Map<String, Double> effectValues(
      Element definition, Element info, Element source, String level) {
    var values = new TreeMap<String, Double>();
    if (source != null && "BUFF_LEVEL_ADD".equals(CombatXml.val(source, "StatusDeltaType"))) {
      String prefix = pairs(CombatXml.child(source, "StringParams")).get(level);
      if (prefix == null || prefix.isBlank()) {
        return values;
      }
      pairs(CombatXml.child(source, "NumberParams")).forEach((key, text) -> {
        if (key.startsWith(prefix) && key.length() > prefix.length()) {
          values.put(key.substring(prefix.length()), Double.parseDouble(text));
        }
      });
      return values;
    }
    if (!"Buff_SetStatusDelta".equals(CombatXml.val(definition, "StateId"))) {
      return values;
    }
    var lookup = pairs(CombatXml.child(info, "Params"));
    if (lookup.containsKey("StatusId") && lookup.containsKey("StatusDeltaValue")) {
      values.put(lookup.get("StatusId"), Double.parseDouble(lookup.get("StatusDeltaValue")));
    }
    return values;
  }

  private static List<Element> items(Element root) {
    List<Element> entries = new ArrayList<>();
    for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element) {
        entries.addAll(CombatXml.children(element, "item"));
      }
    }

    return entries;
  }

  boolean claim(
      int floor,
      Set<Integer> claimed,
      CombatModifiers mods,
      long now,
      java.util.random.RandomGenerator rng) {
    if (claimed.contains(floor) || mods == null) {
      return false;
    }
    var choices = pools.get(floor);
    if (choices == null || choices.isEmpty()) {
      return false;
    }
    List<String> eligible = choices.stream().filter(effects::containsKey).toList();
    if (eligible.isEmpty()) {
      return false;
    }

    String id = eligible.get(rng.nextInt(eligible.size()));
    var effect = effects.get(id);
    if (effect == null) {
      return false;
    }
    // Script-only states require their actual host, not an invented fixed bonus.
    if (effect.seconds < 0) {
      mods.putPermanent(id, effect.values);
    } else {
      mods.put(id, effect.values, now + Math.round(effect.seconds * 1e9));
    }
    claimed.add(floor);
    return true;
  }
}
