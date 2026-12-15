// 【模块职责】仅为原 RaidInfo 指定地图计算本地单人辅助规则。
// 【上游入口与下游输出】StageCombatState 读取占点、协助与数值调整，得到 Resolution。
// 【线程模型与不变量】按已证地图及参与人数处理，不生成虚拟角色或命中。
// 【安全修改指南（供人类与轻量 AI 阅读）】校验地图和占点来源，不能在非 Raid 地图默认启用。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/**
 * Offline-only assistance policy. Only active on maps actually enumerated in RaidInfo. No fake
 * player serials, completion packets, invulnerability or bypassing stage gates.
 */
public final class SoloRaidDirector {
  private SoloRaidDirector() {}

  /** Offline assists, never a declaration that a native switch was pressed. */
  public enum Assist {
    PLATES,
    SPLIT_DAMAGE,
    RELAY,
    INTERRUPT,
    LINK,
    ESCORT,
    ENRAGE,
    STANDARD
  }

  public record Resolution(int allies, double share, double window, double resistance) {}

  public record Rule(String region, int step, int members, int seconds) {
    public Rule {
      if (members < 1 || members > 16 || seconds < 1 || step < 1) {
        throw new IllegalArgumentException("Raid table out of range");
      }
    }

    public double hpScale() {
      return 1.0 / (1 + .78 * (members - 1));
    }

    public double attackScale() {
      return .55 + .45 / Math.sqrt(members);
    }

    /** Helpers cover other positions only while the real player is participating. */
    public int occupied(int required, boolean playerOnPoint) {
      if (required < 1) {
        throw new IllegalArgumentException("required");
      }

      return playerOnPoint ? Math.min(members, required) : 0;
    }

    public double share(double damage, int required, boolean playerOnPoint) {
      return damage / Math.max(1, occupied(required, playerOnPoint));
    }

    public Assist assist() {
      return switch (region) {
        case "RgRd01" -> Assist.PLATES;
        case "RgRd02" -> Assist.SPLIT_DAMAGE;
        case "RgRd03" -> Assist.RELAY;
        case "RgRd04" -> Assist.INTERRUPT;
        case "RgRd05" -> Assist.LINK;
        case "RgRd06" -> Assist.ESCORT;
        case "RgRd07" -> Assist.ENRAGE;
        default -> Assist.STANDARD;
      };
    }

    public Resolution resolve(int required, boolean onPoint, double incoming, double window) {
      if (!(window > 0 && incoming >= 0 && Double.isFinite(window + incoming))) {
        throw new IllegalArgumentException();
      }

      int helpers = occupied(required, onPoint);
      if (!onPoint) {
        return new Resolution(0, incoming, window, 1);
      }

      return switch (assist()) {
        case PLATES -> new Resolution(helpers - 1, incoming, window, 1);
        case SPLIT_DAMAGE ->
            new Resolution(helpers - 1, share(incoming, required, true), window, 1);
        case RELAY -> new Resolution(0, incoming, window * Math.sqrt(helpers), 1);
        case INTERRUPT -> new Resolution(0, incoming, window * 1.35, 1. / Math.sqrt(helpers));
        case LINK -> new Resolution(helpers - 1, share(incoming, required, true), window * 1.15, 1);
        case ESCORT -> new Resolution(0, incoming * .75, window * 1.25, .85);
        case ENRAGE -> new Resolution(0, incoming, window * 1.2, .8);
        default -> new Resolution(0, incoming, window, 1);
      };
    }

    public double phaseSupport(double bossHealth, long elapsedSeconds) {
      if (elapsedSeconds < 0 || !(bossHealth >= 0 && bossHealth <= 1)) {
        throw new IllegalArgumentException();
      }

      double behind = bossHealth - Math.max(0, 1.0 - (double) elapsedSeconds / seconds);
      double assistance =
          switch (assist()) {
            case PLATES -> .03 * (members - 1) / members;
            case SPLIT_DAMAGE -> bossHealth <= .5 ? .05 : 0;
            case RELAY -> step > 1 ? .08 : 0;
            case INTERRUPT -> behind > 0 ? .10 : 0;
            case LINK -> bossHealth <= .75 ? .06 : 0;
            case ESCORT -> elapsedSeconds > seconds / 2 ? .09 : 0;
            case ENRAGE -> bossHealth <= .25 ? .20 : 0;
            default -> 0;
          };
      return 1.0 + Math.clamp(behind, 0, .45) + (bossHealth <= .25 ? .12 : 0) + assistance;
    }
  }

  private static final Map<Path, Map<String, Rule>> CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  public static Map<String, Rule> catalog(Path root) {
    return CACHE.computeIfAbsent(root.toAbsolutePath().normalize(), SoloRaidDirector::parse);
  }

  private static String field(Element element, String name) {
    for (var node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && name.equals(currentElement.getTagName())) {
        return currentElement.getAttribute("value");
      }
    }

    throw new IllegalArgumentException("Missing " + name);
  }

  private static int value(Element element, String field) {
    return Integer.parseInt(field(element, field));
  }

  private static Map<String, Rule> parse(Path root) {
    Path file = root.resolve("Common/Database/RaidInfo_CN.xml");
    if (!Files.isRegularFile(file)) {
      return Map.of();
    }

    try {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      byte[] bytes = Files.readAllBytes(file);
      var charset =
          bytes.length > 1 && (bytes[0] == -1 || bytes[0] == -2)
              ? StandardCharsets.UTF_16
              : StandardCharsets.UTF_8;
      String text = new String(bytes, charset);
      var source = new InputSource(new java.io.StringReader(text.substring(text.indexOf('<'))));
      var doc = factory.newDocumentBuilder().parse(source);
      var map = new LinkedHashMap<String, Rule>();
      var lists = doc.getElementsByTagName("StageInfos");
      for (int i = 0; i < lists.getLength(); ++i) {
        add((Element) lists.item(i), map);
      }

      return Map.copyOf(map);
    } catch (Exception ex) {
      throw new IllegalArgumentException("Malformed raid rules", ex);
    }
  }

  private static void add(Element list, Map<String, Rule> map) {
    Element step = (Element) list.getParentNode();
    Element region = (Element) step.getParentNode().getParentNode().getParentNode();
    var rule =
        new Rule(
            field((Element) region.getParentNode(), "key"),
            value((Element) step.getParentNode(), "key"),
            value(region, "MaxMemberSize"),
            value(step, "ClearLimitSeconds"));
    // Shared maps: choose first occurrence in declared step order. Never multiply rewards.
    for (var node = list.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element item && item.getTagName().equals("item")) {
        map.putIfAbsent(field(item, "key"), rule);
      }
    }
  }
}
