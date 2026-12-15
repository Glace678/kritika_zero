/*
 * 【模块职责】严格限制世界领主源文件的结构、单位、跨表引用和可解释的显式重复。
 * 【上游入口与下游输出】从受限字节流解析 CN 的十个字段，提供已验证的表；不读原件之外的路径。
 * 【线程模型与不变量】解析器仅当前线程使用；工具与在线查询共用相同静态输入，不授权修改状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】遇缺字段、异形或引用歧义应拒绝，不让实体、奖励或首领选项被覆盖。
 */
package org.jfzr.world.zenithboss;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.world.zenithboss.WorldBossCatalog.Encounter;
import org.jfzr.world.zenithboss.WorldBossCatalog.Item;
import org.jfzr.world.zenithboss.WorldBossCatalog.Range;
import org.jfzr.world.zenithboss.WorldBossCatalog.RankBand;
import org.jfzr.world.zenithboss.WorldBossCatalog.Rewards;
import org.jfzr.world.zenithboss.WorldBossCatalog.Slot;
import org.w3c.dom.Element;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

final class WorldBossXml {
  private static final int WEEK_SECONDS = WorldBossCatalog.DAY_SECONDS * 7;
  private static final int LEVEL_LIMIT = 1000;
  private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,160}");
  private static final Pattern RANGE = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  private static final Set<String> ROOT_FIELDS = Set.of("Enable", "Schedules", "BossList", "HpPerLevel",
      "DamageDivideFactor", "ElementalBonusRate", "PhysicalBonusRate", "UpdateInterval", "RewardPerLevel",
      "RewardItems");
  private static final Set<String> REWARD_FIELDS = Set.of("Range", "FinishRewardId", "DamageRewards",
      "GuildRankRewards", "PlayerRankRewards", "PlayerRankPercentRewards");

  record Tables(
      boolean enabled, List<Slot> slots, Map<Integer, Encounter> encounters, Map<Integer, Long> health,
      Map<String, Item> items, Map<Integer, Rewards> tiers, int duplicates, int factor, double elemental,
      double physical, int interval) {}

  private record TierMap(Map<Integer, Rewards> levels, int duplicates) {}

  private WorldBossXml() {}

  static WorldBossCatalog read(byte[] source) {
    check(source.length > 0 && source.length <= WorldBossCatalog.MAX_SOURCE_BYTES, "Source size");
    try {
      var factory = factory();
      var parser = factory.newDocumentBuilder();
      parser.setErrorHandler(new DefaultHandler() {
        @Override
        public void error(SAXParseException failure) throws SAXParseException {
          throw failure;
        }

        @Override
        public void fatalError(SAXParseException failure) throws SAXParseException {
          throw failure;
        }
      });
      var top = parser.parse(new ByteArrayInputStream(source)).getDocumentElement();
      check("allm".equals(top.getTagName()), "XML envelope");
      var root = fields(top, Set.of("WorldBossInfo")).get("WorldBossInfo");
      var data = parse(fields(root, ROOT_FIELDS));
      String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
      return new WorldBossCatalog(data, hash);
    } catch (IllegalArgumentException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalArgumentException("Invalid world boss XML", failure);
    }
  }

  private static DocumentBuilderFactory factory() throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    return factory;
  }

  private static Tables parse(Map<String, Element> fields) {
    String flag = value(fields, "Enable").toLowerCase(Locale.ROOT);
    check("true".equals(flag) || "false".equals(flag), "Enable flag");
    List<Slot> times = schedules(fields.get("Schedules"));
    Map<Integer, Encounter> bosses = encounters(fields.get("BossList"));
    Map<Integer, Long> hp = health(fields.get("HpPerLevel"));
    Map<String, Item> items = items(fields.get("RewardItems"));
    TierMap tiers = tiers(fields.get("RewardPerLevel"), items, hp.keySet());
    check(!"true".equals(flag) || !times.isEmpty(), "Enabled schedule has no slots");
    return new Tables(Boolean.parseBoolean(flag), times, bosses, hp, items, tiers.levels(), tiers.duplicates(),
        number(value(fields, "DamageDivideFactor"), 1, Integer.MAX_VALUE),
        rate(value(fields, "ElementalBonusRate")), rate(value(fields, "PhysicalBonusRate")),
        number(value(fields, "UpdateInterval"), 1, WorldBossCatalog.DAY_SECONDS));
  }

  private static List<Slot> schedules(Element block) {
    var days = new HashSet<DayOfWeek>();
    var slots = new ArrayList<Slot>();
    for (var pair : rows(block)) {
      var data = fields(pair, Set.of("key", "value"));
      var day = DayOfWeek.valueOf(value(data, "key").toUpperCase(Locale.ROOT));
      check(days.add(day), "Duplicate schedule day");
      for (var slot : rows(data.get("value"))) {
        slots.add(slot(day, slot));
      }
    }
    check(days.size() == DayOfWeek.values().length, "Missing schedule day");
    slots.sort(Comparator.comparingInt(WorldBossXml::secondOfWeek));
    for (int i = 0; i < slots.size(); i++) {
      var slot = slots.get(i);
      int next = secondOfWeek(slots.get((i + 1) % slots.size()));
      if (i + 1 == slots.size()) {
        next += WEEK_SECONDS;
      }
      check(secondOfWeek(slot) + slot.seconds() <= next, "Overlapping schedule slots");
    }
    return slots;
  }

  private static Slot slot(DayOfWeek day, Element source) {
    var entry = fields(source, Set.of("StartHourMinute", "PlayTime", "NeedMembers"));
    var start = pair(value(entry, "StartHourMinute"));
    return new Slot(day, LocalTime.of(start[0], start[1]),
        number(value(entry, "PlayTime"), 1, WorldBossCatalog.DAY_SECONDS),
        number(value(entry, "NeedMembers"), 1, Integer.MAX_VALUE));
  }

  private static int secondOfWeek(Slot slot) {
    return (slot.day().getValue() - 1) * WorldBossCatalog.DAY_SECONDS + slot.start().toSecondOfDay();
  }

  private static Map<Integer, Encounter> encounters(Element block) {
    var bosses = new TreeMap<Integer, Encounter>();
    var stages = new HashSet<String>();
    for (var row : rows(block)) {
      var pair = fields(row, Set.of("key", "value"));
      int index = number(value(pair, "key"), 0, LEVEL_LIMIT);
      var attributes = fields(pair.get("value"),
          Set.of("Name", "Cautions", "StageId", "NpcId", "BackImagePath", "BossImagePath"));
      String stage = id(value(attributes, "StageId"));
      String npc = id(value(attributes, "NpcId"));
      check(stages.add(stage), "Duplicate encounter stage");
      put(bosses, index, new Encounter(index, stage, npc));
    }
    consecutive(bosses.keySet(), 0);
    return bosses;
  }

  private static Map<Integer, Long> health(Element block) {
    var levels = new TreeMap<Integer, Long>();
    for (var row : rows(block)) {
      var pair = fields(row, Set.of("key", "value"));
      long amount = Long.parseLong(value(pair, "value"));
      check(amount > 0, "Nonpositive HP");
      put(levels, number(value(pair, "key"), 1, LEVEL_LIMIT), amount);
    }
    consecutive(levels.keySet(), 1);
    return levels;
  }

  private static Map<String, Item> items(Element block) {
    var result = new LinkedHashMap<String, Item>();
    for (var row : rows(block)) {
      var pair = fields(row, Set.of("key", "value"));
      var value = fields(pair.get("value"), Set.of("key", "value"));
      put(result, id(value(pair, "key")),
          new Item(id(value(value, "key")), number(value(value, "value"), 1, 10_000)));
    }
    check(!result.isEmpty(), "Missing reward items");
    return result;
  }

  private static TierMap tiers(Element block, Map<String, Item> items, Set<Integer> health) {
    var result = new TreeMap<Integer, Rewards>();
    var distinct = new HashSet<Rewards>();
    int duplicates = 0;
    for (var row : rows(block)) {
      var rule = tier(row, items);
      if (!distinct.add(rule)) {
        duplicates++;
        continue;
      }
      for (int level = rule.level().first(); level <= rule.level().last(); level++) {
        put(result, level, rule);
      }
    }
    check(result.keySet().equals(health), "Reward and HP levels differ");
    return new TierMap(result, duplicates);
  }

  private static Rewards tier(Element row, Map<String, Item> items) {
    var values = fields(row, REWARD_FIELDS);
    var level = range(value(values, "Range"));
    check(level.first() > 0 && level.last() <= LEVEL_LIMIT, "Invalid reward level");
    return new Rewards(level, reference(value(values, "FinishRewardId"), items),
        rewards(values.get("DamageRewards"), items, 0, 100),
        rewards(values.get("GuildRankRewards"), items, 1, LEVEL_LIMIT),
        bands(values.get("PlayerRankRewards"), items, 1, LEVEL_LIMIT),
        bands(values.get("PlayerRankPercentRewards"), items, 0, 100));
  }

  private static Map<Integer, String> rewards(Element block, Map<String, Item> items, int min, int max) {
    var results = new TreeMap<Integer, String>();
    for (var line : rows(block)) {
      var data = fields(line, Set.of("key", "value"));
      put(results, number(value(data, "key"), min, max), reference(value(data, "value"), items));
    }
    check(!results.isEmpty(), "Missing threshold rules");
    return results;
  }

  private static List<RankBand> bands(Element block, Map<String, Item> items, int min, int max) {
    var results = new ArrayList<RankBand>();
    for (var row : rows(block)) {
      var data = fields(row, Set.of("ConditionRange", "RewardId"));
      var band = range(value(data, "ConditionRange"));
      check(band.first() >= min && band.last() <= max, "Rank outside domain");
      results.add(new RankBand(band, reference(value(data, "RewardId"), items)));
    }
    results.sort(Comparator.comparingInt(r -> r.range().first()));
    int previous = min - 1;
    for (var row : results) {
      check(row.range().first() == previous + 1, "Rank overlap or gap");
      previous = row.range().last();
    }
    check(!results.isEmpty(), "Missing rank rules");
    return results;
  }

  private static void consecutive(Set<Integer> source, int first) {
    check(!source.isEmpty(), "Empty mapping");
    for (int key = first; key < first + source.size(); key++) {
      check(source.contains(key), "Nonconsecutive mapping");
    }
  }

  private static <K, V> void put(Map<K, V> target, K key, V value) {
    check(target.putIfAbsent(key, value) == null, "Repeated mapping key");
  }

  private static Range range(String text) {
    int[] values = pair(text);
    return new Range(values[0], values[1]);
  }

  private static int[] pair(String text) {
    var matches = RANGE.matcher(text);
    check(matches.matches(), "Invalid pair");
    return new int[] {Integer.parseInt(matches.group(1)), Integer.parseInt(matches.group(2))};
  }

  private static String reference(String reward, Map<String, Item> items) {
    check(items.containsKey(reward), "Unknown reward reference");
    return reward;
  }

  private static String id(String value) {
    check(ID.matcher(value).matches(), "Invalid original identifier");
    return value;
  }

  private static double rate(String value) {
    double rate = Double.parseDouble(value);
    check(Double.isFinite(rate) && rate > 0, "Invalid rate");
    return rate;
  }

  private static int number(String value, int minimum, int maximum) {
    int result = Integer.parseInt(value);
    check(result >= minimum && result <= maximum, "Scalar outside domain");
    return result;
  }

  private static Map<String, Element> fields(Element root, Set<String> expected) {
    var result = new LinkedHashMap<String, Element>();
    for (var tag : children(root)) {
      put(result, tag.getTagName(), tag);
    }
    check(result.keySet().equals(expected), "Unexpected schema fields");
    return result;
  }

  private static List<Element> rows(Element root) {
    List<Element> result = children(root);
    check(result.stream().allMatch(x -> x.getTagName().equals("item")), "Unexpected row field");
    return result;
  }

  private static List<Element> children(Element root) {
    var result = new ArrayList<Element>();
    for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element child) {
        result.add(child);
      } else if (node.getNodeType() == org.w3c.dom.Node.TEXT_NODE) {
        check(node.getTextContent().isBlank(), "Unexpected XML text");
      }
    }
    return result;
  }

  private static String value(Map<String, Element> values, String key) {
    Element element = values.get(key);
    check(element != null && element.hasAttribute("value") && children(element).isEmpty(), "Missing scalar field");
    return element.getAttribute("value").strip();
  }

  private static void check(boolean allowed, String reason) {
    if (!allowed) {
      throw new IllegalArgumentException("World boss catalog: " + reason);
    }
  }
}
