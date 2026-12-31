/* 【模块职责】编解码消耗品使用请求、用后状态和结果字段。
 * 【上游入口与下游输出】ConsumableUseService 与 SkillResetSync 调用，结果 0x3725 接收已核实的使用状态。
 * 【线程模型与不变量】只解析槽位或编码业务结果，不扣堆叠、不重置技能。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改状态或包体后跑 Phase8PlayabilityRegression，并核对合法使用与拒绝。
 */

package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Map;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class ConsumableUseCodec {
  public static final int RESULT = 14117;

  private ConsumableUseCodec() {}

  public static ConsumableUseCodec.Request request(byte[] payload) {
    if (payload != null && (payload.length == 6 || payload.length == 9)) {
      PacketReader packetReader = new PacketReader(payload);
      long u32 = packetReader.u32();
      if (u32 > 2147483647L) {
        throw new IllegalArgumentException("Invalid inventory tab");
      } else {
        return new ConsumableUseCodec.Request((int) u32, packetReader.u16());
      }
    } else {
      throw new IllegalArgumentException("Invalid UseItem request length");
    }
  }

  public static byte[] used(FeatureDb.InvRow invRow, int usedIndex) {
    byte[] payload =
        usedIndex == 0
            ? BackpackSender.buildEmpty(invRow.tab(), invRow.slot())
            : BackpackSender.buildDefinition(invRow, usedIndex);
    if (payload == null) {
      throw new IllegalStateException("Missing inventory item template");
    } else {
      put32(payload, payload.length - 12, -1);
      put32(payload, payload.length - 8, 3);
      return payload;
    }
  }

  public static int result(String resultKey) {
    return switch (resultKey) {
      case "OK" -> 0;
      case "NO_USABLE_ITEM" -> 1;
      case "LEVEL_LIMIT" -> 3;
      case "INVENTORY_FULL" -> 6;
      case "COOLDOWN_NOT_FINISHED" -> 8;
      case "NO_CHARACTER" -> 16;
      case "UNKNOWN_COOLDOWN" -> 17;
      case "PLAYER_IS_DEAD" -> 19;
      case "CURRENT_HP_FULL" -> 20;
      case "CURRENT_MP_FULL" -> 21;
      case "CURRENT_HP_AND_MP_FULL" -> 22;
      case "CANNOT_USE_IN_VILLAGE" -> 23;
      case "TITLE_ALREADY_ACTIVE" -> 34;
      default -> 47;
    };
  }

  public static int effect(String effectKey) {
    return switch (effectKey) {
      case "OPEN_ITEMPACKAGE" -> 6;
      case "ACTIVE_TITLE" -> 37;
      default -> 0;
    };
  }

  public static byte[] reply(
      GameContext gameContext, Session clientSession, ConsumableUseDao.Outcome outcome) {
    PacketWriter packetWriter =
        new PacketWriter()
            .u32((long) result(outcome.code()))
            .u32((long) clientSession.playerSerial());
    packetWriter.fieldTag("ItemInfo");
    if (outcome.before() == null) {
      packetWriter.u16(24720).u16(0).u32(0L);
    } else {
      packetWriter.bytes(
          item(gameContext, clientSession, outcome.before(), outcome.before().count()));
    }

    packetWriter
        .u32((long) effect(outcome.effect()))
        .fieldTag("UseItemOutputItems")
        .fieldTag("array")
        .u32((long) outcome.rewards().size());

    for (int index = 0; index < outcome.rewards().size(); index++) {
      FeatureDb.InvRow invRow = outcome.rewards().get(index).item();
      packetWriter
          .fieldTag("item_" + index)
          .bytes(item(gameContext, clientSession, invRow, invRow.count()));
    }

    packetWriter
        .fieldTag("RecoveredFatigues")
        .fieldTag("associative_array")
        .u32(0L)
        .fieldTag("BlockExpiration")
        .u16(30425)
        .u64(0L);
    return packetWriter.toByteArray();
  }

  private static byte[] item(
      GameContext gameContext, Session clientSession, FeatureDb.InvRow invRow, int itemIndex) {
    byte[] currentDefinition = BackpackSender.buildDefinition(invRow, itemIndex);
    if (currentDefinition == null) {
      throw new IllegalStateException("Missing item template");
    }
    currentDefinition =
        InventoryItemMetadataSync.rewrite(
                gameContext, clientSession, new Packet(60812, currentDefinition))
            .body();
    if (gameContext
            .equipment()
            .inventoryMetadata(
                (long) clientSession.characterId(),
                invRow.id(),
                invRow.tab(),
                ItemHash.of(invRow.itemId()))
        == null) {
      currentDefinition = withOriginalGrade(gameContext, invRow, currentDefinition);
    }

    return Arrays.copyOfRange(currentDefinition, 6, currentDefinition.length - 14);
  }

  private static byte[] withOriginalGrade(GameContext gameContext, FeatureDb.InvRow item,
      byte[] definition) {
    try (Connection connection = gameContext.database().open();
        PreparedStatement query =
            connection.prepareStatement("SELECT Grade FROM ItemInfo WHERE row_id=? AND Id=?")) {
      query.setLong(1, item.itemRowId());
      query.setString(2, item.itemId());
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Consumed item definition missing");
        }
        return EquipmentCodec.patchInventoryMetadata(definition, rows.getString(1), 0.0F, Map.of());
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Encode consumed source item failed", failure);
    }
  }

  private static void put32(byte[] payload, int put32Index, int inputPut32Index) {
    for (int index = 0; index < 4; index++) {
      payload[put32Index + index] = (byte) (inputPut32Index >>> 8 * index);
    }
  }

  public static record Request(int tab, int slot) {}
}
