// 【模块职责】把背包行编码为物品定义、增量更新及空格通知。
// 【上游入口与下游输出】经济与装备同步调用；读取已提交行，使用 0xED8C 发布定义。
// 【线程模型与不变量】不会执行获得或销毁；定义和数量从结算结果传入。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增尾字段先对照原物品结构，验证空槽、堆叠及选项。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.game.GameContext;
import org.jfzr.net.WireDiagnostics;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BackpackSender {
  private static final Logger log = LoggerFactory.getLogger(BackpackSender.class);

  private BackpackSender() {}

  public static int sdbm(String index) {
    int number = 0;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      number = index.charAt(currentIndex) + (number << 6) + (number << 16) - number;
    }

    return number;
  }

  public static int sendAll(
      GameContext gameContext, FeatureDb featureDb, Session clientSession, long sendAllId) {
    if (!FeatureConfig.INV_SEND) {
      return 0;
    } else {
      int number = 0;

      try (Connection currentConnection = gameContext.database().open()) {
        currentConnection.setAutoCommit(false);

        for (FeatureDb.InvRow invRow : featureDb.inventory(sendAllId)) {
          if (!invRow.equipped()
              && invRow.slot() >= 0
              && send(gameContext, clientSession, invRow, currentConnection)) {
            number++;
          }
        }

        currentConnection.commit();
      } catch (SQLException sqlFailure) {
        throw new IllegalStateException("Restore inventory snapshot failed", sqlFailure);
      }

      log.info("[backpack] sent {} database item definitions (character={})", number, sendAllId);
      return number;
    }
  }

  public static byte[] buildDefinition(FeatureDb.InvRow invRow, int definitionIndex) {
    return buildDefinition(invRow, definitionIndex, false);
  }

  public static byte[] buildDefinition(
      FeatureDb.InvRow invRow, int definitionIndex, boolean enabled) {
    return definition(
        invRow,
        Math.max(0, definitionIndex),
        FeatureConfig.DELTA_UPDATE,
        FeatureConfig.MOVE_REASON);
  }

  public static byte[] buildCommittedDefinition(Connection connection, FeatureDb.InvRow row) {
    return definition(
        row, row.count(), FeatureConfig.DELTA_UPDATE, FeatureConfig.MOVE_REASON, connection);
  }

  public static byte[] buildAcquired(FeatureDb.InventoryChange inventoryChange) {
    return definition(
        inventoryChange.item(), inventoryChange.item().count(), inventoryChange.added(), 1);
  }

  public static byte[] buildDelete(FeatureDb.InvRow invRow, int deleteIndex) {
    return buildEmpty(Math.max(0, invRow.tab()), invRow.slot(), -Math.max(1, deleteIndex));
  }

  public static byte[] buildEmpty(int emptyIndex, int inputEmptyIndex) {
    return buildEmpty(emptyIndex, inputEmptyIndex, -1);
  }

  private static byte[] buildEmpty(int emptyIndex, int inputEmptyIndex, int localEmptyIndex) {
    return encode(
        emptyIndex,
        inputEmptyIndex,
        InventoryItemBusiness.empty(),
        localEmptyIndex,
        FeatureConfig.MOVE_REASON);
  }

  private static byte[] definition(
      FeatureDb.InvRow invRow,
      int definitionIndex,
      int inputDefinitionIndex,
      int localDefinitionIndex) {
    return definition(invRow, definitionIndex, inputDefinitionIndex, localDefinitionIndex, null);
  }

  private static byte[] definition(
      FeatureDb.InvRow invRow,
      int definitionIndex,
      int inputDefinitionIndex,
      int localDefinitionIndex,
      Connection inputConnection) {
    if (FeatureConfig.MOVE_FLAGS > 0) {
      throw new IllegalStateException(
          "SetItem optional flags are derived from typed instance fields");
    } else {
      return encode(
          Math.max(0, invRow.tab()),
          invRow.slot(),
          inputConnection == null
              ? InventoryItemBusiness.inventory(invRow, definitionIndex)
              : InventoryItemBusiness.inventory(inputConnection, invRow, definitionIndex),
          inputDefinitionIndex,
          localDefinitionIndex);
    }
  }

  private static byte[] encode(
      int encodeIndex,
      int inputEncodeIndex,
      Map<String, Object> lookup,
      int localEncodeIndex,
      int encodeIndex2) {
    if (encodeIndex >= 0 && inputEncodeIndex >= 0 && inputEncodeIndex <= 65535) {
      return ActorInventoryNativeCodec.encode(
          60812,
          Map.of(
              "TabIndex",
              (long) encodeIndex,
              "ItemInfo",
              lookup,
              "SlotIndex",
              (long) inputEncodeIndex,
              "DeltaStackCount",
              (long) localEncodeIndex,
              "ChangeReason",
              Integer.toUnsignedLong(encodeIndex2),
              "OldItemId",
              ""));
    } else {
      throw new IllegalArgumentException("Invalid inventory position");
    }
  }

  private static boolean send(
      GameContext gameContext,
      Session clientSession,
      FeatureDb.InvRow invRow,
      Connection inputConnection) {
    if (!FeatureConfig.INV_DEF) {
      return false;
    } else {
      try {
        byte[] currentDefinition =
            definition(
                invRow,
                Math.max(1, invRow.count()),
                1,
                FeatureConfig.RESTORE_REASON,
                inputConnection);
        gameContext.sendInventoryDefinition(clientSession, currentDefinition);
        if (FeatureConfig.INV_REPLAY_ALL) {
          log.warn(
              "[backpack] obsolete capture-segment replay ignored; only database SetItem is sent");
        }

        if (WireDiagnostics.frames()) {
          log.info(
              "[backpack] restored tab={} slot={} item={} serial={} stack={} reason={}",
              new Object[] {
                invRow.tab(),
                invRow.slot(),
                invRow.itemId(),
                invRow.id(),
                invRow.count(),
                FeatureConfig.RESTORE_REASON
              });
        }
        return true;
      } catch (RuntimeException runtimeException) {
        log.warn("[backpack] item definition failed: {}", runtimeException.getMessage());
        return false;
      }
    }
  }
}
