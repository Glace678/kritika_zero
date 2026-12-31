// 【模块职责】有界解析 DailyTodoSupportInfo.xml 中的重置上限、扣费与槽位配置。
// 【上游入口与下游输出】L010DailyTodoResetService 加载原版重置策略，缺表时安全降级为拒绝重置。
// 【线程模型与不变量】不可变配置值对象；禁用 XML DTD/外部实体，绝不硬编码魔改奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更标签解析后运行 L010DailyTodoWorkflowTest 验证缺表降级与扣费边界。

package org.jfzr.expansion.l010;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/** Read-only bounded loader for vanilla DailyTodo reset limits and fee configuration. */
public final class L010DailyTodoConfig {
  private static final long MAX_XML_BYTES = 16L * 1024L * 1024L;
  private static final int MAX_ALLOWED_RESETS = 10;

  private L010DailyTodoConfig() {}

  public record ResetPolicy(
      boolean configured,
      int maxUserResetCount,
      int goldCost,
      String ticketItemId,
      int ticketCount,
      int dailySlotCount) {
    public ResetPolicy {
      ticketItemId = ticketItemId == null ? "" : ticketItemId.strip();
      if (maxUserResetCount < 0 || maxUserResetCount > MAX_ALLOWED_RESETS) {
        throw new IllegalArgumentException("Invalid maxUserResetCount: " + maxUserResetCount);
      }
      if (goldCost < 0 || ticketCount < 0 || dailySlotCount < 0) {
        throw new IllegalArgumentException("Negative daily reset policy parameter");
      }
    }

    public static ResetPolicy unconfigured() {
      return new ResetPolicy(false, 0, 0, "", 0, 0);
    }

    public boolean hasTicketCost() {
      return !ticketItemId.isEmpty() && ticketCount > 0;
    }

    public boolean hasGoldCost() {
      return goldCost > 0;
    }

    public boolean isResettable() {
      return configured && maxUserResetCount > 0 && (hasGoldCost() || hasTicketCost());
    }
  }

  public static ResetPolicy load(Path resourceRoot) {
    if (resourceRoot == null) {
      return ResetPolicy.unconfigured();
    }
    try {
      Element support = loadSupportElement(resourceRoot);
      if (support == null) {
        return ResetPolicy.unconfigured();
      }
      int maxReset = firstInt(support, List.of("MaxUserResetCount"), 0);
      if (maxReset <= 0 || maxReset > MAX_ALLOWED_RESETS) {
        return ResetPolicy.unconfigured();
      }
      int goldCost = firstInt(support, List.of("UserResetGold", "ResetGold", "ResetCostGold"), 0);
      String ticketId =
          firstString(support, List.of("UserResetItemId", "ResetItemId", "ResetTicketItemId"));
      int defaultTicketCount = ticketId.isEmpty() ? 0 : 1;
      int ticketCount =
          firstInt(
              support,
              List.of("UserResetItemCount", "ResetItemCount", "ResetTicketCount"),
              defaultTicketCount);
      int slotCount =
          firstInt(support, List.of("DailyActiveSlotCount", "ActiveDailyCount", "DailyMissionCount"), 0);
      if (goldCost < 0 || ticketCount < 0 || slotCount < 0) {
        return ResetPolicy.unconfigured();
      }
      if (!ticketId.isEmpty() && !ticketId.matches("[A-Za-z0-9_.:-]{1,160}")) {
        return ResetPolicy.unconfigured();
      }
      return new ResetPolicy(true, maxReset, goldCost, ticketId, ticketCount, slotCount);
    } catch (IOException | IllegalArgumentException invalidOrMissing) {
      return ResetPolicy.unconfigured();
    }
  }

  private static Element loadSupportElement(Path resourceRoot) throws IOException {
    Path dbRoot = resourceRoot.resolve("Common/Database");
    if (!Files.isDirectory(dbRoot)) {
      return null;
    }
    Path realRoot = dbRoot.toRealPath();
    Path file = realRoot.resolve("DailyTodo/DailyTodoSupportInfo.xml").normalize();
    if (!Files.isRegularFile(file)) {
      return null;
    }
    Path realFile = file.toRealPath();
    if (!realFile.startsWith(realRoot) || Files.size(realFile) > MAX_XML_BYTES) {
      throw new IOException("DailyTodoSupportInfo.xml outside bounds");
    }
    return parseXmlRootChild(Files.readAllBytes(realFile));
  }

  private static Element parseXmlRootChild(byte[] bytes) throws IOException {
    try {
      boolean utf16 =
          bytes.length >= 2
              && ((bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe)
                  || (bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff));
      String xml = new String(bytes, utf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
      if (xml.startsWith("\ufeff")) {
        xml = xml.substring(1);
      }
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      factory.setXIncludeAware(false);
      factory.setExpandEntityReferences(false);
      var doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
      Element docEl = doc.getDocumentElement();
      for (var node = docEl.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element el) {
          return el;
        }
      }
      return null;
    } catch (Exception ex) {
      throw new IOException("Failed to parse DailyTodoSupportInfo.xml", ex);
    }
  }

  private static String firstString(Element root, List<String> tags) {
    for (String tag : tags) {
      String val = childValue(root, tag);
      if (!val.isEmpty()) {
        return val;
      }
    }
    return "";
  }

  private static int firstInt(Element root, List<String> tags, int defaultValue) {
    for (String tag : tags) {
      String val = childValue(root, tag);
      if (!val.isEmpty()) {
        return Integer.parseInt(val);
      }
    }
    return defaultValue;
  }

  private static String childValue(Element root, String tag) {
    for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element el && tag.equals(el.getTagName())) {
        String raw = el.hasAttribute("value") ? el.getAttribute("value") : el.getTextContent();
        return raw == null ? "" : raw.strip();
      }
    }
    return "";
  }
}
