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

  record BuffKey(String buffId, String level) {}

  record Effect(String buffId, String level, Map<String, Double> values, double seconds) {}

  private final Map<Integer, List<String>> pools = new HashMap<>();
  private final Map<BuffKey, Effect> effects = new LinkedHashMap<>();
  private final Map<String, Map<String, Effect>> effectsByBuffId = new HashMap<>();

  private static Map<String, String> pairs(Element parent) {
    Map<String, String> pairs = new HashMap<>();
    for (var element : CombatXml.children(parent, "item")) {
      pairs.put(CombatXml.val(element, "key"), CombatXml.val(element, "value"));
    }

    return pairs;
  }

  TowerBuffs(Path root, Element cfg) throws Exception {
    for (var element : CombatXml.children(CombatXml.child(cfg, "SelectBuffListOnFloor"), "item")) {
      List<String> ids =
          CombatXml.children(CombatXml.child(element, "value"), "item").stream()
              .map(inputElement -> inputElement.getAttribute("value"))
              .toList();
      if (!ids.isEmpty()) {
        pools.put(Integer.parseInt(CombatXml.val(element, "key")), ids);
      }
    }
    Map<String, Element> defs = new HashMap<>();
    var db = root.resolve("Common/Database");
    for (var currentElement : items(CombatXml.load(db.resolve("Buff/StageBuff.xml")))) {
      defs.put(CombatXml.val(currentElement, "Id"), currentElement);
    }

    Map<String, Element> deltas = new HashMap<>();
    for (var localElement : items(CombatXml.load(db.resolve("StatusDeltaInfo.xml")))) {
      deltas.put(CombatXml.val(localElement, "Id"), localElement);
    }

    for (var element2 : CombatXml.children(CombatXml.child(cfg, "BuffTable"), "item")) {
      if (!CombatXml.val(element2, "ConditionFunc").isBlank()
          || Double.parseDouble(CombatXml.val(element2, "StartTime")) != 0) {
        continue;
      }

      String id = CombatXml.val(element2, "BuffId"), lv = CombatXml.val(element2, "Level");
      var def = defs.get(id);
      if (def == null) {
        continue;
      }

      var info =
          CombatXml.children(CombatXml.child(def, "Levels"), "item").stream()
              .filter(element3 -> lv.equals(CombatXml.val(element3, "Level")))
              .findFirst();
      if (info.isEmpty()) {
        continue;
      }

      var source = deltas.get(CombatXml.val(def, "StatusDeltaInfoId"));
      Map<String, Double> add = new TreeMap<>();
      if (source != null && "BUFF_LEVEL_ADD".equals(CombatXml.val(source, "StatusDeltaType"))) {
        String prefix = pairs(CombatXml.child(source, "StringParams")).get(lv);
        if (prefix != null && !prefix.isBlank()) {
          pairs(CombatXml.child(source, "NumberParams"))
              .forEach(
                  (text, inputText) -> {
                    if (text.startsWith(prefix) && text.length() > prefix.length()) {
                      add.put(text.substring(prefix.length()), Double.parseDouble(inputText));
                    }
                  });
        }

      } else if ("Buff_SetStatusDelta".equals(CombatXml.val(def, "StateId"))) {
        var lookup = pairs(CombatXml.child(info.get(), "Params"));
        if (lookup.containsKey("StatusId") && lookup.containsKey("StatusDeltaValue")) {
          add.put(lookup.get("StatusId"), Double.parseDouble(lookup.get("StatusDeltaValue")));
        }
      }
      double sec = Double.parseDouble(CombatXml.val(element2, "Duration"));
      if (Double.isFinite(sec)
          && (sec == -1.0 || (sec > 0.0 && sec <= MAX_DURATION_SECONDS))
          && !add.isEmpty()
          && add.values().stream().allMatch(Double::isFinite)) {
        Effect effect = new Effect(id, lv, Map.copyOf(add), sec);
        effects.put(new BuffKey(id, lv), effect);
        effectsByBuffId.computeIfAbsent(id, unused -> new LinkedHashMap<>()).put(lv, effect);
      }
    }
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

  Effect effect(String buffId, String level) {
    return effects.get(new BuffKey(buffId, level));
  }

  Map<String, Effect> levelsFor(String buffId) {
    Map<String, Effect> byLevel = effectsByBuffId.get(buffId);
    return byLevel == null ? Map.of() : Collections.unmodifiableMap(byLevel);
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
    List<Effect> eligible = new ArrayList<>();
    for (String buffId : choices) {
      Map<String, Effect> byLevel = effectsByBuffId.get(buffId);
      if (byLevel != null) {
        eligible.addAll(byLevel.values());
      }
    }
    if (eligible.isEmpty()) {
      return false;
    }

    Effect effect = eligible.get(rng.nextInt(eligible.size()));
    // Script-only states require their actual host, not an invented fixed bonus.
    if (effect.seconds() < 0) {
      mods.putPermanent(effect.buffId(), effect.values());
    } else {
      mods.put(effect.buffId(), effect.values(), now + Math.round(effect.seconds() * 1e9));
    }
    claimed.add(floor);
    return true;
  }
}
