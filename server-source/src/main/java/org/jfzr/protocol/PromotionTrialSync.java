/* 【模块职责】核实转职试炼召唤请求并生成导师实体包。
 * 【上游入口与下游输出】GameHandler 的 0x3BB9 进入 createNpc，已验证情况下发 0x6D54。
 * 【线程模型与不变量】按当前试炼、角色、扇区和既有召唤记录判断；不要把导师当清场怪。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改请求或生成布局前后跑 StageRoomIntegrationRegression 和实际转职链。
 */

package org.jfzr.protocol;

import java.util.Arrays;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PromotionTrialSync {
  private static final String SAFE_TEAM = "NPC";
  private static final int MAX_ACTION_LENGTH = 64;

  private PromotionTrialSync() {}

  public static PromotionTrialSync.Request read(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    int u32 = (int) packetReader.u32();
    int currentU32 = (int) packetReader.u32();
    String string = QuestCodec.readString(packetReader);
    float currentF32 = f32(packetReader);
    float localF32 = f32(packetReader);
    float f322 = f32(packetReader);
    float f323 = f32(packetReader);
    float f324 = f32(packetReader);
    float f325 = f32(packetReader);
    String currentString = QuestCodec.readString(packetReader);
    int currentBool = bool(packetReader);
    int localBool = bool(packetReader);
    int bool2 = bool(packetReader);
    int bool3 = bool(packetReader);
    int bool4 = bool(packetReader);
    String localString = QuestCodec.readString(packetReader);
    long localU32 = packetReader.u32();
    if (packetReader.remaining() != 3) {
      throw new IllegalArgumentException("Unexpected CreateNpcByClient length");
    } else {
      return new PromotionTrialSync.Request(
          u32,
          currentU32,
          string,
          currentF32,
          localF32,
          f322,
          f323,
          f324,
          f325,
          currentString,
          currentBool,
          localBool,
          bool2,
          bool3,
          bool4,
          localString,
          localU32);
    }
  }

  public static void createNpc(GameContext gameContext, Session clientSession, byte[] payload) {
    Logger logger = LoggerFactory.getLogger(PromotionTrialSync.class);

    try {
      PromotionTrialSync.Request currentRequest = read(payload);
      String stage = clientSession.currentStage();
      String questNpcId = clientSession.questNpcId(currentRequest.master());
      if (clientSession.villageEntry()
          || clientSession.characterId() <= 0
          || !clientSession.isTrialMentor(currentRequest.master())
          || !new CharacterPromotionDao(gameContext.database())
              .summonAllowed(stage, questNpcId, currentRequest.npc())
          || !new CharacterPromotionDao(gameContext.database())
              .canSummonTrialTrainer(
                  clientSession.characterId(),
                  clientSession.currentStage(),
                  questNpcId,
                  currentRequest.npc())) {
        logger.warn(
            "[promotion] Reject scripted NPC characterId={} stage={} master={} mentor={} npc={}",
            new Object[] {
              clientSession.characterId(),
              clientSession.currentStage(),
              currentRequest.master(),
              questNpcId,
              currentRequest.npc()
            });
        return;
      }

      String dedupKey = stage + ":" + currentRequest.master() + ":" + currentRequest.npc();
      if (clientSession.trialSummon(dedupKey) != null) {
        return;
      }

      int nextWaveSerial = clientSession.stageRoom().combat().nextWaveSerial();
      byte[] currentBuild = build(currentRequest, nextWaveSerial, clientSession.playerSerial());
      clientSession.trialMentor(nextWaveSerial);
      gameContext.sendPacket(clientSession, new Packet(27988, currentBuild));
      // This normal CreateNpc (unlike CreatePopInfoNpc) has no source PopInfo row.
      // Register this trainer only after the stage/mentor allow-list succeeds, so ordinary
      // quest acceptance and delivery can both resolve the actor actually sent to this role.
      clientSession.questNpc(nextWaveSerial, currentRequest.npc());
      if (NpcClassifier.kindOf(currentRequest.npc()) == NpcClassifier.Kind.HOSTILE) {
        clientSession.stageRoom().combat().registerSummonedNpc(nextWaveSerial, stage);
      }
      clientSession.trialSummon(dedupKey, nextWaveSerial);
      logger.info(
          "[promotion] Phase2 trainer created stage={} mentor={} npc={} serial={}",
          new Object[] {stage, questNpcId, currentRequest.npc(), nextWaveSerial});
    } catch (RuntimeException runtimeException) {
      logger.warn("[promotion] Invalid scripted NPC request: {}", runtimeException.getMessage());
    }
  }

  public static byte[] build(
      PromotionTrialSync.Request inputRequest, int buildIndex, int inputBuildIndex) {
    String safeAction = sanitizeAction(inputRequest.action());
    byte[] currentCreateNpc =
        WaveSpawner.buildCreateNpc(
            inputRequest.npc(),
            safeAction,
            buildIndex,
            inputBuildIndex,
            inputRequest.x(),
            inputRequest.z(),
            inputRequest.dx(),
            inputRequest.dy(),
            inputRequest.dz(),
            0L,
            1.0F,
            1.0F,
            1.0F);
    PacketReader packetReader = new PacketReader(currentCreateNpc);

    for (int index = 0; index < 4; index++) {
      QuestCodec.readString(packetReader);
    }

    int position = packetReader.position();
    byte[] copyOfRange = Arrays.copyOfRange(currentCreateNpc, position, currentCreateNpc.length);
    put32(copyOfRange, 4, inputRequest.master());
    put32(copyOfRange, 8, inputRequest.request());
    copyOfRange[84] = 0;
    copyOfRange[85] = 0;
    copyOfRange[86] = 1;
    copyOfRange[87] = 0;
    copyOfRange[89] = 0;
    copyOfRange[90] = 0;
    copyOfRange[92] = 1;
    copyOfRange[94] = 1;
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(inputRequest.npc()))
        .bytes(RoleListBuilder.wstr(SAFE_TEAM))
        .bytes(RoleListBuilder.wstr(safeAction))
        .bytes(RoleListBuilder.wstr(""))
        .bytes(copyOfRange)
        .toByteArray();
  }

  private static String sanitizeAction(String action) {
    if (action == null || action.isEmpty() || action.length() > MAX_ACTION_LENGTH) {
      return "";
    }
    for (int index = 0; index < action.length(); index++) {
      if (!isSafeActionChar(action.charAt(index))) {
        return "";
      }
    }
    return action;
  }

  private static boolean isSafeActionChar(char ch) {
    return (ch >= 'a' && ch <= 'z')
        || (ch >= 'A' && ch <= 'Z')
        || (ch >= '0' && ch <= '9')
        || ch == '_';
  }

  private static float f32(PacketReader packetReader) {
    float intBitsToFloat = Float.intBitsToFloat((int) packetReader.u32());
    if (!Float.isFinite(intBitsToFloat)) {
      throw new IllegalArgumentException("Non-finite NPC vector");
    } else {
      return intBitsToFloat;
    }
  }

  private static int bool(PacketReader packetReader) {
    int number = packetReader.u8();
    if (number > 1) {
      throw new IllegalArgumentException("Invalid NPC flag");
    } else {
      return number;
    }
  }

  private static void put32(byte[] payload, int put32Index, int inputPut32Index) {
    for (int index = 0; index < 4; index++) {
      payload[put32Index + index] = (byte) (inputPut32Index >>> 8 * index);
    }
  }

  public static record Request(
      int master,
      int request,
      String npc,
      float x,
      float y,
      float z,
      float dx,
      float dy,
      float dz,
      String team,
      int controllable,
      int drop,
      int exp,
      int object,
      int unaffected,
      String action,
      long type) {}
}
