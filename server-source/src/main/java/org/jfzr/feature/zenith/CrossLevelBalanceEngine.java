/* 【模块职责】基于原版 StageCorrectSettingInfo.xml 实现跨等级好友同刷动态天平与掉落保护。
 * 【上游入口与下游输出】读取 Common/Database/StageCorrectSettingInfo.xml，输出成员缩放后属性与贡献权重。
 * 【线程模型与不变量】加载后不可变线程安全；仅作用于非 PvP 副本，绝不永久修改角色持久化面板。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁用外部 DTD，缩放系数严格有界，修改后复跑 P14FinalCompletionRegression。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class CrossLevelBalanceEngine {
  public static final int MIN_LEVEL = 15;
  public static final int MAX_LEVEL = 75;
  public static final double MAX_SCALED_COMBAT_STAT = 1_000_000_000.0;
  public static final double MAX_SCALED_SPEED = 10.0;

  public record LevelCurve(
      int level,
      double attackPower,
      double armor,
      double maxHp,
      double maxMp,
      double criticalRating,
      double criticalDamageMonster,
      double criticalDamageRate,
      double damagePlus,
      double damagePlusRate,
      double hitRating,
      double evadeRating,
      double attackSpeed,
      double moveSpeed) {}

  public record ScaledCombatStats(
      long characterId,
      int originalLevel,
      int anchorLevel,
      double attackPower,
      double armor,
      double maxHp,
      double maxMp,
      double criticalRating,
      double attackSpeed,
      double moveSpeed,
      double contributionWeight,
      boolean dropProtected) {}

  private final NavigableMap<Integer, LevelCurve> curves;

  private CrossLevelBalanceEngine(Map<Integer, LevelCurve> curves) {
    this.curves = Collections.unmodifiableNavigableMap(new TreeMap<>(curves));
  }

  public static CrossLevelBalanceEngine fromCurves(Map<Integer, LevelCurve> curves) {
    if (curves == null || curves.isEmpty()) {
      throw new IllegalArgumentException("Curves map must not be empty");
    }
    NavigableMap<Integer, LevelCurve> sorted = new TreeMap<>();
    for (Map.Entry<Integer, LevelCurve> entry : curves.entrySet()) {
      if (entry.getKey() == null || entry.getValue() == null) {
        throw new IllegalArgumentException("Curves map must not contain null keys or values");
      }
      sorted.put(entry.getKey(), entry.getValue());
    }
    return new CrossLevelBalanceEngine(sorted);
  }

  public static CrossLevelBalanceEngine loadFromResourceRoot(Path resourceRoot) throws Exception {
    Path xmlPath =
        resourceRoot.resolve("Common").resolve("Database").resolve("StageCorrectSettingInfo.xml");
    if (!Files.isRegularFile(xmlPath)) {
      throw new IllegalArgumentException("Missing StageCorrectSettingInfo.xml: " + xmlPath);
    }
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var doc = factory.newDocumentBuilder().parse(xmlPath.toFile());
    var lists = doc.getElementsByTagName("StageCorrectSettingList");
    if (lists.getLength() != 1) {
      throw new IllegalArgumentException("Expected one StageCorrectSettingList");
    }
    Map<Integer, LevelCurve> parsed = new LinkedHashMap<>();
    for (Element pair : items((Element) lists.item(0))) {
      int level = Integer.parseInt(directAttr(pair, "key", "value"));
      if (level < MIN_LEVEL || level > MAX_LEVEL || parsed.containsKey(level)) {
        throw new IllegalArgumentException("Invalid or duplicate curve level: " + level);
      }
      parsed.put(level, toCurve(level, fields(directChild(pair, "value"))));
    }
    if (parsed.size() != MAX_LEVEL - MIN_LEVEL + 1) {
      throw new IllegalArgumentException("Missing level in " + MIN_LEVEL + ".." + MAX_LEVEL);
    }
    return new CrossLevelBalanceEngine(parsed);
  }

  private static final Set<String> FIELD_NAMES =
      Set.of(
          "AttackPower",
          "Armor",
          "MaxHp",
          "MaxMp",
          "CriticalRating",
          "CriticalDamageRatePlusToMonster",
          "CriticalDamageRate",
          "DamagePlus",
          "DamagePlusRate",
          "HitRating",
          "EvadeRating",
          "AttackSpeed",
          "MoveSpeed");

  private static java.util.List<Element> items(Element parent) {
    var result = new java.util.ArrayList<Element>();
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && "item".equals(e.getTagName())) {
        result.add(e);
      }
    }
    return result;
  }

  private static final Set<String> DIVISORS =
      Set.of(
          "AttackPower", "Armor", "MaxHp", "MaxMp", "CriticalRating", "AttackSpeed", "MoveSpeed");

  private static Map<String, Double> fields(Element value) {
    Map<String, Double> result = new LinkedHashMap<>();
    for (Element item : items(value)) {
      String key = directAttr(item, "key", "value");
      double number = Double.parseDouble(directAttr(item, "value", "value"));
      if (!Double.isFinite(number)
          || (DIVISORS.contains(key) && number <= 0)
          || result.putIfAbsent(key, number) != null) {
        throw new IllegalArgumentException("Invalid or duplicate curve field: " + key);
      }
    }
    if (!result.keySet().equals(FIELD_NAMES)) {
      throw new IllegalArgumentException("Unexpected curve columns");
    }
    return result;
  }

  public int levelCount() {
    return curves.size();
  }

  public LevelCurve curveFor(int level) {
    int clamped = Math.clamp(level, MIN_LEVEL, MAX_LEVEL);
    LevelCurve direct = curves.get(clamped);
    if (direct != null) {
      return direct;
    }
    Map.Entry<Integer, LevelCurve> floor = curves.floorEntry(clamped);
    Map.Entry<Integer, LevelCurve> ceiling = curves.ceilingEntry(clamped);
    if (floor == null) {
      return ceiling.getValue();
    }
    if (ceiling == null) {
      return floor.getValue();
    }
    long distFloor = (long) clamped - (long) floor.getKey();
    long distCeiling = (long) ceiling.getKey() - (long) clamped;
    return distFloor <= distCeiling ? floor.getValue() : ceiling.getValue();
  }

  /** Scales one party member from originalLevel to anchorLevel using bounded XML curve ratios. */
  public ScaledCombatStats scaleMember(
      long characterId,
      int originalLevel,
      int anchorLevel,
      double baseAtk,
      double baseArmor,
      double baseHp,
      double baseMp,
      double baseCrit,
      double baseAtkSpd,
      double baseMoveSpd) {
    int clampedAnchor = Math.clamp(anchorLevel, MIN_LEVEL, MAX_LEVEL);
    LevelCurve src = curveFor(originalLevel);
    LevelCurve dst = curveFor(clampedAnchor);
    double atkRatio = safeRatio(dst.attackPower(), src.attackPower(), 0.05, 35.0);
    double armRatio = safeRatio(dst.armor(), src.armor(), 0.10, 10.0);
    double hpRatio = safeRatio(dst.maxHp(), src.maxHp(), 0.15, 10.0);
    double mpRatio = safeRatio(dst.maxMp(), src.maxMp(), 0.20, 8.0);
    double critRatio = safeRatio(dst.criticalRating(), src.criticalRating(), 0.50, 2.50);
    double atkSpdRatio = safeRatio(dst.attackSpeed(), src.attackSpeed(), 0.50, 2.00);
    double moveSpdRatio = safeRatio(dst.moveSpeed(), src.moveSpeed(), 0.50, 2.00);
    double weight = Math.clamp(1.0 / Math.sqrt(Math.max(0.25, atkRatio)), 0.35, 1.50);
    long levelDiff = Math.abs((long) src.level() - (long) dst.level());
    boolean dropProtected = levelDiff >= 5L;
    return new ScaledCombatStats(
        characterId,
        originalLevel,
        clampedAnchor,
        safeScaleProduct(baseAtk, atkRatio, MAX_SCALED_COMBAT_STAT),
        safeScaleProduct(baseArmor, armRatio, MAX_SCALED_COMBAT_STAT),
        safeScaleProduct(baseHp, hpRatio, MAX_SCALED_COMBAT_STAT),
        safeScaleProduct(baseMp, mpRatio, MAX_SCALED_COMBAT_STAT),
        safeScaleProduct(baseCrit, critRatio, MAX_SCALED_COMBAT_STAT),
        safeScaleProduct(baseAtkSpd, atkSpdRatio, MAX_SCALED_SPEED),
        safeScaleProduct(baseMoveSpd, moveSpdRatio, MAX_SCALED_SPEED),
        weight,
        dropProtected);
  }

  public static double safeRatio(double dst, double src, double minRatio, double maxRatio) {
    if (!Double.isFinite(minRatio)
        || !Double.isFinite(maxRatio)
        || minRatio <= 0.0
        || minRatio > maxRatio) {
      throw new IllegalArgumentException(
          "Invalid ratio bounds: minRatio=" + minRatio + ", maxRatio=" + maxRatio);
    }
    if (!Double.isFinite(dst) || !Double.isFinite(src) || src <= 1e-9 || dst <= 0.0) {
      return Math.clamp(1.0, minRatio, maxRatio);
    }
    double ratio = dst / src;
    if (!Double.isFinite(ratio) || ratio <= 0.0) {
      return Math.clamp(1.0, minRatio, maxRatio);
    }
    return Math.clamp(ratio, minRatio, maxRatio);
  }

  private static double safeScaleProduct(double base, double ratio, double maxCap) {
    double sanitizedBase = sanitizeNonNegative(base);
    if (sanitizedBase == 0.0
        || !Double.isFinite(ratio)
        || ratio <= 0.0
        || !Double.isFinite(maxCap)
        || maxCap <= 0.0) {
      return 0.0;
    }
    double product = sanitizedBase * ratio;
    if (!Double.isFinite(product) || product > maxCap) {
      return maxCap;
    }
    return Math.max(0.0, product);
  }

  private static double sanitizeNonNegative(double value) {
    if (!Double.isFinite(value) || value < 0.0) {
      return 0.0;
    }
    return value;
  }

  private static LevelCurve toCurve(int lv, Map<String, Double> f) {
    return new LevelCurve(
        lv,
        f.get("AttackPower"),
        f.get("Armor"),
        f.get("MaxHp"),
        f.get("MaxMp"),
        f.get("CriticalRating"),
        f.get("CriticalDamageRatePlusToMonster"),
        f.get("CriticalDamageRate"),
        f.get("DamagePlus"),
        f.get("DamagePlusRate"),
        f.get("HitRating"),
        f.get("EvadeRating"),
        f.get("AttackSpeed"),
        f.get("MoveSpeed"));
  }

  private static Element directChild(Element parent, String tag) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        return e;
      }
    }
    throw new IllegalArgumentException("Missing tag <" + tag + ">");
  }

  private static String directAttr(Element parent, String tag, String attr) {
    return directChild(parent, tag).getAttribute(attr);
  }
}
