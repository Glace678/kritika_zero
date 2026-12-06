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

  public InventoryActions(GameContext var1) {
    this.context = var1;
    this.dao = new InventoryActionDao(var1.database());
  }

  public void handle(Session var1, Packet var2) {
    if (var2.opcode() == 58586) {
      this.sort(var1, var2);
    } else {
      if (var2.opcode() != 51357) {
        throw new IllegalArgumentException("Unexpected inventory action");
      }

      this.remove(var1, var2);
    }
  }

  private void sort(Session var1, Packet var2) {
    int var3 = var2.bodyLength() >= 4 ? (int)new PacketReader(var2.body()).u32() : 0;

    byte[] var4;
    try {
      InventoryActionCodec.Sort var5 = InventoryActionCodec.readSort(var2.body());
      if (var1.characterId() <= 0) {
        throw new IllegalArgumentException("No selected character");
      }

      this.dao.rearrange((long)var1.characterId(), var5.tab(), var5.swaps());
      var4 = InventoryActionCodec.sortResult(var5.tab(), var5.swaps(), 0);
      log.info(
        "[inventory-sort] char={} tab={} swaps={} shuffle={} committed", new Object[]{var1.characterId(), var5.tab(), var5.swaps().size(), var5.shuffle()}
      );
    } catch (RuntimeException var6) {
      var4 = InventoryActionCodec.sortResult(var3, List.of(), 1);
      log.warn("[inventory-sort] char={} tab={} rejected: {}", new Object[]{var1.characterId(), var3, var6.getMessage()});
    }

    this.context.sendPacket(var1, new Packet(17233, var4));
  }

  private void remove(Session var1, Packet var2) {
    byte var3;
    try {
      InventoryActionCodec.Remove var4 = InventoryActionCodec.readRemove(var2.body());
      if (var1.characterId() <= 0) {
        throw new IllegalArgumentException("No selected character");
      }

      if (var1.combatPlayerHp() == 0.0) {
        var3 = 2;
      } else {
        InventoryActionDao.Removal var5 = this.dao.remove((long)var1.characterId(), var4.tab(), var4.slot(), var4.count());
        if (var5.ok()) {
          this.context.sendPacket(var1, new Packet(60812, InventoryActionCodec.removedItem(var5.before(), var5.remaining(), var4.count())));
          log.info(
            "[inventory-remove] char={} tab={} slot={} row={} removed={} remaining={} committed",
            new Object[]{var1.characterId(), var5.before().tab(), var4.slot(), var5.before().id(), var4.count(), var5.remaining()}
          );
          return;
        }

        String var6 = var5.code();

        var3 = switch (var6) {
          case "INVALID_TAB" -> 10;
          case "CANNOT_DISCARD" -> 8;
          default -> 4;
        };
        log.info(
          "[inventory-remove] char={} tab={} slot={} rejected={} result={}",
          new Object[]{var1.characterId(), var4.tab(), var4.slot(), var5.code(), Integer.valueOf(var3)}
        );
      }
    } catch (RuntimeException var8) {
      var3 = 4;
      log.warn("[inventory-remove] char={} rejected: {}", var1.characterId(), var8.getMessage());
    }

    this.context.sendPacket(var1, new Packet(64462, InventoryActionCodec.removeResult(var3)));
  }
}
