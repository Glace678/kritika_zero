/* 【模块职责】处理角色成长、经验、等级及其在线回执投影。
 * 【上游入口与下游输出】GameContext、MonsterExperienceSync、QuestSync 和 StageSettlementSync 使用此处的经验及角色字段适配。
 * 【线程模型与不变量】只对匹配的会话角色发布；保留阶段性快照与持久化边界，不能按回包补发一次奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改经验或字段后跑 zenith_native_journey.py 的结算与重登对账。
 */

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12SocialActivityEventService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ProgressionSync {
  private static final Logger log = LoggerFactory.getLogger(ProgressionSync.class);
  public static final int LEVEL = 0;
  public static final int XP = 1;
  public static final int SP = 2;
  public static final int GOLD = 3;
  public static final int QUEST_CAUSE = 8;
  public static final int XP_QUEST_CAUSE = 3;
  public static final int XP_NPC_CAUSE = 1;

  private ProgressionSync() {}

  public static byte[] playerInfo(
      String playerInfoKey,
      int playerInfoIndex,
      long playerInfoId,
      long inputPlayerInfoId,
      int inputPlayerInfoIndex) {
    if (playerInfoIndex == 1) {
      throw new IllegalArgumentException("XP requires ExpReportData JSON; use experience()");
    } else {
      return new PacketWriter()
          .bytes(RoleListBuilder.wstr(playerInfoKey))
          .u32((long) playerInfoIndex)
          .bytes(RoleListBuilder.wstr(Long.toString(playerInfoId)))
          .bytes(RoleListBuilder.wstr(Long.toString(inputPlayerInfoId)))
          .u32((long) inputPlayerInfoIndex)
          .toByteArray();
    }
  }

  public static byte[] experience(
      String experienceKey, long experienceId, long inputExperienceId, int experienceIndex) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(experienceKey))
        .u32(1L)
        .bytes(RoleListBuilder.wstr(Long.toString(experienceId)))
        .bytes(RoleListBuilder.wstr(ExpReportCodec.encode(inputExperienceId)))
        .u32((long) experienceIndex)
        .toByteArray();
  }

  public static boolean isCapturedExperience(
      GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 9317 && clientSession.characterId() > 0) {
      PacketReader packetReader = new PacketReader(packet.body());
      String string = QuestCodec.readString(packetReader);
      if (packetReader.u32() != 1L) {
        return false;
      } else {
        CharacterDao.Character character =
            gameContext.characters().findById((long) clientSession.characterId());
        return character != null && character.name().equals(string);
      }
    } else {
      return false;
    }
  }

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 15724) {
      return rewriteDynamicProgression(gameContext, packet);
    }
    if (packet.opcode() == 9317 && clientSession.characterId() > 0) {
      return rewriteProgressionNotice(gameContext, clientSession, packet);
    }
    return packet;
  }

  private static Packet rewriteDynamicProgression(GameContext gameContext, Packet packet) {
    PacketReader packetReader = new PacketReader(packet.body());
    String string = QuestCodec.readString(packetReader);
    String currentString = QuestCodec.readString(packetReader);
    CharacterDao.Character character =
        gameContext.characters().findByLoginAndName(string, currentString);
    if (character == null) {
      return packet;
    } else {
      int position = packetReader.position();
      if (packet.body().length < position + 12) {
        throw new IllegalArgumentException("Short DynamicPlayerInfo");
      } else {
        byte[] clone = (byte[]) packet.body().clone();
        put32(clone, position + 4, (long) character.level());
        put32(clone, position + 8, character.exp());
        return new Packet(packet.opcode(), clone);
      }
    }
  }

  private static Packet rewriteProgressionNotice(
      GameContext gameContext, Session clientSession, Packet packet) {
    PacketReader currentPacketReader = new PacketReader(packet.body());
    String localString = QuestCodec.readString(currentPacketReader);
    int u32 = (int) currentPacketReader.u32();
    if (u32 >= 0 && u32 <= 2) {
      CharacterDao.Character currentCharacter =
          gameContext.characters().findById((long) clientSession.characterId());
      if (currentCharacter != null && currentCharacter.name().equals(localString)) {
        QuestCodec.readString(currentPacketReader);
        QuestCodec.readString(currentPacketReader);
        int currentU32 = (int) currentPacketReader.u32();
        CharacterProgressionDao.State state =
            gameContext.progression().state(currentCharacter.id());
        long identifier;
        if (u32 == 0) {
          identifier = (long) state.level();
        } else {
          if (u32 == 1) {
            identifier = state.exp();
          } else {
            identifier = (long) state.skillPoints();
          }
        }

        return u32 == 1
            ? packet
            : new Packet(
                packet.opcode(), playerInfo(localString, u32, identifier, identifier, currentU32));
      } else {
        return packet;
      }
    } else {
      return packet;
    }
  }

  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 7641 && clientSession.characterId() > 0) {
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character != null) {
        CharacterProgressionDao.State state =
            gameContext.progression().state((long) clientSession.characterId());
        gameContext.sendRaw(
            clientSession,
            new Packet(
                9317,
                playerInfo(
                    character.name(),
                    2,
                    (long) state.skillPoints(),
                    (long) state.skillPoints(),
                    0)));
        SkillGrowthSync.publish(gameContext, clientSession);
      }
    }
  }

  public static void publish(
      GameContext gameContext, Session clientSession, CharacterProgressionDao.Change change) {
    publish(gameContext, clientSession, change, 3);
  }

  public static void publish(
      GameContext gameContext,
      Session clientSession,
      CharacterProgressionDao.Change change,
      int publishIndex) {
    CharacterDao.Character character =
        gameContext.characters().findById((long) clientSession.characterId());
    if (character != null) {
      CharacterProgressionDao.State state = change.before();
      CharacterProgressionDao.State currentState = change.after();
      if (currentState.level() != state.level()) {
        gameContext.sendRaw(
            clientSession,
            new Packet(
                9317,
                playerInfo(
                    character.name(), 0, (long) currentState.level(), (long) state.level(), 0)));
      }

      if (change.applied() && change.amount() > 0L) {
        gameContext.sendRaw(
            clientSession,
            new Packet(
                9317,
                experience(character.name(), currentState.exp(), change.amount(), publishIndex)));
      }

      gameContext.sendRaw(
          clientSession,
          new Packet(
              9317,
              playerInfo(
                  character.name(),
                  2,
                  (long) currentState.skillPoints(),
                  (long) state.skillPoints(),
                  0)));
      if (currentState.level() != state.level()) {
        if (org.jfzr.game.StarterQuestSync.eligibleTransition(gameContext, clientSession)) {
          new org.jfzr.game.QuestSync(gameContext).restore(clientSession);
        }

        SkillGrowthSync.publish(gameContext, clientSession);
        InventoryCapacitySync.publish(gameContext, clientSession);
        ActorEquipmentStatusSync.publish(gameContext, clientSession);
        StageLicenseSync.publish(gameContext, clientSession);
        notifyMentorLevelUp(gameContext, character.id(), state.level(), currentState.level());
        notifyLevelReserve(
            gameContext, clientSession, character.id(), state.level(), currentState.level());
      }
    }
  }

  private static void notifyLevelReserve(
      GameContext gameContext, Session clientSession, long characterId, int oldLevel, int newLevel) {
    if (newLevel <= oldLevel
        || characterId <= 0L
        || characterId > Integer.MAX_VALUE
        || gameContext == null
        || gameContext.database() == null) {
      return;
    }
    try {
      P12WaveStateDao stateDao =
          new P12WaveStateDao(
              gameContext.database(), P12WaveRouter.batchEngineFor(gameContext.database()));
      Map<String, Object> syncOverrides = new LinkedHashMap<>();
      if (P12SocialActivityEventService.onCharacterLevelUp(
          stateDao, (int) characterId, newLevel, syncOverrides)) {
        P12SocialActivityEventService.flushLevelUpRewardSync(
            gameContext, clientSession, syncOverrides);
      }
    } catch (RuntimeException failure) {
      log.warn(
          "[event] level-reserve auto-claim hook failed char={} level={}: {}",
          characterId,
          newLevel,
          failure.getMessage());
    }
  }

  private static void notifyMentorLevelUp(
      GameContext gameContext, long characterId, int oldLevel, int newLevel) {
    if (newLevel <= oldLevel
        || !Boolean.parseBoolean(System.getProperty("jfzr.ranking.mentorHookWrite", "true"))
        || gameContext == null
        || gameContext.database() == null) {
      return;
    }
    try {
      P12WaveStateDao stateDao =
          new P12WaveStateDao(
              gameContext.database(), P12WaveRouter.batchEngineFor(gameContext.database()));
      P12SocialService.onApprenticeLevelUp(stateDao, characterId, newLevel);
    } catch (RuntimeException failure) {
      log.warn(
          "[mentor] level-up auto-graduation hook failed char={} level={}: {}",
          characterId,
          newLevel,
          failure.getMessage());
    }
  }

  private static void put32(byte[] payload, int put32Index, long put32Id) {
    for (int index = 0; index < 4; index++) {
      payload[put32Index + index] = (byte) ((int) (put32Id >>> 8 * index));
    }
  }
}
