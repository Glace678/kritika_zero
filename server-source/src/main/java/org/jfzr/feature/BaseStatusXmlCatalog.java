// 【模块职责】安全加载并按文件时间戳缓存外部基础属性与属性石覆盖 XML 规则。
// 【上游入口与下游输出】BaseStatusProgressionService 读取白名单、步长上限、材料金币与冷却配置；缺失即 fail-closed。
// 【线程模型与不变量】禁用 DTD 与外部实体防 XXE；缓存按 mtime:size 自动失效，绝不回退硬编码数值。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改解析字段后运行 BaseStatusProgressionRegression 核对缺失 XML 拒绝与合法规则读取。

package org.jfzr.feature;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class BaseStatusXmlCatalog {
  private static final Logger LOG = LoggerFactory.getLogger(BaseStatusXmlCatalog.class);
  private static final ConcurrentHashMap<String, CachedBaseRules> BASE_CACHE =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, CachedOverrideRules> OVERRIDE_CACHE =
      new ConcurrentHashMap<>();

  private BaseStatusXmlCatalog() {}

  record BaseStatusRule(
      String statusId,
      float initialValue,
      float increaseStep,
      float maxValue,
      int maxSteps,
      long increaseGoldCost,
      String increaseMaterialItemId,
      int increaseMaterialCount,
      long changeGoldCost,
      String changeMaterialItemId,
      int changeMaterialCount,
      long cooldownMs) {}

  record OverrideRule(
      String stoneItemId,
      String statusId,
      float minValue,
      float maxValue,
      float value,
      long goldCost,
      int materialCount) {}

  private record CachedBaseRules(String stamp, Map<String, Map<String, BaseStatusRule>> rules) {}

  private record CachedOverrideRules(String stamp, Map<String, OverrideRule> rules) {}

  static Map<String, Map<String, BaseStatusRule>> loadBaseStatusRules(Database database) {
    Path file =
        resolveXmlFile(database, "Item/BaseStatusOptionInfo.xml", "item/BaseStatusOptionInfo.xml");
    if (file == null) {
      return Map.of();
    }
    String key = file.toString();
    try {
      String stamp = Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file);
      CachedBaseRules cached = BASE_CACHE.get(key);
      if (cached != null && cached.stamp().equals(stamp)) {
        return cached.rules();
      }
      Map<String, Map<String, BaseStatusRule>> parsed = parseBaseStatusFile(file);
      BASE_CACHE.put(key, new CachedBaseRules(stamp, parsed));
      return parsed;
    } catch (Exception failure) {
      LOG.warn("Failed to load BaseStatusOptionInfo.xml from {}: {}", file, failure.getMessage());
      BASE_CACHE.remove(key);
      return Map.of();
    }
  }

  static Map<String, OverrideRule> loadOverrideRules(Database database) {
    Path file =
        resolveXmlFile(
            database, "item/OverrideItemBaseStatusInfo.xml", "Item/OverrideItemBaseStatusInfo.xml");
    if (file == null) {
      return Map.of();
    }
    String key = file.toString();
    try {
      String stamp = Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file);
      CachedOverrideRules cached = OVERRIDE_CACHE.get(key);
      if (cached != null && cached.stamp().equals(stamp)) {
        return cached.rules();
      }
      Map<String, OverrideRule> parsed = parseOverrideFile(file);
      OVERRIDE_CACHE.put(key, new CachedOverrideRules(stamp, parsed));
      return parsed;
    } catch (IllegalStateException duplicate) {
      LOG.warn("Failed to load OverrideItemBaseStatusInfo.xml from {}: {}", file, duplicate.getMessage());
      OVERRIDE_CACHE.remove(key);
      throw duplicate;
    } catch (Exception failure) {
      LOG.warn("Failed to load OverrideItemBaseStatusInfo.xml from {}: {}", file, failure.getMessage());
      OVERRIDE_CACHE.remove(key);
      return Map.of();
    }
  }

  private static Path resolveXmlFile(Database database, String primary, String fallback) {
    Path dbRoot = resolveDatabaseRoot(database);
    if (dbRoot == null) {
      return null;
    }
    Path first = dbRoot.resolve(primary).normalize();
    if (first.startsWith(dbRoot) && Files.isRegularFile(first)) {
      return first;
    }
    Path second = dbRoot.resolve(fallback).normalize();
    return second.startsWith(dbRoot) && Files.isRegularFile(second) ? second : null;
  }

  private static Path resolveDatabaseRoot(Database database) {
    try {
      Path root = configuredResourceRoot(database);
      if (root == null) {
        return null;
      }
      Path commonDb = root.resolve("Common/Database").normalize();
      if (Files.isDirectory(commonDb)) {
        return commonDb;
      }
      return Files.isDirectory(root) ? root : null;
    } catch (InvalidPathException failure) {
      LOG.warn("Invalid resource root path: {}", failure.getMessage());
      return null;
    }
  }

  private static Path configuredResourceRoot(Database database) {
    String root = System.getProperty("jfzr.resourceRoot");
    if (root == null || root.isBlank()) {
      root = System.getProperty("jfzr.resource.root");
    }
    if (root != null && !root.isBlank()) {
      return Path.of(root.trim()).toAbsolutePath().normalize();
    }
    if (database != null && database.file() != null && database.file().getParent() != null) {
      return database.file().getParent().resolve("../../Resource").toAbsolutePath().normalize();
    }
    return null;
  }

  private static XMLInputFactory secureFactory() {
    XMLInputFactory factory = XMLInputFactory.newFactory();
    factory.setProperty("javax.xml.stream.supportDTD", false);
    factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    return factory;
  }

  private static Map<String, Map<String, BaseStatusRule>> parseBaseStatusFile(Path file)
      throws Exception {
    Map<String, Map<String, BaseStatusRule>> mutableGroups = new LinkedHashMap<>();
    try (InputStream input = Files.newInputStream(file)) {
      XMLStreamReader xml = secureFactory().createXMLStreamReader(input);
      try {
        while (xml.hasNext()) {
          if (xml.next() == XMLStreamReader.START_ELEMENT && "item".equals(xml.getLocalName())) {
            readBaseStatusItem(xml, mutableGroups);
          }
        }
      } finally {
        xml.close();
      }
    }
    Map<String, Map<String, BaseStatusRule>> frozen = new LinkedHashMap<>();
    for (Map.Entry<String, Map<String, BaseStatusRule>> entry : mutableGroups.entrySet()) {
      if (!entry.getValue().isEmpty()) {
        frozen.put(entry.getKey(), Collections.unmodifiableMap(entry.getValue()));
      }
    }
    return Collections.unmodifiableMap(frozen);
  }

  private static void readBaseStatusItem(
      XMLStreamReader xml, Map<String, Map<String, BaseStatusRule>> groups)
      throws XMLStreamException {
    String type = xml.getAttributeValue(null, "type");
    if (type != null && !type.isBlank() && !"Apple::Sdb::BaseStatusOptionDetail".equals(type)) {
      skipElement(xml);
      return;
    }
    Map<String, String> fields = new LinkedHashMap<>();
    Map<String, float[]> statusRanges = new LinkedHashMap<>();
    while (nextChild(xml)) {
      String tag = xml.getLocalName();
      if ("Statuses".equals(tag)) {
        readStatusEntries(xml, statusRanges);
      } else {
        String value = readScalarValue(xml);
        if (value != null) {
          fields.put(tag, value);
        }
      }
    }
    registerBaseRules(fields, statusRanges, groups);
  }

  private static void readStatusEntries(XMLStreamReader xml, Map<String, float[]> statusRanges)
      throws XMLStreamException {
    while (nextChild(xml)) {
      if ("item".equals(xml.getLocalName())) {
        readSingleStatusEntry(xml, statusRanges);
      } else {
        skipElement(xml);
      }
    }
  }

  private static void readSingleStatusEntry(XMLStreamReader xml, Map<String, float[]> statusRanges)
      throws XMLStreamException {
    String id = null;
    String range = null;
    while (nextChild(xml)) {
      String tag = xml.getLocalName();
      String value = readScalarValue(xml);
      if ("Id".equals(tag)) {
        id = value;
      } else if ("ValueRange".equals(tag)) {
        range = value;
      }
    }
    if (id == null || id.isBlank() || range == null) {
      return;
    }
    float[] bounds = parseRange(range);
    String trimmedId = id.trim();
    if (bounds == null) {
      return;
    }
    if (statusRanges.containsKey(trimmedId)) {
      LOG.warn("Duplicate statusId '{}' within BaseStatusOptionDetail; refusing overwrite", trimmedId);
      return;
    }
    statusRanges.put(trimmedId, bounds);
  }

  private static void registerBaseRules(
      Map<String, String> fields,
      Map<String, float[]> statusRanges,
      Map<String, Map<String, BaseStatusRule>> out) {
    String groupId = firstField(fields, "", "Id");
    if (groupId.isBlank()) {
      LOG.warn("Ignoring BaseStatusOptionDetail without outer Id");
      return;
    }
    if (statusRanges.isEmpty()) {
      String directStatusId = firstField(fields, "", "StatusId", "BaseStatusId");
      float[] bounds = parseRange(firstField(fields, "", "ValueRange"));
      if (!directStatusId.isBlank() && bounds != null) {
        statusRanges.put(directStatusId, bounds);
      }
    }
    Map<String, BaseStatusRule> tierRules = out.computeIfAbsent(groupId, ignored -> new LinkedHashMap<>());
    for (Map.Entry<String, float[]> entry : statusRanges.entrySet()) {
      BaseStatusRule rule = buildBaseRule(entry.getKey(), entry.getValue(), fields);
      if (rule == null) {
        continue;
      }
      if (tierRules.containsKey(rule.statusId())) {
        LOG.warn(
            "Duplicate base status rule conflict for group={} statusId={}; refusing overwrite",
            groupId, rule.statusId());
        continue;
      }
      tierRules.put(rule.statusId(), rule);
    }
  }

  private static BaseStatusRule buildBaseRule(
      String statusId, float[] bounds, Map<String, String> fields) {
    boolean hasExplicitStep = !firstField(fields, "", "IncreaseStep", "StepValue", "AddValue").isEmpty();
    Float explicitStep = parseFloatField(fields, 0f, "IncreaseStep", "StepValue", "AddValue");
    Float explicitMax = parseFloatField(fields, bounds[1], "MaxValue", "MaxStatusValue");
    Integer maxSteps = parseIntRangeField(fields, 0, 0, "MaxSteps", "MaxIncreaseCount");
    Long incGold = parseLongField(fields, 0L, "IncreaseGoldCost", "GoldCost", "CostGold");
    Integer incCount = parseIntRangeField(fields, 0, 0, "IncreaseMaterialCount", "MaterialCount", "NeedItemCount");
    if (explicitStep == null || explicitMax == null || maxSteps == null || incGold == null || incCount == null) {
      return null;
    }
    Long chgGold = parseLongField(fields, incGold, "ChangeGoldCost", "GoldCost", "CostGold");
    Integer chgCount = parseIntRangeField(fields, incCount, 0, "ChangeMaterialCount", "ChangeItemCount", "MaterialCount");
    long cooldownMs = resolveCooldownMs(fields);
    if (chgGold == null || chgCount == null || cooldownMs < 0L) {
      return null;
    }
    float initial = bounds[0];
    float maxVal = Math.min(bounds[1], explicitMax);
    float step = resolveStep(hasExplicitStep, explicitStep, maxSteps, initial, maxVal);
    boolean badVal = !Float.isFinite(initial) || !Float.isFinite(maxVal) || !Float.isFinite(step)
        || initial < 0f || maxVal < initial || step <= 0f;
    if (badVal || incGold < 0L || chgGold < 0L) {
      return null;
    }
    String incMat = firstField(fields, "", "IncreaseMaterialItemId", "MaterialItemId", "NeedItemId");
    String chgMat = firstField(fields, incMat, "ChangeMaterialItemId", "ChangeItemId", "MaterialItemId");
    return new BaseStatusRule(
        statusId, initial, step, maxVal, maxSteps,
        incGold, incMat, incCount, chgGold, chgMat, chgCount, cooldownMs);
  }

  private static float resolveStep(
      boolean hasExplicitStep, float explicitStep, int maxSteps, float initial, float maxVal) {
    if (hasExplicitStep) {
      return explicitStep;
    }
    if (maxSteps > 0 && maxVal > initial) {
      return (maxVal - initial) / maxSteps;
    }
    return 0f;
  }

  private static Map<String, OverrideRule> parseOverrideFile(Path file) throws Exception {
    Map<String, OverrideRule> rules = new LinkedHashMap<>();
    try (InputStream input = Files.newInputStream(file)) {
      XMLStreamReader xml = secureFactory().createXMLStreamReader(input);
      try {
        while (xml.hasNext()) {
          if (xml.next() == XMLStreamReader.START_ELEMENT && "item".equals(xml.getLocalName())) {
            readOverrideItem(xml, rules);
          }
        }
      } finally {
        xml.close();
      }
    }
    return Collections.unmodifiableMap(rules);
  }

  private static void readOverrideItem(XMLStreamReader xml, Map<String, OverrideRule> rules)
      throws XMLStreamException {
    Map<String, String> fields = new LinkedHashMap<>();
    while (nextChild(xml)) {
      String tag = xml.getLocalName();
      String value = readScalarValue(xml);
      if (value != null) {
        fields.put(tag, value);
      }
    }
    String stoneItemId = firstField(fields, "", "ItemId", "StoneItemId", "Id");
    String statusId = firstField(fields, "", "StatusId", "BaseStatusId");
    if (stoneItemId.isBlank() || statusId.isBlank()) {
      return;
    }
    if (rules.containsKey(stoneItemId)) {
      throw new IllegalStateException(
          "Duplicate override stoneItemId in OverrideItemBaseStatusInfo.xml: " + stoneItemId);
    }
    OverrideRule rule = buildOverrideRule(stoneItemId, statusId, fields);
    if (rule != null) {
      rules.put(rule.stoneItemId(), rule);
    }
  }

  private static OverrideRule buildOverrideRule(
      String stoneItemId, String statusId, Map<String, String> fields) {
    String rawRange = firstField(fields, "", "ValueRange");
    float[] bounds = parseRange(rawRange);
    if (!rawRange.isEmpty() && bounds == null) {
      return null;
    }
    Float explicitVal = parseFloatField(fields, Float.NaN, "Value", "OverrideValue");
    if (explicitVal == null) {
      return null;
    }
    Float minVal = bounds != null ? Float.valueOf(bounds[0]) : parseFloatField(fields, explicitVal, "MinValue");
    Float maxVal = bounds != null ? Float.valueOf(bounds[1]) : parseFloatField(fields, explicitVal, "MaxValue");
    Long goldCost = parseLongField(fields, 0L, "GoldCost", "OverrideGoldCost", "CostGold");
    Integer matCount = parseIntRangeField(fields, 1, 1, "MaterialCount", "NeedItemCount", "Count");
    if (minVal == null || maxVal == null || goldCost == null || matCount == null) {
      return null;
    }
    float resolved = Float.isFinite(explicitVal) ? explicitVal : maxVal;
    boolean bad = !Float.isFinite(minVal) || !Float.isFinite(maxVal) || !Float.isFinite(resolved)
        || minVal < 0f || maxVal < minVal || resolved < minVal || resolved > maxVal
        || goldCost < 0L;
    return bad ? null : new OverrideRule(stoneItemId, statusId, minVal, maxVal, resolved, goldCost, matCount);
  }

  private static long resolveCooldownMs(Map<String, String> fields) {
    String rawMs = firstField(fields, "", "CooldownMs", "BlockDurationMs");
    if (!rawMs.isEmpty()) {
      Long ms = parseLongStrict(rawMs);
      return ms != null && ms >= 0L ? ms : -1L;
    }
    String rawSec = firstField(fields, "", "CooldownSeconds", "BlockDurationSec", "BlockSeconds");
    if (rawSec.isEmpty()) {
      return 0L;
    }
    Long seconds = parseLongStrict(rawSec);
    if (seconds == null || seconds < 0L || seconds > Long.MAX_VALUE / 1000L) {
      return -1L;
    }
    return Math.multiplyExact(seconds, 1000L);
  }

  private static float[] parseRange(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String[] parts = raw.replace("(", "").replace(")", "").trim().split(",");
    if (parts.length != 2) {
      return null;
    }
    try {
      float low = Float.parseFloat(parts[0].trim());
      float high = Float.parseFloat(parts[1].trim());
      return Float.isFinite(low) && Float.isFinite(high) && high >= low
          ? new float[] {low, high}
          : null;
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  private static String firstField(Map<String, String> fields, String fallback, String... names) {
    for (String name : names) {
      String value = fields.get(name);
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return fallback;
  }

  private static Float parseFloatField(
      Map<String, String> fields, Float defaultVal, String... names) {
    String raw = firstField(fields, "", names);
    if (raw.isEmpty()) {
      return defaultVal;
    }
    try {
      float value = Float.parseFloat(raw);
      return Float.isFinite(value) ? value : null;
    } catch (NumberFormatException failure) {
      return null;
    }
  }

  private static Long parseLongField(Map<String, String> fields, long defaultVal, String... names) {
    String raw = firstField(fields, "", names);
    if (raw.isEmpty()) {
      return defaultVal;
    }
    return parseLongStrict(raw);
  }

  private static Long parseLongStrict(String raw) {
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException failure) {
      return null;
    }
  }

  private static Integer parseIntRangeField(
      Map<String, String> fields, int defaultVal, int minVal, String... names) {
    Long parsed = parseLongField(fields, defaultVal, names);
    if (parsed == null || parsed < minVal || parsed > Integer.MAX_VALUE) {
      return null;
    }
    return parsed.intValue();
  }

  private static String readScalarValue(XMLStreamReader xml) throws XMLStreamException {
    String attr = xml.getAttributeValue(null, "value");
    StringBuilder text = new StringBuilder();
    int depth = 1;
    while (depth > 0 && xml.hasNext()) {
      int event = xml.next();
      if (event == XMLStreamReader.START_ELEMENT) {
        depth++;
      } else if (event == XMLStreamReader.END_ELEMENT) {
        depth--;
      } else if (depth == 1
          && (event == XMLStreamReader.CHARACTERS || event == XMLStreamReader.CDATA)) {
        text.append(xml.getText());
      }
    }
    if (attr != null) {
      return attr.trim();
    }
    String body = text.toString().trim();
    return body.isEmpty() ? null : body;
  }

  private static boolean nextChild(XMLStreamReader xml) throws XMLStreamException {
    while (xml.hasNext()) {
      int event = xml.next();
      if (event == XMLStreamReader.START_ELEMENT || event == XMLStreamReader.END_ELEMENT) {
        return event == XMLStreamReader.START_ELEMENT;
      }
    }
    return false;
  }

  private static void skipElement(XMLStreamReader xml) throws XMLStreamException {
    int depth = 1;
    while (depth > 0 && xml.hasNext()) {
      int event = xml.next();
      if (event == XMLStreamReader.START_ELEMENT) {
        depth++;
      } else if (event == XMLStreamReader.END_ELEMENT) {
        depth--;
      }
    }
  }
}
