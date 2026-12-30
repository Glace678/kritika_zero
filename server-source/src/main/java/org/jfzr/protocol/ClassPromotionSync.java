/* 【模块职责】发布转职后的职业变化及相关技能和快捷栏投影。
 * 【上游入口与下游输出】QuestSync 执行已确认转职后调用；发送 0x2465 职业变化及 0x1AA5 技能等级。
 * 【线程模型与不变量】根据已落库的旧职业、新职业和当前序号组包，不决定转职资格。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 zenith_native_journey.py 与角色转职回归，核对重登。
 */

package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class ClassPromotionSync {
  private ClassPromotionSync() {}

  public static byte[] classChanged(
      String classChangedKey, String inputClassChangedKey, String localClassChangedKey) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(classChangedKey))
        .u32(8L)
        .bytes(RoleListBuilder.wstr(localClassChangedKey))
        .bytes(RoleListBuilder.wstr(inputClassChangedKey))
        .u32(0L)
        .toByteArray();
  }

  public static void publish(
      GameContext gameContext, Session clientSession, CharacterPromotionDao.Change change) {
    if (change != null) {
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character != null) {
        int number =
            Integer.parseInt(gameContext.stageInfos().setting("promotion.skill_tab_index"));

        for (String text : change.removedSkills()) {
          if (clientSession.playerSerial() != 0) {
            gameContext.sendPacket(
                clientSession,
                new Packet(
                    6821,
                    skillLevel(
                        gameContext.database(),
                        character.id(),
                        text,
                        0,
                        clientSession.playerSerial(),
                        number)));
          }
        }

        gameContext.sendRaw(
            clientSession,
            new Packet(9317, classChanged(character.name(), change.oldClass(), change.newClass())));

        for (String currentText :
            (java.lang.Iterable<String>)
                (java.lang.Iterable<?>)
                    (clientSession.playerSerial() == 0 ? List.of() : change.grantedSkills())) {
          byte[] currentSkillLevel =
              skillLevel(
                  gameContext.database(),
                  character.id(),
                  currentText,
                  1,
                  clientSession.playerSerial(),
                  number);
          gameContext.sendPacket(clientSession, new Packet(6821, currentSkillLevel));
        }

        for (int currentNumber : change.oldSlots()) {
          gameContext.sendPacket(
              clientSession,
              new Packet(6267, QuickSlotBuilder.build(currentNumber, "SKILL", null)));
        }

        SkillGrowthSync.publish(gameContext, clientSession);
        gameContext
            .classSkills()
            .slotOrderMap(character.id())
            .forEach(
                (inputNumber, publishKey) ->
                    gameContext.sendPacket(
                        clientSession,
                        new Packet(
                            6267, QuickSlotBuilder.build(inputNumber, "SKILL", publishKey))));
        gameContext.sendRaw(
            clientSession,
            new Packet(
                9317,
                ProgressionSync.playerInfo(
                    character.name(), 2, (long) change.newSp(), (long) change.oldSp(), 0)));
        clientSession.actorStatusPublishedRevision(null);
        ActorEquipmentStatusSync.publish(gameContext, clientSession);
      }
    }
  }

  public static byte[] skillLevel(
      Map<String, Object> skillInstance, int actorSerial, int skillTabIndex) {
    if (skillInstance == null || skillTabIndex < 0 || skillTabIndex > 65535) {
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
      byte[] payload,
      String skillLevelKey,
      int skillLevelIndex,
      int inputSkillLevelIndex,
      int localSkillLevelIndex) {
    return skillLevel(skillLevelKey, skillLevelIndex, inputSkillLevelIndex, localSkillLevelIndex);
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
