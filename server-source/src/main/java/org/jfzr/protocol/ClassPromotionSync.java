/* 【模块职责】发布转职后的职业变化及相关技能和快捷栏投影。
 * 【上游入口与下游输出】QuestSync 执行已确认转职后调用；发送 0x2465 职业变化及 0x1AA5 技能等级。
 * 【线程模型与不变量】根据已落库的旧职业、新职业和当前序号组包，不决定转职资格。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 zenith_native_journey.py 与角色转职回归，核对重登。
 */

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class ClassPromotionSync {
  private static final long CLASS_CHANGED_MARKER = 8L;
  private static final long CLASS_CHANGED_TRAILER = 0L;
  private static final int MAX_WIRE_UTF16_CHARS = 32766;
  public static final int MAX_CHARACTER_NAME_CHARS = 128;
  public static final int MAX_CLASS_ID_CHARS = 128;
  private static final int MAX_SKILL_TAB_INDEX = 65535;

  public record ClassChangedPayload(String characterName, String oldClass, String newClass) {}

  private ClassPromotionSync() {}

  public static byte[] classChanged(String characterName, String oldClass, String newClass) {
    requireWireToken(characterName, "characterName", MAX_CHARACTER_NAME_CHARS);
    requireClassCode(oldClass, "oldClass");
    requireClassCode(newClass, "newClass");
    if (oldClass.equals(newClass)) {
      throw new IllegalArgumentException("oldClass and newClass must differ: " + oldClass);
    }
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(characterName))
        .u32(CLASS_CHANGED_MARKER)
        .bytes(RoleListBuilder.wstr(newClass))
        .bytes(RoleListBuilder.wstr(oldClass))
        .u32(CLASS_CHANGED_TRAILER)
        .toByteArray();
  }

  public static ClassChangedPayload decodeClassChanged(byte[] payload) {
    if (payload == null) {
      throw new IllegalArgumentException("0x2465 payload must not be null");
    }
    PacketReader reader = new PacketReader(payload);
    String characterName = readStrictWstr(reader, "characterName", MAX_CHARACTER_NAME_CHARS, false);
    long marker = reader.u32();
    if (marker != CLASS_CHANGED_MARKER) {
      throw new IllegalArgumentException("Unexpected 0x2465 marker: " + marker);
    }
    String newClass = readStrictWstr(reader, "newClass", MAX_CLASS_ID_CHARS, true);
    String oldClass = readStrictWstr(reader, "oldClass", MAX_CLASS_ID_CHARS, true);
    long trailer = reader.u32();
    if (trailer != CLASS_CHANGED_TRAILER) {
      throw new IllegalArgumentException("Unexpected 0x2465 trailer: " + trailer);
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unexpected trailing bytes in 0x2465 payload: " + reader.remaining());
    }
    if (oldClass.equals(newClass)) {
      throw new IllegalArgumentException("oldClass and newClass must differ: " + oldClass);
    }
    return new ClassChangedPayload(characterName, oldClass, newClass);
  }

  public static void publish(
      GameContext gameContext, Session clientSession, CharacterPromotionDao.Change change) {
    if (change == null) {
      return;
    }
    validatePromotionChange(change);
    if (gameContext == null || clientSession == null) {
      throw new IllegalArgumentException("gameContext and clientSession must not be null");
    }
    CharacterDao.Character character =
        gameContext.characters().findById((long) clientSession.characterId());
    if (character == null) {
      return;
    }
    int skillTabIndex = SkillGrowthSync.resolveSkillTabIndex(gameContext, (int) character.id());
    byte[] classChangedPayload =
        classChanged(character.name(), change.oldClass(), change.newClass());
    publishSkillLevels(
        gameContext, clientSession, character.id(), change.removedSkills(), 0, skillTabIndex);
    gameContext.sendRaw(clientSession, new Packet(9317, classChangedPayload));
    publishSkillLevels(
        gameContext, clientSession, character.id(), change.grantedSkills(), 1, skillTabIndex);
    publishQuickSlots(gameContext, clientSession, character.id(), change.oldSlots());
    gameContext.sendRaw(
        clientSession,
        new Packet(
            9317,
            ProgressionSync.playerInfo(
                character.name(), 2, (long) change.newSp(), (long) change.oldSp(), 0)));
    clientSession.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(gameContext, clientSession);
  }

  public static int parseSkillTabIndex(String rawValue) {
    if (rawValue == null || rawValue.isBlank()) {
      throw new IllegalArgumentException("promotion.skill_tab_index must not be blank");
    }
    int skillTabIndex = Integer.parseInt(rawValue.trim());
    if (skillTabIndex < 0 || skillTabIndex > MAX_SKILL_TAB_INDEX) {
      throw new IllegalArgumentException("skillTabIndex out of range: " + skillTabIndex);
    }
    return skillTabIndex;
  }

  private static void validatePromotionChange(CharacterPromotionDao.Change change) {
    if (change.oldSp() < 0 || change.newSp() < 0) {
      throw new IllegalArgumentException(
          "Promotion SP must be non-negative: oldSp="
              + change.oldSp()
              + ", newSp="
              + change.newSp());
    }
    if (change.oldType() < 0 || change.newType() < 0) {
      throw new IllegalArgumentException(
          "Promotion class type must be non-negative: oldType="
              + change.oldType()
              + ", newType="
              + change.newType());
    }
    if (change.oldType() == change.newType()) {
      throw new IllegalArgumentException(
          "Promotion class type must change: " + change.oldType());
    }
    requireClassCode(change.oldClass(), "oldClass");
    requireClassCode(change.newClass(), "newClass");
    if (change.oldClass().equals(change.newClass())) {
      throw new IllegalArgumentException(
          "oldClass and newClass must differ: " + change.oldClass());
    }
  }

  private static void publishSkillLevels(
      GameContext gameContext,
      Session clientSession,
      long characterId,
      List<String> skills,
      int level,
      int skillTabIndex) {
    if (clientSession.playerSerial() == 0 || skills == null) {
      return;
    }
    for (String skillId : skills) {
      byte[] payload =
          skillLevel(
              gameContext.database(),
              characterId,
              skillId,
              level,
              clientSession.playerSerial(),
              skillTabIndex);
      gameContext.sendPacket(clientSession, new Packet(6821, payload));
    }
  }

  private static Packet quickSlotPacket(Integer slot, String skillId) {
    if (slot == null) {
      return null;
    }
    byte[] payload = QuickSlotBuilder.build(slot, QuickSlotBuilder.TYPE_SKILL, skillId);
    return payload == null ? null : new Packet(6267, payload);
  }

  private static void sendQuickSlot(
      GameContext gameContext, Session clientSession, Integer slot, String skillId) {
    Packet packet = quickSlotPacket(slot, skillId);
    if (packet != null) {
      gameContext.sendPacket(clientSession, packet);
    }
  }

  private static void publishQuickSlots(
      GameContext gameContext, Session clientSession, long characterId, List<Integer> oldSlots) {
    if (oldSlots != null) {
      for (Integer slot : oldSlots) {
        sendQuickSlot(gameContext, clientSession, slot, null);
      }
    }
    SkillGrowthSync.publish(gameContext, clientSession);
    gameContext
        .classSkills()
        .slotOrderMap(characterId)
        .forEach((slot, skillId) -> sendQuickSlot(gameContext, clientSession, slot, skillId));
  }

  private static void requireWireToken(String value, String label, int maxChars) {
    int limit = Math.min(maxChars, MAX_WIRE_UTF16_CHARS);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(label + " must not be null or blank");
    }
    if (value.indexOf('\u0000') >= 0) {
      throw new IllegalArgumentException(label + " must not contain NUL");
    }
    if (value.length() > limit) {
      throw new IllegalArgumentException(
          label + " exceeds max UTF-16 code units (" + limit + "): " + value.length());
    }
  }

  private static void requireClassCode(String value, String label) {
    requireWireToken(value, label, MAX_CLASS_ID_CHARS);
    for (int i = 0; i < value.length(); i++) {
      if (Character.isWhitespace(value.charAt(i))) {
        throw new IllegalArgumentException(label + " must not contain whitespace");
      }
    }
  }

  private static String readStrictWstr(
      PacketReader reader, String label, int maxChars, boolean classCode) {
    int limit = Math.min(maxChars, MAX_WIRE_UTF16_CHARS);
    int codeUnits = reader.u16();
    if (codeUnits < 2 || codeUnits > limit + 1) {
      throw new IllegalArgumentException(label + " UTF-16 length out of range: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    String decoded = new String(raw, StandardCharsets.UTF_16LE);
    if (decoded.charAt(codeUnits - 1) != '\u0000') {
      throw new IllegalArgumentException(label + " missing trailing NUL");
    }
    String text = decoded.substring(0, codeUnits - 1);
    if (classCode) {
      requireClassCode(text, label);
    } else {
      requireWireToken(text, label, limit);
    }
    return text;
  }

  public static byte[] skillLevel(
      Map<String, Object> skillInstance, int actorSerial, int skillTabIndex) {
    if (skillInstance == null || skillTabIndex < 0 || skillTabIndex > MAX_SKILL_TAB_INDEX) {
      throw new IllegalArgumentException("Invalid skill state");
    }
    return ActorInventoryNativeCodec.encode(
        6821,
        Map.of(
            "ActorSerial",
            Integer.toUnsignedLong(actorSerial),
            "Skills",
            List.of(Map.of("Value", skillInstance)),
            "RemovedEventOptionSerials",
            List.of(),
            "IsLearnSkill",
            0L,
            "SkillTabIndex",
            (long) skillTabIndex));
  }

  public static byte[] skillLevel(
      Database database,
      long characterId,
      String skillId,
      int level,
      int actorSerial,
      int skillTabIndex) {
    if (database != null && characterId > 0) {
      try {
        Map<String, Object> instance =
            new SkillInstanceDao(database).value(characterId, skillId, level);
        return skillLevel(instance, actorSerial, skillTabIndex);
      } catch (IllegalStateException fallback) {
        if (level > 0) {
          throw fallback;
        }
      }
    }
    return skillLevel(skillId, level, actorSerial, skillTabIndex);
  }

  public static byte[] skillLevel(
      String skillLevelKey,
      int skillLevelIndex,
      int inputSkillLevelIndex,
      int localSkillLevelIndex) {
    return ActorInventoryNativeCodec.skillLevel(
        skillLevelKey, skillLevelIndex, inputSkillLevelIndex, localSkillLevelIndex, false);
  }
}
