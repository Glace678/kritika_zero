// 【模块职责】从当前已登记资源读取普通主动技能定义，存放共享的不可变目录。
// 【上游入口与下游输出】SkillCast 与原生发射目录读取此处；返回等级、段数、倍率、消耗和冷却。
// 【线程模型与不变量】按规范化资源根分隔缓存；相互矛盾的同一技能不能因文件次序不同而改变结果。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改 XML 字段后用真实登记表跑 ZenithSkillCatalogRegression，并逐行对账。
package org.jfzr.combat;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.SkillCast.Definition;
import org.jfzr.protocol.ItemHash;
import org.w3c.dom.Element;

final class RegisteredSkillCatalog {
  private RegisteredSkillCatalog() {}

  private static final Map<Path, Map<Integer, Definition>> CATALOG = new ConcurrentHashMap<>();

  static Map<Integer, Definition> load(Path root) {
    return CATALOG.computeIfAbsent(root.toAbsolutePath().normalize(), RegisteredSkillCatalog::readSkillCatalog);
  }

  static long cooldownMillis(Path root, int skillHash) {
    if (root == null) {
      return 0L;
    }
    Definition definition = load(root).get(skillHash);
    return definition == null ? 0L : definition.cooldownMillis();
  }

  static String skillId(Path root, int skillHash) {
    if (root == null) {
      return "";
    }
    Definition definition = load(root).get(skillHash);
    return definition == null || definition.id() == null ? "" : definition.id();
  }

  static long mpCost(Path root, int skillHash) {
    return mpCost(root, skillHash, 0d);
  }

  static long mpCost(Path root, int skillHash, double maxMp) {
    if (root == null) {
      return 0L;
    }
    Definition definition = load(root).get(skillHash);
    if (definition == null || definition.mp() <= 0.0) {
      return 0L;
    }
    double mp = definition.mp();
    if (mp <= 1.0) {
      if (!Double.isFinite(maxMp) || maxMp <= 0.0) {
        return 0L;
      }
      return (long) Math.ceil(mp * maxMp);
    }
    return (long) Math.ceil(mp);
  }

