/*
 * 【模块职责】从原始 AutoBattleInfo.xml 读取对战地图、卡牌、首轮预算和布阵尺寸。
 * 【上游入口与下游输出】AutoBattleRooms 首次处理有效房间请求时载入，只返回已验证的不可变目录。
 * 【线程模型与不变量】通过 DAO 工作线程读取，不写原资源；重复、缺失、非正参数均阻止开局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整目录解析或 SDB 版本后运行 ZenithSocialRegression。
 */
package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.social.community.SocialBody.require;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
    int budget, int maxCards, int maxFirstCost, int width, int height) {
  private static final Logger LOG = LoggerFactory.getLogger(AutoBattleRules.class);
  private static volatile AutoBattleRules loaded;

  record Card(int cost, String npc, String attackType) {}

  static AutoBattleRules configured() {
    AutoBattleRules current = loaded;
    if (current != null) {
      return current;
    }
    synchronized (AutoBattleRules.class) {
      if (loaded == null) {
        Path root = Path.of(ServerConfig.load().resourceRoot());
        loaded = read(root.resolve("Common").resolve("Database").resolve("AutoBattleInfo.xml"));
      }
      return loaded;
    }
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
    int firstCost = 0;
    for (Element entry : items(only(source, "MaxCardCostInRounds"))) {
      if (positive(entry, "key") == 1) {
        require(firstCost == 0, "duplicate first round rule");
        firstCost = positive(entry, "value");
      }
    }
    int width = positive(source, "PositionTableWidth");
    int height = positive(source, "PositionTableHeight");
    int maxCards = positive(source, "MaxSelectableCardsCount");
    require(!stages.isEmpty() && !cards.isEmpty() && firstCost > 0, "incomplete catalog");
    require((long) width * height >= maxCards, "deck does not fit board");
    return new AutoBattleRules(Map.copyOf(cards), List.copyOf(stages), field(source, "RandomStageId"),
        positive(source, "StartingBattleCost"), maxCards, firstCost, width, height);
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
