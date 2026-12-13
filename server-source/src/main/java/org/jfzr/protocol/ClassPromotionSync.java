package org.jfzr.protocol;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterPromotionDao;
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
                new Packet(6821, skillLevel(text, 0, clientSession.playerSerial(), number)));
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
              skillLevel(currentText, 1, clientSession.playerSerial(), number);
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