  private static Map<Integer, Definition> readSkillCatalog(Path root) {
    Map<Integer, Definition> definitions = new HashMap<>();
    Set<Integer> ambiguous = new HashSet<>();
    try {
      var manifest = SkillManifest.read(root);
      for (Path file : manifest.files()) {
        readSkillFile(file, manifest.required(), definitions, ambiguous);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot load local skill catalog", failure);
    }
    ambiguous.forEach(definitions::remove);
    return Map.copyOf(definitions);
  }

  private static void readSkillFile(
      Path file, boolean required, Map<Integer, Definition> definitions, Set<Integer> ambiguous)
      throws Exception {
    var lists = CombatXml.children(CombatXml.load(file), "Skills");
    if (lists.size() > 1 || required && lists.isEmpty()) {
      throw new IllegalStateException("Unexpected skill list count");
    }
    for (Element skills : lists) {
      for (Element item : CombatXml.children(skills, "item")) {
        putSkill(item, definitions, ambiguous);
      }
    }
  }

  private static void putSkill(Element item, Map<Integer, Definition> definitions, Set<Integer> ambiguous) {
    var kinds = CombatXml.children(item, "SkillType");
    if (kinds.stream().noneMatch(kind -> "ACTIVE".equals(kind.getAttribute("value")))) {
      return;
    }
    var ids = CombatXml.children(item, "Id");
    if (kinds.size() != 1 || ids.size() != 1) {
      for (Element field : ids) {
        String key = field.getAttribute("value");
        if (!key.isBlank()) {
          ambiguous.add(ItemHash.of(key));
        }
      }
      return;
    }
    String id = ids.getFirst().getAttribute("value");
    if (id.isBlank()) {
      return;
    }
    int hash = ItemHash.of(id);
    Definition parsed = definition(item, id);
    // 后出现的无定义行也使该 ID 不再确定；不依赖 XML 中的行顺序。
    if (parsed == null) {
      ambiguous.add(hash);
      return;
    }
    var before = definitions.putIfAbsent(hash, parsed);
    if (before != null && !before.equals(parsed)) {
      ambiguous.add(hash);
    }
  }

  private static String number(Element fields, String key) {
    var values = CombatXml.children(fields, key);
    if (values.size() != 1) {
      throw new NumberFormatException("Missing or duplicate skill number");
    }
    return values.getFirst().getAttribute("value");
  }

  private static int optionalNonNegativeInt(Element fields, String key) {
    var values = CombatXml.children(fields, key);
    if (values.isEmpty()) {
      return 0;
    }
    if (values.size() != 1) {
      throw new NumberFormatException("Duplicate skill integer");
    }
    int parsed = Integer.parseInt(values.getFirst().getAttribute("value").trim());
    if (parsed < 0) {
      throw new NumberFormatException("Negative skill prerequisite");
    }
    return parsed;
  }

  private static double optionalNonNegativeDouble(Element fields, String key) {
    var values = CombatXml.children(fields, key);
    if (values.isEmpty()) {
      return 0.0;
    }
    if (values.size() != 1) {
      throw new NumberFormatException("Duplicate skill number");
    }
    double parsed = Double.parseDouble(values.getFirst().getAttribute("value").trim());
    if (!Double.isFinite(parsed) || parsed < 0.0) {
      throw new NumberFormatException("Negative or non-finite skill cost");
    }
    return parsed;
  }

  private static Set<String> readUsableClassTypes(Element item) {
    var lists = CombatXml.children(item, "UsableClassTypeList");
    if (lists.isEmpty()) {
      return Set.of();
    }
    Element list = lists.getFirst();
    Set<String> result = new HashSet<>();
    for (Element entry : CombatXml.children(list, "item")) {
      String value = entry.getAttribute("value").trim();
      if (!value.isEmpty()) {
        result.add(value);
      }
    }
    if (!result.isEmpty()) {
      return Set.copyOf(result);
    }
    String raw = list.getAttribute("value").trim();
    for (String token : raw.split("\\|")) {
      String value = token.trim();
      if (!value.isEmpty()) {
        result.add(value);
      }
    }
    return Set.copyOf(result);
  }

  static Definition definition(Element item, String id) {
    var details = CombatXml.children(item, "SkillDetailInfo");
    if (details.size() != 1 || CombatXml.children(item, "ElementalAttribute").size() > 1
        || CombatXml.children(item, "PhysicalAttribute").size() > 1
        || CombatXml.children(item, "OwnerClassType").size() > 1
        || CombatXml.children(item, "UsableClassTypeList").size() > 1) {
      return null;
    }
    Element fields = details.getFirst();
    try {
      int count = Integer.parseInt(number(fields, "AttackNum"));
      int max = Integer.parseInt(number(fields, "MaxLevel"));
      double power = Double.parseDouble(number(fields, "AttackPowerRate"));
      double growth = Double.parseDouble(number(fields, "AttackPowerRatePerLevel"));
      double mp = Double.parseDouble(number(fields, "ConsumeMp"));
      double cooldown = Double.parseDouble(number(fields, "Cooldown"));
      int minLevel = optionalNonNegativeInt(fields, "MinLevelToLearn");
      int learnInterval = optionalNonNegativeInt(fields, "LearnInterval");
      double consumeHp = optionalNonNegativeDouble(fields, "ConsumeHp");
      double consumeExGauge = optionalNonNegativeDouble(fields, "ConsumeDeadlyGauge");
      if (max < 1 || count < 1 || count > 256 || power <= 0 || growth < 0 || mp < 0 || cooldown < 0
          || !Double.isFinite(power + growth + mp + cooldown + consumeHp + consumeExGauge)
          || !Double.isFinite(power + (max - 1) * growth)
          || cooldown * 1e9 >= Long.MAX_VALUE) {
        return null;
      }
      return new Definition(
          id, max, count, power, growth, mp, cooldown,
          CombatXml.val(item, "ElementalAttribute").toUpperCase(Locale.ROOT),
          CombatXml.val(item, "PhysicalAttribute").toUpperCase(Locale.ROOT),
          CombatXml.val(item, "OwnerClassType").trim(),
          readUsableClassTypes(item),
          minLevel,
          learnInterval,
          consumeHp,
          consumeExGauge);
    } catch (NumberFormatException malformed) {
      org.slf4j.LoggerFactory.getLogger(SkillCast.class)
          .warn("Omitting nonnumeric or ambiguous active skill: {}",
              Integer.toUnsignedString(ItemHash.of(id)));
      return null;
    }
  }
}
