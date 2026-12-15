// 【模块职责】从资源目录提取时装、染色及套装显示的静态数据。
// 【上游入口与下游输出】独立加载资源配置，供 AvatarDyes、SoloGuildProgress 查询。
// 【线程模型与不变量】目录载入后供查询，不负责装备归属和扣点。
// 【安全修改指南（供人类与轻量 AI 阅读）】增加配色前核对通道 ID、颜色定义及缺项处理。

package org.jfzr.feature;

import java.nio.file.*;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/** Read only the shipped offline catalogs. External entity/network access is never needed. */
public final class AppearanceCatalog {
  public final Map<Integer, List<Float>> colors;
  public final Set<String> parts, grades, items;
  public final List<Integer> thresholds;
  public final int loginXp, fatigueXp, spPerLevel;
  public final String soloPassive;

  private AppearanceCatalog(Element dye, Element guild) {
    Map<Integer, List<Float>> cmap = new TreeMap<>();
    for (Element child : children(element(dye, "ColorInfoList"), "item")) {
      int index = Integer.parseInt(value(child, "key"));
      String rgba = value(child, "value");
      List<Float> channels =
          Arrays.stream(rgba.substring(1, rgba.length() - 1).split(","))
              .map(text -> Float.parseFloat(text.trim()))
              .toList();
      if (channels.size() != 4
          || channels.stream().anyMatch(x -> !Float.isFinite(x))
          || cmap.put(index, channels) != null) {
        throw new IllegalArgumentException("Invalid dye catalog");
      }
    }
    colors = Map.copyOf(cmap);
    parts = limited(dye, "LimitedEquipPartList");
    grades = limited(dye, "LimitedGradeList");
    items = limited(dye, "LimitedItemList");
    thresholds =
        children(element(guild, "XpTable"), "item").stream()
            .map(inputElement -> Integer.parseInt(inputElement.getAttribute("value")))
            .toList();
    if (thresholds.size() != Integer.parseInt(value(guild, "MaxLevel")) || thresholds.get(0) != 0) {
      throw new IllegalArgumentException("Invalid guild thresholds");
    }

    for (int i = 1; i < thresholds.size(); i++) {
      if (thresholds.get(i) <= thresholds.get(i - 1)) {
        throw new IllegalArgumentException("Non-increasing guild threshold");
      }
    }

    loginXp = Integer.parseInt(value(guild, "ConnectionGainGuildXp"));
    fatigueXp = Integer.parseInt(value(guild, "SpentFatigueGainGuildXp"));
    spPerLevel = Integer.parseInt(value(guild, "SpGainPerLevelUp"));
    soloPassive =
        value(
            children(element(guild, "Skills"), "item").get(0),
            "Id"); // explicitly defined solo default: first native skill
  }

  private static Set<String> limited(Element inputElement, String key) {
    var members = new HashSet<String>();
    for (var currentElement : children(element(inputElement, key), "item")) {
      members.add(currentElement.getAttribute("value"));
    }
    return Set.copyOf(members);
  }

  private static List<Element> children(Element el, String key) {
    var out = new ArrayList<Element>();
    for (Node node = el.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && currentElement.getTagName().equals(key)) {
        out.add(currentElement);
      }
    }
    return out;
  }

  private static Element element(Element el, String key) {
    var els = children(el, key);
    if (els.size() != 1) {
      throw new IllegalArgumentException("Missing or ambiguous element " + key);
    }
    return els.get(0);
  }

  private static String value(Element inputElement, String key) {
    return element(inputElement, key).getAttribute("value");
  }

  private static Element read(Path file, String key) throws Exception {
    var documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
    documentBuilderFactory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    documentBuilderFactory.setXIncludeAware(false);
    try (var in = Files.newInputStream(file)) {
      return element(
          documentBuilderFactory.newDocumentBuilder().parse(in).getDocumentElement(), key);
    }
  }

  public static AppearanceCatalog load(Path root) throws Exception {
    Path path = root.resolve("Common/Database");
    return new AppearanceCatalog(
        read(path.resolve("Item/AvatarDyeColorInfo.xml"), "AvatarDyeColorInfo"),
        read(path.resolve("GuildInfo.xml"), "GuildInfo"));
  }
}
