/*
 * 【模块职责】依据真实扇区场景和刷怪配置生成分段转场计划，支持只有可启动波次而无首批怪的扇区。
 * 【上游入口与下游输出】DungeonEntry 和 GameHandler 调用，向转场过程返回演员数及尾帧索引。
 * 【线程模型与不变量】调用方提供独立连接；没有合法初始波次的空扇区不可用，缺场景也不可用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展纯波次时同步验证条件和注册表，跑 UniversalStageRegression。
 */
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.ServerFrameCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageSegmentSynthesizer {
  private static final Logger log = LoggerFactory.getLogger(StageSegmentSynthesizer.class);
  public static final int FRAME_START_STAGE = 343;
  public static final int FRAME_SET_MISCS = 344;
  public static final int FRAME_SERVER_TIME = 345;
  public static final int FRAME_TAIL_1 = 346;
  public static final int FRAME_TAIL_2 = 347;
  public static final int FRAME_TAIL_3 = 348;
  public static final int FRAME_SET_EQUIPMENT = 349;

  private StageSegmentSynthesizer() {}

  public static boolean canSynthesize(
      Connection connection,
      StageInfoDao stageInfoDao,
      String canSynthesizeKey,
      String inputCanSynthesizeKey) {
    return configuredPopCount(connection, stageInfoDao, canSynthesizeKey, inputCanSynthesizeKey) >= 0;
  }

  private static int configuredPopCount(
      Connection connection, StageInfoDao dao, String stage, String sector) {
    if (stage == null || stage.isBlank() || sector == null || sector.isBlank()) {
      return -1;
    }

    long id = SdbSectorReader.sectorRowId(connection, stage, sector);
    if (id < 0) {
      return -1;
    }

    try (PreparedStatement findSector =
        connection.prepareStatement("SELECT SectorPath FROM Sector WHERE row_id=?")) {
      findSector.setLong(1, id);
      try (ResultSet rows = findSector.executeQuery()) {
        if (!rows.next() || rows.getString(1) == null || rows.getString(1).isBlank()) {
          return -1;
        }
      }
    } catch (java.sql.SQLException sqlFailure) {
      throw new IllegalStateException("Read configured sector scene failed", sqlFailure);
    }
    var graph = dao.catalog().stage(stage);
    var pops = graph == null ? SdbSectorReader.popInfos(connection, id)
        : dao.verifiedInitial(connection, stage, sector);
    if (pops.isEmpty()) {
      if (graph == null || !graph.sectors().containsKey(sector)) {
        return -1;
      }
      var area = graph.sectors().get(sector);
      boolean canStart = area.triggers().values().stream().anyMatch(trigger ->
          trigger.key().info() == 0 && trigger.condition().canStartEmpty()
              && trigger.hasCapacity(0, graph.maxActive()));
      return canStart ? 0 : -1;
    }
    for (var pop : pops) {
      if (pop.npcId() == null || pop.npcId().isBlank()) {
        return -1;
      }
    }

    return pops.size();
  }

  public static int popCount(Connection connection, String popCountKey, String inputPopCountKey) {
    long sectorRowId = SdbSectorReader.sectorRowId(connection, popCountKey, inputPopCountKey);
    return sectorRowId < 0L ? 0 : SdbSectorReader.popInfos(connection, sectorRowId).size();
  }

  public static boolean requiresCapturedScene(String requiresCapturedSceneKey) {
    return false;
  }

  public static int[] dataFrames() {
    return new int[] {343, 344, 345};
  }

  public static int[] actorFrames() {
    return new int[] {346, 347, 348, 349};
  }

  public static StageSegmentSynthesizer.TransferPlan sectorTransfer(
      Connection connection,
      StageInfoDao stageInfoDao,
      String sectorTransferKey,
      String inputSectorTransferKey) {
    int count = configuredPopCount(connection, stageInfoDao, sectorTransferKey, inputSectorTransferKey);
    if (count < 0) {
      return null;
    }

    {
      int number = -1;
      int currentNumber = -1;
      int localNumber = 1;
      int number2 = 0;

      for (ServerFrameCatalog.Definition definition : ServerFrameCatalog.metadata()) {
        if (number < 0 && definition.opcode() == 39432) {
          number = definition.referenceId();
        }

        if (currentNumber < 0 && definition.opcode() == 60229) {
          currentNumber = definition.referenceId();
        }
      }

      if (number < 0) {
        return null;
      } else {
        boolean bossSector = stageInfoDao.bossSector(sectorTransferKey, inputSectorTransferKey);
        if (!bossSector) {
          for (ServerFrameCatalog.Definition currentDefinition : ServerFrameCatalog.metadata()) {
            int referenceId = currentDefinition.referenceId();
            if (currentDefinition.opcode() == 38903
                && ServerFrameCatalog.opcodeAt(referenceId + 1) == 56143
                && ServerFrameCatalog.opcodeAt(referenceId + 2) == 5389) {
              localNumber = referenceId;
              number2 = referenceId + 2;
              break;
            }
          }

          if (localNumber > number2) {
            return null;
          }
        }

        return new StageSegmentSynthesizer.TransferPlan(
            number, currentNumber, localNumber, number2, count, bossSector);
      }
    }
  }

  public static record TransferPlan(
      int changeFrame, int clockFrame, int tailLo, int tailHi, int popCount, boolean boss) {
    public int[] pendingTail(boolean enabled) {
      return new int[] {1, 0, this.tailLo, this.tailHi, enabled ? 0 : 1, -1};
    }
  }
}
