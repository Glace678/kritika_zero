/*
 * 【模块职责】基于原版 StageCorrectSettingInfo.xml 实现跨等级好友同刷动态天平与掉落保护。
 * 【上游入口与下游输出】读取 Common/Database/StageCorrectSettingInfo.xml，输出成员缩放后属性与贡献权重。
 * 【线程模型与不变量】加载后不可变线程安全；仅作用于非 PvP 副本，绝不永久修改角色持久化面板。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁用外部 DTD，缩放系数严格有界，修改后复跑 P14FinalCompletionRegression。
 */
package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class CrossLevelBalanceEngine {
  public static final int MIN_LEVEL = 15;
  public static final int MAX_LEVEL = 75;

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

  private final Map<Integer, LevelCurve> curves;

  private CrossLevelBalanceEngine(Map<Integer, LevelCurve> curves) {
    this.curves = Collections.unmodifiableMap(curves);
  }

  public static CrossLevelBalanceEngine loadFromResourceRoot(Path resourceRoot) throws Exception {
    Path xmlPath = resourceRoot.resolve("Common").resolve("Database").resolve("StageCorrectSettingInfo.xml");
    if (!Files.isRegularFile(xmlPath)) {
      throw new IllegalArgumentException("Missing StageCorrectSettingInfo.xml: " + xmlPath);
    }
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var doc = factory.newDocumentBuilder().parse(xmlPath.toFile());
    var listNode = (Element) doc.getElementsByTagName("StageCorrectSettingList").item(0);
    Map<Integer, LevelCurve> parsed = new LinkedHashMap<>();
    for (Node n = listNode.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (!(n instanceof Element pair) || !"item".equals(pair.getTagName())) {
        continue;
      }
      int level = Integer.parseInt(directAttr(pair, "key", "value"));
      Element valArr = directChild(pair, "value");
      Map<String, Double> f = new LinkedHashMap<>();
      for (Node c = valArr.getFirstChild(); c != null; c = c.getNextSibling()) {
        if (c instanceof Element e && "item".equals(e.getTagName())) {
          f.put(directAttr(e, "key", "value"), Double.parseDouble(directAttr(e, "value", "value")));
        }
      }
      parsed.put(level, toCurve(level, f));
    }
    if (parsed.size() < 61) {
      throw new IllegalStateException("Incomplete StageCorrectSettingInfo curves: " + parsed.size());
    }
    return new CrossLevelBalanceEngine(parsed);
  }

  public int levelCount() {
    return curves.size();
  }

  public LevelCurve curveFor(int level) {
    int clamped = Math.clamp(level, MIN_LEVEL, MAX_LEVEL);
    return curves.get(clamped);
  }

  /** Scales one party member from originalLevel to anchorLevel using exact XML curve ratios. */
  public ScaledCombatStats scaleMember(
      long characterId, int originalLevel, int anchorLevel,
      double baseAtk, double baseArmor, double baseHp, double baseMp,
      double baseCrit, double baseAtkSpd, double baseMoveSpd) {
    LevelCurve src = curveFor(originalLevel);
    LevelCurve dst = curveFor(anchorLevel);
    double atkRatio = Math.clamp(dst.attackPower() / src.attackPower(), 0.05, 35.0);
    double armRatio = Math.clamp(dst.armor() / src.armor(), 0.10, 10.0);
    double hpRatio = Math.clamp(dst.maxHp() / src.maxHp(), 0.15, 10.0);
    double mpRatio = Math.clamp(dst.maxMp() / src.maxMp(), 0.20, 8.0);
    double critRatio = Math.clamp(dst.criticalRating() / src.criticalRating(), 0.50, 2.50);
    double weight = Math.clamp(1.0 / Math.sqrt(Math.max(0.25, atkRatio)), 0.35, 1.50);
    boolean dropProtected = Math.abs(originalLevel - anchorLevel) >= 5;
    return new ScaledCombatStats(
        characterId, originalLevel, Math.clamp(anchorLevel, MIN_LEVEL, MAX_LEVEL),
        baseAtk * atkRatio, baseArmor * armRatio, baseHp * hpRatio, baseMp * mpRatio,
        baseCrit * critRatio, baseAtkSpd * (dst.attackSpeed() / src.attackSpeed()),
        baseMoveSpd * (dst.moveSpeed() / src.moveSpeed()), weight, dropProtected);
  }

  private static LevelCurve toCurve(int lv, Map<String, Double> f) {
    return new LevelCurve(lv, f.get("AttackPower"), f.get("Armor"), f.get("MaxHp"), f.get("MaxMp"),
        f.get("CriticalRating"), f.get("CriticalDamageRatePlusToMonster"), f.get("CriticalDamageRate"),
        f.get("DamagePlus"), f.get("DamagePlusRate"), f.get("HitRating"), f.get("EvadeRating"),
        f.get("AttackSpeed"), f.get("MoveSpeed"));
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
