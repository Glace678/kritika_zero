// 【模块职责】用完整 XML 交叉校验扁平静态表；数字映射不能只取表内第一对键值。
// 【上游入口与下游输出】SkillBlessingBook 提供候选边，产出供二进制再次对账的有界 ADD 映射。
// 【线程模型与不变量】只在服务启动时读取小型配置，缺项、重名、脚本或不可识别属性均拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩充属性前验证在伤害与状态包中的单位和读取方，不要松绑未知效果。
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.SkillBlessingBook.Row;
import org.w3c.dom.Element;

final class BlessingXml {
  private BlessingXml() {}

  record Proof(Map<String, Double> changes, List<NativeBuff.Visual> visuals) {}

  static Proof verify(Path base, Row row) throws Exception {
    Element skill = find(base, row.skillFile(), "Skills", "Skill", row.skill());
    require(row.skillFile().startsWith("Skill/") && row.buffFile().startsWith("Buff/"));
    checkSkill(skill, row);
    Element buff = find(base, row.buffFile(), "Buffs", "Buff", row.buff());
    checkBuff(buff, row);
    Element status = find(base, "StatusDeltaInfo.xml", "StatusDeltaInfo", "StatusDeltaInfo", row.delta());
    return new Proof(Map.copyOf(numbers(status, row)), visuals(buff));
  }

  private static Element find(Path base, String file, String collection, String type, String id)
      throws Exception {
    require(file.matches("[A-Za-z0-9_/]+[.]xml"));
    Path path = base.resolve(file).normalize();
    require(path.startsWith(base)
        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        && path.equals(path.toRealPath()));
    require(Files.size(path) <= 8L * 1024 * 1024);
    Element parent = only(CombatXml.load(path), collection);
    var rows = CombatXml.children(parent, "item").stream()
        .filter(item -> id.equals(CombatXml.val(item, "Id"))).toList();
    require(rows.size() == 1);
    var result = rows.getFirst();
    require(("Apple::Sdb::" + type).equals(result.getAttribute("type")));
    equal(result, "Id", id);
    return result;
  }

  private static void checkSkill(Element skill, Row row) {
    equal(skill, "SkillType", "ACTIVE");
    equal(skill, "OwnerClassType", row.ownerType());
    require(CombatXml.children(skill, "SkillActivateCondition").isEmpty());
    require(items(only(skill, "UsableClassTypeList")).equals(List.of(row.ownerType())));
    var details = only(skill, "SkillDetailInfo");
    equal(details, "MaxLevel", Integer.toString(row.maxLv()));
    equal(details, "LearnInterval", Integer.toString(row.stepLv()));
    equal(details, "MinLevelToLearn", Integer.toString(row.minLv()));
    var info = only(skill, "ActionListInfo");
    equal(info, "StartActionId", row.action());
    var choices = items(only(info, "ActionIdList"));
    require(!choices.isEmpty() && choices.getFirst().equals(row.action()));
    require(choices.size() == choices.stream().distinct().count());
    require(String.join("|", choices).equals(row.actions()));
  }

  private static List<NativeBuff.Visual> visuals(Element buff) {
    var groups = CombatXml.children(buff, "Effects");
    if (groups.isEmpty()) {
      return List.of();
    }
    require(groups.size() == 1);
    var entries = CombatXml.children(groups.getFirst(), "item");
    require(entries.size() <= 32);
    return entries.stream().map(BlessingXml::visual).toList();
  }

  private static NativeBuff.Visual visual(Element effect) {
    String file = only(effect, "FilePath").getAttribute("value");
    require(!file.isBlank());
    var flags = CombatXml.children(effect, "ApplyAnimationSpeed");
    require(flags.size() <= 1);
    boolean animate = true;
    if (!flags.isEmpty()) {
      String value = flags.getFirst().getAttribute("value");
      require("true".equals(value) || "false".equals(value));
      animate = Boolean.parseBoolean(value);
    }
    // Paths are identifiers for equality only; this reader never opens an asset.
    return new NativeBuff.Visual(file, only(effect, "PositionType").getAttribute("value"),
        only(effect, "DirectionType").getAttribute("value"), only(effect, "ScaleType").getAttribute("value"),
        1, -1, -1, "ACTION_CHANGE", true, animate, false, false);
  }

  private static void checkBuff(Element buff, Row row) {
    equal(buff, "Name", row.locale());
    equal(buff, "Category", row.buff());
    equal(buff, "IconPath", row.icon());
    equal(buff, "BuffType", "BLESS");
    equal(buff, "GlobalBuffType", "NONE");
    equal(buff, "StateId", "Dummy");
    equal(buff, "RemoveWhenDie", "true");
    equal(buff, "ShowUi", "true");
    equal(buff, "MaxDuplicationCount", "1");
    equal(buff, "StatusDeltaInfoId", row.delta());
    require(CombatXml.children(buff, "AddType").isEmpty());
    var level = only(only(buff, "Levels"), "item");
    equal(level, "Level", "1");
    equal(level, "OverrideActionId", row.action());
    require(number(level, "SuccessRate") == 1 && number(level, "Duration") == row.seconds());
    require(CombatXml.children(only(level, "Params"), "item").isEmpty());
  }

  private static Map<String, Double> numbers(Element status, Row row) {
    equal(status, "StatusDeltaType", "ADD");
    require(CombatXml.children(only(status, "StringParams"), "item").isEmpty());
    var values = new LinkedHashMap<String, Double>();
    for (var item : CombatXml.children(only(status, "NumberParams"), "item")) {
      String key = only(item, "key").getAttribute("value");
      double value = number(item, "value");
      require(value > 0 && allowed(key, value));
      require(values.putIfAbsent(key, value) == null);
    }
    var first = values.firstEntry();
    require(first != null && first.getKey().equals(row.firstKey()) && first.getValue() == row.firstValue());
    return values;
  }

  private static boolean allowed(String key, double value) {
    return switch (key) {
      case "ElementalEnchantFireLevel" -> value <= 1000 && value == Math.rint(value);
      case "CriticalDamageRatePlusToMonster" -> value <= 1;
      default -> false;
    };
  }

  private static List<String> items(Element parent) {
    return CombatXml.children(parent, "item").stream().map(e -> e.getAttribute("value")).toList();
  }

  private static Element only(Element parent, String field) {
    var rows = CombatXml.children(parent, field);
    require(rows.size() == 1);
    return rows.getFirst();
  }

  private static double number(Element parent, String field) {
    return Double.parseDouble(only(parent, field).getAttribute("value"));
  }

  private static void equal(Element parent, String field, String expected) {
    require(expected.equals(only(parent, field).getAttribute("value")));
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("Ambiguous blessing XML or unsupported attribute");
    }
  }
}
