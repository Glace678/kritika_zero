/* 【模块职责】从 SQLite SDB 表、ItemInfo 列与原版 EnchantInfo XML 解析附魔词条、数值与允许部位。
 * 【上游入口与下游输出】仅由同包 EnchantService 调用；无写操作，缺失有效配置时返回 null 拒绝回退。
 * 【线程模型与不变量】XML 目录按规范化根路径只读缓存；所有增幅类型、数值范围与目标部位均严格校验。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更解析规则后跑 EnchantIsolationRegression 与 PhaseDProgressionRegression。
 */

package org.jfzr.economy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.w3c.dom.Element;

final class EnchantSdbResolver {
  private static final Set<String> VALID_INCREASE_TYPES = Set.of("ADD", "RATE", "PLUS");
  private static final Pattern RANGE_PATTERN =
      Pattern.compile("\\(\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*,\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*\\)");
  private static final Map<Path, Map<String, EnchantSpec>> XML_CACHE = new ConcurrentHashMap<>();

  record EnchantSpec(
      String enchantId,
      String statKey,
      String increaseType,
      float minValue,
      float maxValue,
      float relativeRate,
      Set<String> allowedParts) {
    float rollValue(RandomGenerator rng) {
      if (minValue == maxValue) {
        return minValue;
      }
      float rolled = minValue + (rng.nextFloat() * (maxValue - minValue));
      return Math.round(rolled * 10000.0f) / 10000.0f;
    }
  }

  private EnchantSdbResolver() {}

  static String canonicalPart(String rawPart) {
    if (rawPart == null) {
      return "";
    }
    String norm = rawPart.trim().toUpperCase(Locale.ROOT);
    if ("EARRING".equals(norm)) {
      return "EAR";
    }
    if ("NECKLACE".equals(norm)) {
      return "NECK";
    }
    if ("RING".equals(norm)) {
      return "FINGER";
    }
    return norm;
  }

  static EnchantSpec resolve(
      Connection conn,
      String itemId,
      String paramsKey,
      String paramsVal,
      String statusKey,
      String statusVal,
      Path resourceRoot)
      throws SQLException {
    Map<String, String> params = parsePairs(paramsKey, paramsVal);
    String explicitEnchantId = firstNonBlank(params.get("EnchantId"));
    String lookupId = explicitEnchantId != null ? explicitEnchantId : itemId;

    EnchantSpec fromTable = resolveFromSqlTable(conn, lookupId);
    if (fromTable != null) {
      return fromTable;
    }
    if (lookupId != null && !lookupId.isBlank() && resourceRoot != null) {
      EnchantSpec fromXml = loadXmlCatalog(resourceRoot).get(lookupId);
      if (fromXml != null) {
        return fromXml;
      }
    }
    return resolveFromItemColumns(lookupId, params, statusKey, statusVal);
  }

