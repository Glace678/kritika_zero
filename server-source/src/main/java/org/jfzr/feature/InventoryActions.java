// 【模块职责】处理背包格及物品动作的游戏入口。
// 【上游入口与下游输出】GameHandler 调用并提交给库存业务；输出变化而非重建整个物品。
// 【线程模型与不变量】请求来源以当前角色为准，格位和实例归属于同一库存。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查重叠格、错误角色和物品不存在时不会写入。

package org.jfzr.feature;

import java.util.List;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class InventoryActions {
  private static final Logger log = LoggerFactory.getLogger(InventoryActions.class);
  private final GameContext context;
  private final InventoryActionDao dao;

  public InventoryActions(GameContext inputContext) {
    this.context = inputContext;
    this.dao = new InventoryActionDao(inputContext.database());
  }

  public void handle(Session clientSession, Packet packet) {
    if (packet.opcode() == 58586) {
      this.sort(clientSession, packet);
    } else {
      if (packet.opcode() != 51357) {
        throw new IllegalArgumentException("Unexpected inventory action");
      }

      this.remove(clientSession, packet);
    }
  }

  private void sort(Session clientSession, Packet packet) {
    int number = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : 0;

    byte[] payload;
    try {
      InventoryActionCodec.Sort currentSort = InventoryActionCodec.readSort(packet.body());
      if (!WearSync.selected(this.context, clientSession)) {
        throw new IllegalArgumentException("No selected owned role");
      }
      if (clientSession.combatPlayerHp() == 0.0) {
        throw new IllegalArgumentException("Dead character cannot sort inventory");
      }

      this.dao.rearrange(
          (long) clientSession.characterId(), currentSort.tab(), currentSort.swaps());
      payload = InventoryActionCodec.sortResult(currentSort.tab(), currentSort.swaps(), 0);
      log.info(
          "[inventory-sort] char={} tab={} swaps={} shuffle={} committed",
          new Object[] {
            clientSession.characterId(),
            currentSort.tab(),
            currentSort.swaps().size(),
            currentSort.shuffle()
          });
    } catch (RuntimeException runtimeException) {
      payload = InventoryActionCodec.sortResult(number, List.of(), 1);
      log.warn(
          "[inventory-sort] char={} tab={} rejected: {}",
          new Object[] {clientSession.characterId(), number, runtimeException.getMessage()});
    }

    this.context.sendPacket(clientSession, new Packet(17233, payload));
  }

  private void remove(Session clientSession, Packet packet) {
    byte flag;
    try {
      InventoryActionCodec.Remove currentRemove = InventoryActionCodec.readRemove(packet.body());
      if (!WearSync.selected(this.context, clientSession)) {
        throw new IllegalArgumentException("No selected owned role");
      }

      if (clientSession.combatPlayerHp() == 0.0) {
        flag = 2;
      } else {
        InventoryActionDao.Removal removal =
            this.dao.remove(
                (long) clientSession.characterId(),
                currentRemove.tab(),
                currentRemove.slot(),
                currentRemove.count());
        if (removal.ok()) {
          this.context.sendPacket(
              clientSession,
              new Packet(
                  60812,
                  InventoryActionCodec.removedItem(
                      removal.before(), removal.remaining(), currentRemove.count())));
          log.info(
              "[inventory-remove] char={} tab={} slot={} row={} removed={} remaining={} committed",
              new Object[] {
                clientSession.characterId(),
                removal.before().tab(),
                currentRemove.slot(),
                removal.before().id(),
                currentRemove.count(),
                removal.remaining()
              });
          return;
        }

        String code = removal.code();

        flag =
            switch (code) {
              case "INVALID_TAB" -> 10;
              case "CANNOT_DISCARD" -> 8;
              default -> 4;
            };
        log.info(
            "[inventory-remove] char={} tab={} slot={} rejected={} result={}",
            new Object[] {
              clientSession.characterId(),
              currentRemove.tab(),
              currentRemove.slot(),
              removal.code(),
              Integer.valueOf(flag)
            });
      }
    } catch (RuntimeException runtimeException) {
      flag = 4;
      log.warn(
          "[inventory-remove] char={} rejected: {}",
          clientSession.characterId(),
          runtimeException.getMessage());
    }

    this.context.sendPacket(
        clientSession, new Packet(64462, InventoryActionCodec.removeResult(flag)));
  }
}
