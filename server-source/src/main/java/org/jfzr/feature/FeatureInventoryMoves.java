// 【模块职责】处理库存视图和移动结果回执。
// 【上游入口与下游输出】FeatureHandler 接收已正常分派的玩家库存请求。
// 【线程模型与不变量】复用原会话及库存事务，提交后再发布结果。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对槽位、数量与移动失败情形，不能重放静态回执。
// Inventory presentation and move results. Owned by the same FeatureHandler session lifecycle.
package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.InventoryBuilder;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class FeatureInventoryMoves {
  private static final Logger log = LoggerFactory.getLogger(FeatureHandler.class);
  private final GameContext ctx;
  private final FeatureDb db;
  private final BiConsumer<Session, Packet> packetSender;

  FeatureInventoryMoves(GameContext ctx, FeatureDb db) {
    this(ctx, db, ctx::sendPacket);
  }

  FeatureInventoryMoves(GameContext ctx, FeatureDb db, BiConsumer<Session, Packet> packetSender) {
    this.ctx = ctx;
    this.db = db;
    this.packetSender = packetSender;
  }

  private String inventoryCharacterName(Session clientSession) {
    String text = null;

    try {
      for (CharacterDao.Character character :
          this.ctx.characters().listByLogin(clientSession.account())) {
        if (character.id() == (long) clientSession.characterId()) {
          text = character.name();
          break;
        }
      }
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[inventory] \u89e3\u6790\u89d2\u8272\u540d\u5931\u8d25: {}",
          runtimeException.getMessage());
    }
    return text;
  }

  private void sendDynamicInventory(Session clientSession, String text) {
    TreeMap<Integer, List<InventoryDao.Item>> itemByKey = new TreeMap<>();
    int number = 0;

    for (FeatureDb.InvRow invRow : this.db.inventory((long) clientSession.characterId())) {
      if (!invRow.equipped() && invRow.slot() >= 0) {
        int currentTab = invRow.tab();
        long identifier = invRow.id();
        itemByKey
            .computeIfAbsent(currentTab, inputNumber -> new ArrayList<>())
            .add(
                new InventoryDao.Item(
                    invRow.id(),
                    (long) clientSession.characterId(),
                    SlotKey.of(invRow.slot()),
                    invRow.slot(),
                    identifier,
                    0L,
                    invRow.itemId(),
                    invRow.itemRowId(),
                    "LOW",
                    100.0,
                    invRow.count(),
                    invRow.equipped()));
        number++;
      }
    }

    int currentNumber = 0;

    for (int index = 0; index < 13; index++) {
      List entries = itemByKey.getOrDefault(index, List.of());
      int localNumber =
          new InventoryCapacityDao(this.db.database())
              .capacity((long) clientSession.characterId(), index);
      byte[] build =
          InventoryBuilder.build(clientSession.account(), text, index, entries, localNumber);
      if (build == null) {
        log.warn("[inventory] \u9875 {} \u6784\u9020\u5931\u8d25", index);
      } else {
        this.packetSender.accept(clientSession, new Packet(63012, build));
        currentNumber++;
        if (!entries.isEmpty()) {
          log.info(
              "[inventory]   \u2605\u9875 {} \u4e0b\u53d1 {} \u4ef6 ({}B)",
              new Object[] {index, entries.size(), build.length});
        }
      }
    }

    log.info(
        "[inventory] \u2605\u52a8\u6001\u80cc\u5305\u5df2\u4e0b\u53d1\uff1a\u89d2\u8272={}"
            + " \u7269\u54c1={} \u4ef6\uff0c\u5171 {} \u9875",
        new Object[] {text, number, currentNumber});
  }

  void pushInventory(Session clientSession) {
    if (!FeatureConfig.INVENTORY_DYNAMIC
        || clientSession == null
        || clientSession.characterId() <= 0) {
      return;
    }
    String text = inventoryCharacterName(clientSession);
    if (text == null) {
      log.info(
          "[inventory]"
              + " \u52a8\u6001\u80cc\u5305\u8df3\u8fc7\uff1a\u672a\u89e3\u6790\u5230\u89d2\u8272\uff08id={}\uff09",
          clientSession.characterId());
    } else {
      sendDynamicInventory(clientSession, text);
    }
  }

  private void sendMoveResult(Session clientSession, int sendMoveResultIndex) {
    try {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(8);

      for (int index = 0; index < 4; index++) {
        payloadStream.write(sendMoveResultIndex >>> 8 * index & 0xFF);
      }

      byte[] toByteArray = payloadStream.toByteArray();
      this.packetSender.accept(clientSession, new Packet(1645, toByteArray));
      log.info("[move] 0x066D Result={} ({}B)", sendMoveResultIndex, toByteArray.length);
    } catch (RuntimeException runtimeException) {
      log.warn("[move] \u7ed3\u679c\u5e27\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private void sendSwapResult(Session clientSession, int sendSwapResultIndex) {
    try {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(8);

      for (int index = 0; index < 4; index++) {
        payloadStream.write(sendSwapResultIndex >>> 8 * index & 0xFF);
      }

      byte[] toByteArray = payloadStream.toByteArray();
      this.packetSender.accept(clientSession, new Packet(63630, toByteArray));
      log.info("[move] 0xF88E Result={} ({}B)", sendSwapResultIndex, toByteArray.length);
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[move] \u4ea4\u6362\u7ed3\u679c\u5e27\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private void sendRearrange(
      Session clientSession,
      int sendRearrangeIndex,
      int inputSendRearrangeIndex,
      int localSendRearrangeIndex,
      int sendRearrangeIndex2) {
    try {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(32);
      payloadStream.write(sendRearrangeIndex & 0xFF);
      payloadStream.write(sendRearrangeIndex >>> 8 & 0xFF);
      payloadStream.write(sendRearrangeIndex >>> 16 & 0xFF);
      payloadStream.write(sendRearrangeIndex >>> 24 & 0xFF);
      payloadStream.write(119);
      payloadStream.write(200);
      payloadStream.write(60);
      payloadStream.write(57);
      if (FeatureConfig.REARRANGE_FLAT) {
        payloadStream.write(1);
        payloadStream.write(0);
        payloadStream.write(0);
        payloadStream.write(0);
        payloadStream.write(98);
        payloadStream.write(83);
      } else {
        payloadStream.write(211);
        payloadStream.write(203);
      }

      payloadStream.write(154);
      payloadStream.write(179);
      payloadStream.write(inputSendRearrangeIndex & 0xFF);
      payloadStream.write(inputSendRearrangeIndex >>> 8 & 0xFF);
      payloadStream.write(localSendRearrangeIndex & 0xFF);
      payloadStream.write(localSendRearrangeIndex >>> 8 & 0xFF);
      payloadStream.write(sendRearrangeIndex2 & 0xFF);
      payloadStream.write(0);
      payloadStream.write(0);
      payloadStream.write(0);
      byte[] toByteArray = payloadStream.toByteArray();
      this.packetSender.accept(clientSession, new Packet(17233, toByteArray));
      log.info(
          "[move] 0x4351 RearrangeItem tab={} pair=({},{}) Result={} flat={} ({}B)",
          new Object[] {
            sendRearrangeIndex,
            inputSendRearrangeIndex,
            localSendRearrangeIndex,
            sendRearrangeIndex2,
            FeatureConfig.REARRANGE_FLAT,
            toByteArray.length
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[move] 0x4351 \u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private static byte[] describeMoveSlot(
      FeatureDb.InvRow localInvRow, FeatureDb.InvRow invRow2, int localNumber, int number2) {
    byte[] payload;
    if (localInvRow == null) {
      if (invRow2 != null) {
        payload = BackpackSender.buildDelete(invRow2, Math.max(1, invRow2.count()));
      } else {
        payload = BackpackSender.buildEmpty(localNumber, number2);
      }

    } else {
      payload =
          BackpackSender.buildDefinition(localInvRow, Math.max(1, localInvRow.count()), false);
    }
    return payload;
  }

  private void sendMoveSlotChanges(
      Session clientSession,
      int localNumber,
      int number,
      int currentNumber,
      FeatureDb.SlotMove slotMove,
      FeatureDb.InvRow invRow,
      FeatureDb.InvRow currentInvRow) {
    for (int number2 : new int[] {number, currentNumber}) {
      if (number2 != number || FeatureConfig.MOVE_SRC_FRAME) {
        FeatureDb.InvRow localInvRow = number2 == number ? slotMove.source() : slotMove.target();
        FeatureDb.InvRow invRow2 = number2 == number ? invRow : currentInvRow;
        byte[] payload = describeMoveSlot(localInvRow, invRow2, localNumber, number2);
        if (payload != null) {
          this.packetSender.accept(clientSession, new Packet(60812, payload));
          log.info(
              "[move] 0xED8C slot={} {}",
              number2,
              localInvRow == null ? "(\u7a7a\u5b9a\u4e49)" : localInvRow.itemId());
          StringBuilder textBuilder = new StringBuilder();

          for (byte flag : payload) {
            textBuilder.append(String.format("%02x", flag & 255));
          }

          log.info(
              "[move] 0xED8C hex slot={} len={} data={}",
              new Object[] {number2, payload.length, textBuilder});
        }
      }
    }
  }

  private void publishInventoryMoveResults(
      Session clientSession, int localNumber, int number, int currentNumber, boolean enabled) {
    try {
      if (FeatureConfig.MOVE_PUSH_TABLE) {
        this.pushInventory(clientSession);
      }
    } catch (RuntimeException currentRuntimeException) {
      log.warn(
          "[move] \u80cc\u5305\u8868\u91cd\u53d1\u5931\u8d25: {}",
          currentRuntimeException.getMessage());
    }

    if (FeatureConfig.MOVE_SEND_RESULT) {
      this.sendMoveResult(clientSession, FeatureConfig.MOVE_RESULT);
    }

    if (enabled) {
      for (FeatureDb.InvRow invRow3 : this.db.inventory((long) clientSession.characterId())) {
        if (!invRow3.equipped()
            && invRow3.tab() == localNumber
            && (invRow3.slot() == number || invRow3.slot() == currentNumber)
            && FeatureConfig.MOVE_SEND_RESULT) {
          this.sendSwapResult(clientSession, FeatureConfig.MOVE_RESULT);
        }
      }
    }
  }

  private void sendMoveFailure(Session clientSession, int tab, int src, int dst) {
    if (FeatureConfig.REARRANGE_SEND) {
      this.sendRearrange(clientSession, tab, src, dst, 1);
    } else {
      this.sendMoveResult(clientSession, 1);
    }
  }

  void onMoveItem(Session clientSession, Packet packet) {
    if (clientSession == null) {
      log.warn("[move] missing session");
      return;
    }

    int localNumber = 0;
    int number = 0;
    int currentNumber = 0;
    try {
      if (clientSession.characterId() <= 0) {
        log.warn("[move] unauthenticated character");
        this.sendMoveFailure(clientSession, 0, 0, 0);
        return;
      }

      byte[] currentBody = packet == null ? null : packet.body();
      if (currentBody == null || currentBody.length < 10) {
        log.warn("[move] short frame");
        this.sendMoveFailure(clientSession, 0, 0, 0);
        return;
      }

      number = currentBody[4] & 255 | (currentBody[5] & 255) << 8;
      currentNumber = currentBody[8] & 255 | (currentBody[9] & 255) << 8;
      localNumber =
          currentBody[0] & 255
              | (currentBody[1] & 255) << 8
              | (currentBody[2] & 255) << 16
              | (currentBody[3] & 255) << 24;

      if (number == currentNumber) {
        log.warn("[move] same slot tab={} slot={}", localNumber, number);
        this.sendMoveFailure(clientSession, localNumber, number, currentNumber);
        return;
      }

      FeatureDb.SlotMove slotMove =
          this.db.swapSlots((long) clientSession.characterId(), localNumber, number, currentNumber);
      FeatureDb.InvRow invRow = slotMove.beforeSource();
      FeatureDb.InvRow currentInvRow = slotMove.beforeTarget();
      boolean enabled = invRow != null && currentInvRow != null;
      if (FeatureConfig.REARRANGE_SEND) {
        this.sendRearrange(
            clientSession, localNumber, number, currentNumber, FeatureConfig.MOVE_RESULT);
      } else {
        sendMoveSlotChanges(
            clientSession, localNumber, number, currentNumber, slotMove, invRow, currentInvRow);
        publishInventoryMoveResults(clientSession, localNumber, number, currentNumber, enabled);
      }

      log.info(
          "[move] tab={} src={} dst={} stored+refreshed",
          new Object[] {localNumber, number, currentNumber});
    } catch (RuntimeException localRuntimeException) {
      log.warn("[move] failed: {}", localRuntimeException.getMessage());
      this.sendMoveFailure(clientSession, localNumber, number, currentNumber);
    }
  }
}