  private static EnchantSpec resolveFromSqlTable(Connection conn, String enchantId)
      throws SQLException {
    if (enchantId == null || enchantId.isBlank() || !TradeModels.tableExists(conn, "EnchantInfo")) {
      return null;
    }
    boolean hasParts = TradeModels.columnExists(conn, "EnchantInfo", "AvailableEquipPartInfos");
    boolean hasStatKey = TradeModels.columnExists(conn, "EnchantInfo", "StatKey");
    boolean hasIncType = TradeModels.columnExists(conn, "EnchantInfo", "IncreaseType");
    boolean hasStatVal = TradeModels.columnExists(conn, "EnchantInfo", "StatValue");
    boolean hasRelRate = TradeModels.columnExists(conn, "EnchantInfo", "RelativeRate");
    String sql =
        "SELECT row_id,"
            + (hasParts ? "COALESCE(AvailableEquipPartInfos,'')," : "'',")
            + (hasStatKey ? "COALESCE(StatKey,'')," : "'',")
            + (hasIncType ? "COALESCE(IncreaseType,'')," : "'',")
            + (hasStatVal ? "COALESCE(StatValue,'')," : "'',")
            + (hasRelRate ? "COALESCE(RelativeRate,'0') " : "'0' ")
            + "FROM EnchantInfo WHERE Id=? ORDER BY row_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, enchantId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long rowId = rs.getLong(1);
        Set<String> parts = parseParts(rs.getString(2));
        EnchantSpec childSpec = resolveFromIncreaseStatus(conn, enchantId, rowId, parts);
        if (childSpec != null) {
          return childSpec;
        }
        return buildSpec(
            enchantId, rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), parts);
      }
    }
  }

  private static EnchantSpec resolveFromIncreaseStatus(
      Connection conn, String enchantId, long parentRowId, Set<String> parts) throws SQLException {
    if (parts.isEmpty() || !TradeModels.tableExists(conn, "IncreaseStatus")) {
      return null;
    }
    boolean hasRel = TradeModels.columnExists(conn, "IncreaseStatus", "RelativeRate");
    String sql =
        "SELECT Id,IncreaseType,Value,"
            + (hasRel ? "COALESCE(RelativeRate,'0') " : "'0' ")
            + "FROM IncreaseStatus WHERE _parent_table='EnchantInfo' "
            + "AND CAST(_parent_row_id AS INTEGER)=? "
            + "ORDER BY CAST(COALESCE(_ordinal,'0') AS INTEGER), row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, parentRowId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return buildSpec(
            enchantId, rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), parts);
      }
    }
  }

  private static EnchantSpec resolveFromItemColumns(
      String enchantId, Map<String, String> params, String statusKey, String statusVal) {
    Set<String> parts =
        parseParts(
            firstNonBlank(
                params.get("AvailableEquipPartInfos"),
                params.get("AvailableEquipParts"),
                params.get("TargetEquipPart"),
                params.get("EquipParts"),
                params.get("EquipPart")));
    if (parts.isEmpty()) {
      return null;
    }
    String statKey = firstNonBlank(
        firstPipeToken(statusKey),
        params.get("StatKey"),
        params.get("StatusKey"),
        params.get("StatusId"));
    String statVal = firstNonBlank(
        firstPipeToken(statusVal),
        params.get("ValueRange"),
        params.get("StatValue"),
        params.get("Value"));
    String incType = firstNonBlank(params.get("IncreaseType"), "ADD");
    String relRate = firstNonBlank(params.get("RelativeRate"), "0");
    return buildSpec(enchantId, statKey, incType, statVal, relRate, parts);
  }

  private static EnchantSpec buildSpec(
      String enchantId,
      String statKey,
      String increaseType,
      String rawValue,
      String rawRelRate,
      Set<String> parts) {
    if (enchantId == null || enchantId.isBlank() || parts.isEmpty()) {
      return null;
    }
    String cleanKey = statKey == null ? "" : statKey.trim();
    String cleanInc = increaseType == null ? "" : increaseType.trim().toUpperCase(Locale.ROOT);
    if (cleanKey.isEmpty() || !VALID_INCREASE_TYPES.contains(cleanInc)) {
      return null;
    }
    float[] range = parseRange(rawValue);
    float relRate = parseFiniteFloat(rawRelRate, Float.NaN);
    if (range == null || !Float.isFinite(relRate)) {
      return null;
    }
    return new EnchantSpec(enchantId, cleanKey, cleanInc, range[0], range[1], relRate, parts);
  }

  private static Map<String, EnchantSpec> loadXmlCatalog(Path resourceRoot) {
    Path normalized = resourceRoot.toAbsolutePath().normalize();
    return XML_CACHE.computeIfAbsent(normalized, EnchantSdbResolver::parseXmlCatalog);
  }

  private static Map<String, EnchantSpec> parseXmlCatalog(Path resourceRoot) {
    Path dbDir = resourceRoot.resolve("Common/Database");
    if (!Files.isDirectory(dbDir)) {
      return Map.of();
    }
    List<String> files = resolveEnchantXmlFiles(dbDir);
    Map<String, EnchantSpec> catalog = new LinkedHashMap<>();
    for (String relPath : files) {
      Path xmlPath = dbDir.resolve(relPath).normalize();
      if (xmlPath.startsWith(dbDir) && Files.isRegularFile(xmlPath)) {
        loadSingleXmlFile(xmlPath, catalog);
      }
    }
    return Map.copyOf(catalog);
  }

  private static List<String> resolveEnchantXmlFiles(Path dbDir) {
    Path listPath = dbDir.resolve("EnchantInfoList.xml");
    if (!Files.isRegularFile(listPath)) {
      return List.of("Item/EnchantInfo.xml", "Item/EnchantInfo_CN.xml", "Item/EnchantInfo_Wappen_CN.xml");
    }
    try {
      Element root = SdbEconomyXml.only(SdbEconomyXml.read(dbDir, "EnchantInfoList.xml"));
      List<String> out = new ArrayList<>();
      for (Element item : SdbEconomyXml.kids(root, "item")) {
        out.add(SdbEconomyXml.file(item));
      }
      return List.copyOf(out);
    } catch (Exception ex) {
      throw new IllegalStateException("Failed to parse EnchantInfoList.xml", ex);
    }
  }

  private static void loadSingleXmlFile(Path xmlPath, Map<String, EnchantSpec> out) {
    try {
      String text = decodeXmlText(Files.readAllBytes(xmlPath));
      for (String docText : splitTrailingFragment(text)) {
        String clean = stripXmlDeclaration(docText);
        Element root = SdbEconomyXml.read(new ByteArrayInputStream(clean.getBytes(StandardCharsets.UTF_8)));
        parseEnchantElements(SdbEconomyXml.only(root), out);
      }
    } catch (Exception ex) {
      throw new IllegalStateException("Failed to parse enchant SDB XML: " + xmlPath.getFileName(), ex);
    }
  }

  private static void parseEnchantElements(Element listEl, Map<String, EnchantSpec> out) {
    for (Element item : SdbEconomyXml.kids(listEl, "item")) {
      if (!"Apple::Sdb::EnchantInfo".equals(item.getAttribute("type"))) {
        continue;
      }
      String id = SdbEconomyXml.value(item, "Id");
      Set<String> parts = readXmlParts(SdbEconomyXml.child(item, "AvailableEquipPartInfos"));
      List<Element> statuses = SdbEconomyXml.kids(SdbEconomyXml.child(item, "Statuses"), "item");
      if (id.isEmpty() || parts.isEmpty() || statuses.isEmpty()) {
        continue;
      }
      Element first = statuses.get(0);
      String statKey = SdbEconomyXml.value(first, "Id");
      String incType = SdbEconomyXml.value(first, "IncreaseType");
      String rawVal = SdbEconomyXml.value(first, "Value");
      String relRate = firstNonBlank(SdbEconomyXml.value(first, "RelativeRate"), "0");
      EnchantSpec spec = buildSpec(id, statKey, incType, rawVal, relRate, parts);
      if (spec != null) {
        out.put(id, spec);
      }
    }
  }

  private static Set<String> readXmlParts(Element container) {
    Set<String> parts = new LinkedHashSet<>();
    for (Element group : SdbEconomyXml.kids(container, "item")) {
      String direct = group.getAttribute("value");
      if (!direct.isBlank()) {
        parts.add(canonicalPart(direct));
      }
      for (Element leaf : SdbEconomyXml.kids(group, "item")) {
        String val = leaf.getAttribute("value");
        if (!val.isBlank()) {
          parts.add(canonicalPart(val));
        }
      }
    }
    return Set.copyOf(parts);
  }

  private static String decodeXmlText(byte[] raw) {
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    }
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
      return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
    }
    String utf8 = new String(raw, StandardCharsets.UTF_8);
    return utf8.startsWith("\uFEFF") ? utf8.substring(1) : utf8;
  }

  private static List<String> splitTrailingFragment(String text) {
    int closeIdx = text.indexOf("</allm>");
    if (closeIdx < 0) {
      return List.of(text);
    }
    String head = text.substring(0, closeIdx + "</allm>".length());
    String tail = text.substring(closeIdx + "</allm>".length()).trim();
    if (tail.isEmpty()) {
      return List.of(head);
    }
    return List.of(head, "<allm><EnchantInfo>" + tail + "</EnchantInfo></allm>");
  }

  private static String stripXmlDeclaration(String xml) {
    String trimmed = xml.trim();
    if (trimmed.startsWith("<?xml")) {
      int end = trimmed.indexOf("?>");
      if (end > 0) {
        return trimmed.substring(end + 2).trim();
      }
    }
    return trimmed;
  }

  private static Map<String, String> parsePairs(String keysRaw, String valsRaw) {
    if (keysRaw == null || keysRaw.isBlank() || valsRaw == null || valsRaw.isBlank()) {
      return Map.of();
    }
    String[] keys = keysRaw.split("\\|", -1);
    String[] vals = valsRaw.split("\\|", -1);
    if (keys.length != vals.length) {
      return Map.of();
    }
    Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i < keys.length; i++) {
      String k = keys[i].trim();
      String v = vals[i].trim();
      if (!k.isEmpty() && !v.isEmpty()) {
        out.putIfAbsent(k, v);
      }
    }
    return out;
  }

  private static Set<String> parseParts(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> parts = new LinkedHashSet<>();
    for (String token : raw.split("[|,;\\s]+")) {
      String norm = canonicalPart(token);
      if (!norm.isEmpty()) {
        parts.add(norm);
      }
    }
    return Set.copyOf(parts);
  }

  private static float[] parseRange(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String trimmed = raw.trim();
    Matcher m = RANGE_PATTERN.matcher(trimmed);
    if (m.matches()) {
      float lo = parseFiniteFloat(m.group(1), Float.NaN);
      float hi = parseFiniteFloat(m.group(2), Float.NaN);
      if (!Float.isFinite(lo) || !Float.isFinite(hi) || lo > hi || (lo == 0.0f && hi == 0.0f)) {
        return null;
      }
      return new float[] {lo, hi};
    }
    float single = parseFiniteFloat(trimmed, Float.NaN);
    if (!Float.isFinite(single) || single == 0.0f) {
      return null;
    }
    return new float[] {single, single};
  }

  private static float parseFiniteFloat(String raw, float fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      float parsed = Float.parseFloat(raw.trim());
      return Float.isFinite(parsed) ? parsed : fallback;
    } catch (NumberFormatException ex) {
      return fallback;
    }
  }

  private static String firstPipeToken(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String token = raw.split("\\|", -1)[0].trim();
    return token.isEmpty() ? null : token;
  }

  private static String firstNonBlank(String... candidates) {
    for (String c : candidates) {
      if (c != null && !c.isBlank()) {
        return c.trim();
      }
    }
    return null;
  }
}
