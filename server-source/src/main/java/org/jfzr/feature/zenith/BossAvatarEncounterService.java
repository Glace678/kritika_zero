/*
 * 【模块职责】基于原版 RoleCombatInfo.xml 实现“魔王降临”可操控领主化身战斗会话与职业职责映射。
 * 【上游入口与下游输出】读取 Common/Database/RoleCombatInfo.xml，提供开局、领主施法、受击狂暴与安全退场。
 * 【线程模型与不变量】目录加载后不可变；会话按房间隔离，退场时归零化身状态，绝不污染角色常驻面板。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁用 XML DTD，新增领主技能冷却须保持正数并复跑回归。
 */
package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class BossAvatarEncounterService {
  public record RoleCombatDefinition(String id, Map<String, String> roleSkillMap) {}

  public record AvatarSession(
      String sessionId,
      String encounterId,
      long avatarPlayerId,
      int challengerCount,
      double maxHp,
      double currentHp,
      double superArmor,
      boolean enraged,
      boolean active,
      Map<String, Long> skillReadyAtMs) {}

  private final Map<String, RoleCombatDefinition> definitions;

  private BossAvatarEncounterService(Map<String, RoleCombatDefinition> definitions) {
    this.definitions = Collections.unmodifiableMap(definitions);
  }

  public static BossAvatarEncounterService loadFromResourceRoot(Path resourceRoot) throws Exception {
    Path xmlPath = resourceRoot.resolve("Common").resolve("Database").resolve("RoleCombatInfo.xml");
    if (!Files.isRegularFile(xmlPath)) {
      throw new IllegalArgumentException("Missing RoleCombatInfo.xml: " + xmlPath);
    }
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var doc = factory.newDocumentBuilder().parse(xmlPath.toFile());
    var arr = (Element) doc.getElementsByTagName("RoleCombatInfo").item(0);
    Map<String, RoleCombatDefinition> defs = new LinkedHashMap<>();
    for (Node n = arr.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (!(n instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String id = childAttr(item, "Id", "value");
      Element roleNode = childElem(item, "Role");
      Map<String, String> roles = new LinkedHashMap<>();
      for (Node r = roleNode.getFirstChild(); r != null; r = r.getNextSibling()) {
        if (r instanceof Element pair && "item".equals(pair.getTagName())) {
          roles.put(childAttr(pair, "key", "value"), childAttr(pair, "value", "value"));
        }
      }
      defs.put(id, new RoleCombatDefinition(id, Collections.unmodifiableMap(roles)));
    }
    return new BossAvatarEncounterService(defs);
  }

  public Set<String> encounterIds() {
    return definitions.keySet();
  }

  public RoleCombatDefinition definition(String encounterId) {
    RoleCombatDefinition def = definitions.get(encounterId);
    if (def == null) {
      throw new IllegalArgumentException("Unknown RoleCombatInfo id: " + encounterId);
    }
    return def;
  }

  public AvatarSession startEncounter(
      String sessionId, String encounterId, long avatarPlayerId, int challengerCount, double baseBossHp) {
    definition(encounterId);
    if (challengerCount < 1 || challengerCount > 4 || baseBossHp <= 0.0) {
      throw new IllegalArgumentException("Invalid boss avatar encounter parameters");
    }
    double scaledHp = baseBossHp * (1.0 + 0.65 * (challengerCount - 1));
    double superArmor = scaledHp * 0.25;
    return new AvatarSession(
        sessionId, encounterId, avatarPlayerId, challengerCount,
        scaledHp, scaledHp, superArmor, false, true, Map.of());
  }

  public AvatarSession castAvatarSkill(
      AvatarSession session, String roleKey, long nowMs, long cooldownMs) {
    if (!session.active()) {
      throw new IllegalStateException("Boss avatar session is not active");
    }
    RoleCombatDefinition def = definition(session.encounterId());
    String skillName = def.roleSkillMap().get(roleKey);
    if (skillName == null || cooldownMs <= 0) {
      throw new IllegalArgumentException("Unsupported boss avatar role or cooldown: " + roleKey);
    }
    long readyAt = session.skillReadyAtMs().getOrDefault(skillName, 0L);
    if (nowMs < readyAt) {
      throw new IllegalStateException("Boss avatar skill on cooldown: " + skillName);
    }
    Map<String, Long> nextCd = new LinkedHashMap<>(session.skillReadyAtMs());
    long effectiveCd = session.enraged() ? Math.max(500L, (long) (cooldownMs * 0.8)) : cooldownMs;
    nextCd.put(skillName, nowMs + effectiveCd);
    return new AvatarSession(
        session.sessionId(), session.encounterId(), session.avatarPlayerId(),
        session.challengerCount(), session.maxHp(), session.currentHp(),
        session.superArmor(), session.enraged(), true, Collections.unmodifiableMap(nextCd));
  }

  public AvatarSession applyDamage(AvatarSession session, double damage, double armorBreak) {
    if (!session.active() || damage < 0.0 || armorBreak < 0.0) {
      throw new IllegalArgumentException("Invalid damage update");
    }
    double nextArmor = Math.max(0.0, session.superArmor() - armorBreak);
    double multiplier = nextArmor <= 0.0 ? 1.25 : 1.0;
    double nextHp = Math.max(0.0, session.currentHp() - damage * multiplier);
    boolean enraged = session.enraged() || (nextHp > 0.0 && nextHp <= session.maxHp() * 0.40);
    boolean active = nextHp > 0.0;
    return new AvatarSession(
        session.sessionId(), session.encounterId(), session.avatarPlayerId(),
        session.challengerCount(), session.maxHp(), nextHp, nextArmor,
        enraged, active, session.skillReadyAtMs());
  }

  public AvatarSession endEncounter(AvatarSession session) {
    return new AvatarSession(
        session.sessionId(), session.encounterId(), session.avatarPlayerId(),
        session.challengerCount(), session.maxHp(), 0.0, 0.0, false, false, Map.of());
  }

  private static Element childElem(Element parent, String tag) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        return e;
      }
    }
    throw new IllegalArgumentException("Missing tag <" + tag + ">");
  }

  private static String childAttr(Element parent, String tag, String attr) {
    return childElem(parent, tag).getAttribute(attr);
  }
}
