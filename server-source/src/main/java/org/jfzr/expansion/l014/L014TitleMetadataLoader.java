// 【模块职责】只读加载原版 locale_zh.json、SQLite TitleSubGroupInfo 及静态 XML 称号子组元数据。
// 【上游入口与下游输出】供 L014HiddenAchievementCatalog 构造真实多称号子组规则与 fail-closed 缺失原因清单。
// 【线程模型与不变量】无状态纯只读加载，绝不执行 DDL 或写操作；缺少权威阶梯或数值时严格 fail-closed，严禁伪造数值。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更元数据解析逻辑后运行 L014HiddenAchievementCatalogFidelityTest 与 L014HiddenAchievementConcurrencyTest。

package org.jfzr.expansion.l014;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.RewardItemSpec;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupRule;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupStepSpec;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

final class L014TitleMetadataLoader {
  private static final String LOCALE_RESOURCE = "/locale_zh.json";
  private static final Pattern TITLE_LOCALE_ENTRY =
      Pattern.compile(
          "\"(Title\\.(?:TitleInfo|TitleSubGroupInfo)\\.[^\"]+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

  private static final Map<String, String> LOCALE_SUBGROUP_TITLE_PREFIXES = buildPrefixMap();

  record LocaleBundle(
      Map<String, String> titleNames,
      Map<String, String> titleDescriptions,
      Map<String, String> subGroupNames) {}

  record SubGroupLoadResult(
      Map<String, SubGroupRule> subGroupRules, Map<String, String> failClosedReasons) {}

  private L014TitleMetadataLoader() {}

  private static Map<String, String> buildPrefixMap() {
    Map<String, String> prefixes = new LinkedHashMap<>();
    prefixes.put("TitleB_4", "TitleB_4_");
    prefixes.put("TitleB_5", "TitleB_5_");
    prefixes.put("TitleB_6", "TitleB_6_");
    prefixes.put("Title_HardCoreSet_1_01", "Title_HardCore_1_");
    prefixes.put("Title_HardCoreSet_1_02", "Title_HardCore_2_");
    prefixes.put("Title_HardCoreSet_2_01", "Title_HardCore_3_");
    prefixes.put("Title_HardCoreSet_2_02", "Title_HardCore_4_");
    prefixes.put("Title_HardCoreSet_3_01", "Title_HardCore_5_");
    prefixes.put("Title_HardCoreSet_3_02", "Title_HardCore_6_");
    prefixes.put("Title_HardCoreSet_4_01", "Title_HardCore_7_");
    prefixes.put("Title_HardCoreSet_4_02", "Title_HardCore_8_");
    return Collections.unmodifiableMap(prefixes);
  }

  static LocaleBundle loadLocaleMetadata() {
    Map<String, String> titleNames = new LinkedHashMap<>();
    Map<String, String> titleDescriptions = new LinkedHashMap<>();
    Map<String, String> subGroupNames = new LinkedHashMap<>();
    try (InputStream stream = L014TitleMetadataLoader.class.getResourceAsStream(LOCALE_RESOURCE)) {
      if (stream != null) {
        String content = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        Matcher matcher = TITLE_LOCALE_ENTRY.matcher(content);
        while (matcher.find()) {
          recordLocaleEntry(
              matcher.group(1),
              unescapeJson(matcher.group(2)),
              titleNames,
              titleDescriptions,
              subGroupNames);
        }
      }
    } catch (IOException failure) {
      throw new IllegalStateException("Failed to load " + LOCALE_RESOURCE, failure);
    }
    return new LocaleBundle(
        Collections.unmodifiableMap(titleNames),
        Collections.unmodifiableMap(titleDescriptions),
        Collections.unmodifiableMap(subGroupNames));
  }

  static SubGroupLoadResult buildLocaleFailClosedSubGroups(
      LocaleBundle locale, Set<String> referencedSubGroups) {
    Map<String, SubGroupRule> rules = new LinkedHashMap<>();
    Map<String, String> reasons = new LinkedHashMap<>();
    for (String subGroupId : referencedSubGroups) {
      List<String> members = collectLocaleMembers(locale.titleNames().keySet(), subGroupId);
      rules.put(subGroupId, new SubGroupRule(subGroupId, members, List.of()));
      reasons.put(
          subGroupId,
          members.isEmpty()
              ? "missing authoritative TitleSubGroupInfo member list and step metadata"
              : "missing authoritative step thresholds and reward statuses in locale-only source");
    }
    return new SubGroupLoadResult(
        Collections.unmodifiableMap(rules), Collections.unmodifiableMap(reasons));
  }

  static SubGroupLoadResult loadSubGroupsFromDatabase(
      Connection conn, LocaleBundle locale, Set<String> referencedSubGroups) throws SQLException {
    if (conn == null || !hasTable(conn, "TitleSubGroupInfo")) {
      return buildLocaleFailClosedSubGroups(locale, referencedSubGroups);
    }
    Map<String, List<String>> dbMembers = queryTitleSubGroupMembers(conn);
    Map<String, List<SubGroupStepSpec>> dbSteps = queryAuthoritativeSteps(conn, dbMembers);
    return assembleSubGroups(dbMembers, dbSteps, locale, referencedSubGroups, "database");
  }

  static SubGroupLoadResult loadSubGroupsFromXml(
      Path xmlPath, LocaleBundle locale, Set<String> referencedSubGroups) throws Exception {
    if (xmlPath == null || !Files.isRegularFile(xmlPath)) {
      return buildLocaleFailClosedSubGroups(locale, referencedSubGroups);
    }
    Map<String, List<String>> xmlMembers = new LinkedHashMap<>();
    Map<String, List<SubGroupStepSpec>> xmlSteps = new LinkedHashMap<>();
    Document doc = parseHardenedXml(xmlPath);
    NodeList elements = doc.getElementsByTagName("*");
    for (int i = 0; i < elements.getLength(); i++) {
      Element el = (Element) elements.item(i);
      if ("Apple::Sdb::TitleSubGroupInfo".equals(el.getAttribute("type"))) {
        parseXmlSubGroupElement(el, xmlMembers, xmlSteps);
      }
    }
    return assembleSubGroups(xmlMembers, xmlSteps, locale, referencedSubGroups, "xml");
  }

  private static SubGroupLoadResult assembleSubGroups(
      Map<String, List<String>> sourceMembers,
      Map<String, List<SubGroupStepSpec>> sourceSteps,
      LocaleBundle locale,
      Set<String> referencedSubGroups,
      String sourceLabel) {
    Map<String, SubGroupRule> rules = new LinkedHashMap<>();
    Map<String, String> reasons = new LinkedHashMap<>();
    Set<String> allIds = new LinkedHashSet<>(sourceMembers.keySet());
    allIds.addAll(referencedSubGroups);

    for (String subGroupId : allIds) {
      List<String> members = sourceMembers.get(subGroupId);
      if (members == null) {
        members = collectLocaleMembers(locale.titleNames().keySet(), subGroupId);
      }
      List<SubGroupStepSpec> steps = filterValidSteps(sourceSteps.get(subGroupId), members.size());
      rules.put(subGroupId, new SubGroupRule(subGroupId, members, steps));
      if (members.isEmpty()) {
        reasons.put(subGroupId, "missing authoritative member titles in " + sourceLabel);
      } else if (steps.isEmpty()) {
        reasons.put(subGroupId, "missing authoritative step thresholds/bonuses in " + sourceLabel);
      }
    }
    return new SubGroupLoadResult(
        Collections.unmodifiableMap(rules), Collections.unmodifiableMap(reasons));
  }

  private static Map<String, List<String>> queryTitleSubGroupMembers(Connection conn)
      throws SQLException {
    Map<String, List<String>> members = new LinkedHashMap<>();
    String sql =
        "SELECT Id, TitleList FROM TitleSubGroupInfo "
            + "ORDER BY CASE WHEN src_file='Title/TitleSubGroupInfo_CN.xml' THEN 0 ELSE 1 END, "
            + "row_id";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String id = rs.getString(1);
        if (id != null && !id.isBlank() && !members.containsKey(id)) {
          members.put(id, splitPipeList(rs.getString(2)));
        }
      }
    }
    return members;
  }

  private static Map<String, List<SubGroupStepSpec>> queryAuthoritativeSteps(
      Connection conn, Map<String, List<String>> dbMembers) throws SQLException {
    if (!hasTable(conn, "TitleSubGroupStepRewardInfo")) {
      return Map.of();
    }
    Map<String, List<SubGroupStepSpec>> grouped = new LinkedHashMap<>();
    String sql =
        "SELECT SubGroupId, Step, RequiredTitleCount, RewardItemId, RewardItemQty, RewardStatus "
            + "FROM TitleSubGroupStepRewardInfo ORDER BY SubGroupId, Step";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String subGroupId = rs.getString(1);
        int step = rs.getInt(2);
        int requiredCount = rs.getInt(3);
        if (subGroupId == null || subGroupId.isBlank() || step <= 0 || requiredCount <= 0) {
          continue;
        }
        List<String> members = dbMembers.getOrDefault(subGroupId, List.of());
        if (!members.isEmpty() && requiredCount > members.size()) {
          continue;
        }
        RewardItemSpec box = parseRewardBox(rs.getString(4), rs.getInt(5));
        Map<String, Float> bonuses = parseStatusBonuses(rs.getString(6));
        grouped
            .computeIfAbsent(subGroupId, ignored -> new ArrayList<>())
            .add(new SubGroupStepSpec(step, requiredCount, box, bonuses));
      }
    }
    return grouped;
  }

  private static void parseXmlSubGroupElement(
      Element el,
      Map<String, List<String>> xmlMembers,
      Map<String, List<SubGroupStepSpec>> xmlSteps) {
    String id = childText(el, "Id");
    if (id == null || id.isBlank()) {
      return;
    }
    xmlMembers.put(id, splitPipeList(childText(el, "TitleList")));
    NodeList stepNodes = el.getElementsByTagName("StepReward");
    List<SubGroupStepSpec> steps = new ArrayList<>();
    for (int i = 0; i < stepNodes.getLength(); i++) {
      SubGroupStepSpec parsed = parseXmlStep((Element) stepNodes.item(i));
      if (parsed != null) {
        steps.add(parsed);
      }
    }
    if (!steps.isEmpty()) {
      xmlSteps.put(id, steps);
    }
  }

  private static SubGroupStepSpec parseXmlStep(Element stepEl) {
    int step = parsePositiveInt(childText(stepEl, "Step"));
    int requiredCount = parsePositiveInt(childText(stepEl, "RequiredTitleCount"));
    if (step <= 0 || requiredCount <= 0) {
      return null;
    }
    RewardItemSpec box =
        parseRewardBox(
            childText(stepEl, "RewardItemId"), parsePositiveInt(childText(stepEl, "RewardItemQty")));
    Map<String, Float> bonuses = parseStatusBonuses(childText(stepEl, "RewardStatus"));
    return new SubGroupStepSpec(step, requiredCount, box, bonuses);
  }

  private static Document parseHardenedXml(Path xmlPath) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    try (InputStream in = Files.newInputStream(xmlPath)) {
      return factory.newDocumentBuilder().parse(in);
    }
  }

  private static List<SubGroupStepSpec> filterValidSteps(
      List<SubGroupStepSpec> rawSteps, int memberCount) {
    if (rawSteps == null || rawSteps.isEmpty() || memberCount <= 0) {
      return List.of();
    }
    List<SubGroupStepSpec> valid = new ArrayList<>();
    for (SubGroupStepSpec spec : rawSteps) {
      if (spec.requiredTitleCount() <= memberCount) {
        valid.add(spec);
      }
    }
    return List.copyOf(valid);
  }

  private static List<String> collectLocaleMembers(Set<String> allTitleIds, String subGroupId) {
    String prefix = LOCALE_SUBGROUP_TITLE_PREFIXES.get(subGroupId);
    if (prefix == null) {
      return List.of();
    }
    List<String> matched = new ArrayList<>();
    for (String titleId : allTitleIds) {
      if (titleId.startsWith(prefix)) {
        matched.add(titleId);
      }
    }
    Collections.sort(matched);
    return List.copyOf(matched);
  }

  private static List<String> splitPipeList(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    Set<String> unique = new LinkedHashSet<>();
    for (String token : raw.split("\\|")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        unique.add(trimmed);
      }
    }
    return List.copyOf(unique);
  }

  private static RewardItemSpec parseRewardBox(String itemId, int qty) {
    if (itemId == null || itemId.isBlank() || qty <= 0) {
      return null;
    }
    return new RewardItemSpec(itemId.trim(), qty);
  }

  private static Map<String, Float> parseStatusBonuses(String raw) {
    if (raw == null || raw.isBlank()) {
      return Map.of();
    }
    Map<String, Float> bonuses = new TreeMap<>();
    for (String pair : raw.split("[;,]")) {
      int sep = pair.indexOf('=');
      if (sep <= 0 || sep >= pair.length() - 1) {
        continue;
      }
      String key = pair.substring(0, sep).trim();
      float val = parsePositiveFiniteFloat(pair.substring(sep + 1));
      if (!key.isEmpty() && val > 0.0f) {
        bonuses.put(key, val);
      }
    }
    return Collections.unmodifiableMap(bonuses);
  }

  private static float parsePositiveFiniteFloat(String text) {
    if (text == null || text.isBlank()) {
      return 0.0f;
    }
    try {
      float val = Float.parseFloat(text.trim());
      return Float.isFinite(val) && val > 0.0f ? val : 0.0f;
    } catch (NumberFormatException badNumber) {
      return 0.0f;
    }
  }

  private static String childText(Element parent, String tagName) {
    NodeList nodes = parent.getElementsByTagName(tagName);
    if (nodes.getLength() == 0) {
      return null;
    }
    return nodes.item(0).getTextContent();
  }

  private static int parsePositiveInt(String text) {
    if (text == null || text.isBlank()) {
      return 0;
    }
    try {
      int parsed = Integer.parseInt(text.trim());
      return Math.max(parsed, 0);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void recordLocaleEntry(
      String key,
      String value,
      Map<String, String> titleNames,
      Map<String, String> titleDescriptions,
      Map<String, String> subGroupNames) {
    String[] parts = key.split("\\.");
    if (parts.length < 4) {
      return;
    }
    if ("TitleInfo".equals(parts[1])) {
      if ("Name".equals(parts[3])) {
        titleNames.put(parts[2], value);
      } else if ("ActiveConditionDescription".equals(parts[3])) {
        titleDescriptions.put(parts[2], value);
      }
    } else if ("TitleSubGroupInfo".equals(parts[1]) && "Name".equals(parts[3])) {
      subGroupNames.put(parts[2], value);
    }
  }

  private static String unescapeJson(String raw) {
    if (raw.indexOf('\\') < 0) {
      return raw;
    }
    StringBuilder out = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char ch = raw.charAt(i);
      if (ch == '\\' && i + 1 < raw.length()) {
        out.append(decodeEscape(raw.charAt(++i)));
      } else {
        out.append(ch);
      }
    }
    return out.toString();
  }

  private static char decodeEscape(char escaped) {
    return switch (escaped) {
      case 'n' -> '\n';
      case 'r' -> '\r';
      case 't' -> '\t';
      case '"' -> '"';
      case '\\' -> '\\';
      default -> escaped;
    };
  }
}
