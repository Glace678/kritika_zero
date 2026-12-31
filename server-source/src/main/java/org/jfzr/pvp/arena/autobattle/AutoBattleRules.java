/* 【模块职责】从原始 AutoBattleInfo.xml 读取对战地图、卡牌、首轮预算和布阵尺寸。
 * 【上游入口与下游输出】AutoBattleRooms 首次处理有效房间请求时载入，只返回已验证的不可变目录。
 * 【线程模型与不变量】通过 DAO 工作线程读取，不写原资源；重复、缺失、非正参数均阻止开局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整目录解析或 SDB 版本后运行 ZenithSocialRegression。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.social.community.SocialBody.require;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ThreadLocalRandom;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

record AutoBattleRules(
    Map<String, Card> cards, List<String> stages, String randomStage,
    int budget, int maxCards, Map<Integer, Integer> maxCardCostByRound, int width, int height) {
  private static final Logger LOG = LoggerFactory.getLogger(AutoBattleRules.class);
  private record Source(String root, String config) {}
  private record Loaded(Source source, Path file, AutoBattleRules rules) {}

  private static volatile Loaded loaded;

  record Card(int cost, String npc, String attackType) {}

  static AutoBattleRules configured() {
    Source requested = source();
    Loaded current = loaded;
    if (current != null && current.source().equals(requested)) {
      return current.rules();
    }
    synchronized (AutoBattleRules.class) {
      current = loaded;
      if (current != null && current.source().equals(requested)) {
        return current.rules();
      }
      Path file = catalogFile(requested);
      AutoBattleRules rules = current != null && current.file().equals(file) ? current.rules() : read(file);
      loaded = new Loaded(requested, file, rules);
      return rules;
    }
  }

  private static Source source() {
    Properties properties = System.getProperties();
    synchronized (properties) {
      String root = properties.getProperty("jfzr.resourceRoot");
      if (root != null && !root.isBlank()) {
        return new Source(root, null);
      }
      root = properties.getProperty("jfzr.resource.root");
      if (root != null && !root.isBlank()) {
        return new Source(root.trim(), null);
      }
      String config = properties.getProperty("jfzr.config");
      return new Source(null, config == null || config.isBlank() ? null : config);
    }
  }

  private static Path catalogFile(Source source) {
    try {
      String root = resourceRoot(source);
      Path folder = Path.of(root.isBlank() ? "../Resource" : root);
      return folder.resolve("Common/Database/AutoBattleInfo.xml").toRealPath();
    } catch (IOException | InvalidPathException failure) {
      LOG.warn("Cannot resolve AutoBattleInfo.xml: {}", failure.getClass().getSimpleName());
      throw new BusinessRejectionException("bad auto battle catalog source");
    }
  }

  private static String resourceRoot(Source source) throws IOException {
    if (source.root() != null) {
      return source.root();
    }
    var properties = new Properties();
    try (var input = source.config() == null ? ServerConfig.class.getResourceAsStream("/config.properties")
        : Files.newInputStream(Path.of(source.config()))) {
      if (input == null) {
        throw new IOException("Missing server configuration");
      }
      properties.load(new InputStreamReader(input, StandardCharsets.UTF_8));
    }
    return properties.getProperty("resource.root", "../Resource").trim();
  }

  private static AutoBattleRules read(Path path) {
    try {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      factory.setExpandEntityReferences(false);
      Element root = factory.newDocumentBuilder().parse(path.toFile()).getDocumentElement();
      require(root.getTagName().equals("allm"), "bad auto battle root");
      return parse(only(root, "AutoBattleInfo"));
    } catch (IOException | SAXException | ParserConfigurationException | NumberFormatException failure) {
      LOG.warn("Cannot load AutoBattleInfo.xml: {}", failure.getMessage());
      throw new BusinessRejectionException("bad auto battle catalog");
    }
  }

  private static AutoBattleRules parse(Element source) {
    Map<String, Card> cards = new LinkedHashMap<>();
    for (Element entry : items(only(source, "Cards"))) {
      String id = field(entry, "key");
      Element value = only(entry, "value");
      Card card = new Card(positive(value, "BattleCost"), field(value, "NpcId"), field(value, "AttackType"));
      require(cards.putIfAbsent(id, card) == null, "duplicate card");
    }
    var stages = new LinkedHashSet<String>();
    for (Element entry : items(only(source, "Stages"))) {
      Element value = only(entry, "value");
      only(value, "RedTeam");
      only(value, "BlueTeam");
      require(stages.add(field(entry, "key")), "duplicate stage");
    }
    Map<Integer, Integer> maxCostByRound = new LinkedHashMap<>();
    for (Element entry : items(only(source, "MaxCardCostInRounds"))) {
      int round = positive(entry, "key");
      int maxCost = positive(entry, "value");
      require(maxCostByRound.putIfAbsent(round, maxCost) == null, "duplicate round cost rule");
    }
    int width = positive(source, "PositionTableWidth");
    int height = positive(source, "PositionTableHeight");
    int maxCards = positive(source, "MaxSelectableCardsCount");
    require(!stages.isEmpty() && !cards.isEmpty() && maxCostByRound.containsKey(1), "incomplete catalog");
    require((long) width * height >= maxCards, "deck does not fit board");
    return new AutoBattleRules(Map.copyOf(cards), List.copyOf(stages), field(source, "RandomStageId"),
        positive(source, "StartingBattleCost"), maxCards, Map.copyOf(maxCostByRound), width, height);
  }

  int maxCardCostForRound(int round) {
    require(round >= 1, "invalid round");
    Integer exact = maxCardCostByRound.get(round);
    if (exact != null) {
      return exact;
    }
    int bestRound = 0;
    int bestCost = 0;
    for (Map.Entry<Integer, Integer> entry : maxCardCostByRound.entrySet()) {
      int key = entry.getKey();
      if (key <= round && key > bestRound) {
        bestRound = key;
        bestCost = entry.getValue();
      }
    }
    require(bestCost > 0, "missing round cost rule");
    return bestCost;
  }

  String stage(String requested) {
    if (randomStage.equals(requested)) {
      return stages.get(ThreadLocalRandom.current().nextInt(stages.size()));
    }
    require(stages.contains(requested), "unknown stage");
    return requested;
  }

  private static List<Element> items(Element element) {
    var items = new java.util.ArrayList<Element>();
    for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child instanceof Element entry) {
        require(entry.getTagName().equals("item"), "expected item");
        items.add(entry);
      }
    }
    return items;
  }

  private static Element only(Element source, String name) {
    Element matching = null;
    for (Node child = source.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child instanceof Element element && name.equals(element.getTagName())) {
        require(matching == null, "duplicate field: " + name);
        matching = element;
      }
    }
    require(matching != null, "missing field: " + name);
    return matching;
  }

  private static String field(Element source, String name) {
    String value = only(source, name).getAttribute("value");
    require(!value.isBlank(), "missing value: " + name);
    return value;
  }

  private static int positive(Element source, String name) {
    int value = Integer.parseInt(field(source, name));
    require(value > 0, "expected positive field: " + name);
    return value;
  }
}
