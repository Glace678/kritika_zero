// 【模块职责】派发装备操作并呈现实际装备和背包变化。
// 【上游入口与下游输出】GameHandler 使用 EquipmentActions 的原生请求入口。
// 【线程模型与不变量】按当前角色查装备，不用显示槽代替归属；回执跟随结果。
// 【安全修改指南（供人类与轻量 AI 阅读）】改穿脱接口覆盖非法槽、切角和已装备实例。

package org.jfzr.feature;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EquipmentActions {
  private static final Logger log = LoggerFactory.getLogger(EquipmentActions.class);
  private final GameContext ctx;
  private final EquipmentActionDao dao;

  public EquipmentActions(GameContext inputCtx) {
    this.ctx = inputCtx;
    this.dao = new EquipmentActionDao(inputCtx.database());
  }

  private void publishEquipmentChange(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      EquipmentActionDao.Change currentChange,
      boolean enabled) {
    EquipmentSnapshot equipmentSnapshot = this.ctx.equipment().snapshot(currentCharacter.id());
    clientSession.equipmentSnapshot(equipmentSnapshot);
    byte[] bagItem =
        currentChange.bagItem() == null
            ? BackpackSender.buildEmpty(currentChange.tab(), currentChange.bagSlot())
            : BackpackSender.buildDefinition(
                currentChange.bagItem(), currentChange.bagItem().count());
    this.ctx.sendPacket(clientSession, new Packet(60812, bagItem));
    this.ctx.sendPacket(
        clientSession,
        EquipmentSync.delta(
            equipmentSnapshot,
            currentCharacter.name(),
            clientSession.playerSerial(),
            currentChange.slot(),
            enabled));
    clientSession.equipmentPublishedRevision(equipmentSnapshot.revision());
    log.info(
        "[equipment-use] char={} equip={} slot={} inventorySlot={} instance={} committed",
        new Object[] {
          currentCharacter.id(),
          enabled,
          currentChange.slot(),
          currentChange.bagSlot(),
          currentChange.equippedInstance()
        });
  }

  private void publishAppearanceChange(Session clientSession, Phase3Gear.Change result) {
    byte[] bag =
        result.oldItem() == null
            ? BackpackSender.buildEmpty(result.tab(), result.bagSlot())
            : BackpackSender.buildDefinition(result.oldItem(), 1);
    ctx.sendPacket(clientSession, new Packet(60812, bag));
    WearSync.publish(ctx, clientSession);
  }

  public boolean onPacket(Session clientSession, Packet packet) {
    if (packet.opcode() == 0xB566) {
      DyePointService.apply(ctx, clientSession, packet);
      return true;
    }
    if (packet.opcode() != 50234 && packet.opcode() != 43566) {
      return false;
    }
    boolean enabled = packet.opcode() == 50234;
    CharacterDao.Character currentCharacter =
        this.ctx.characters().findById((long) clientSession.characterId());
    if (currentCharacter == null) {
      this.reply(clientSession, enabled, enabled ? 7 : 2);
      return true;
    }
    boolean committed = false;
    try {
      EquipmentActionCodec.Request request = EquipmentActionCodec.read(packet.body());
      if (clientSession.combatPlayerHp() == 0.0) {
        this.reply(clientSession, enabled, 3);
        return true;
      }

      if (Phase3Gear.supports(request.equipTab())) {
        var result = changeAppearance(clientSession, currentCharacter, request, enabled);
        committed = true;
        publishAppearanceChange(clientSession, result);
      } else {
        EquipmentActionDao.Change currentChange =
            this.dao.change(currentCharacter.id(), request, enabled);
        committed = true;
        publishEquipmentChange(clientSession, currentCharacter, currentChange, enabled);
      }
    } catch (RuntimeException ex) {
      if (!committed) {
        log.warn("[equipment-use] rejected for selected character: {}", ex.getMessage());
        this.reply(clientSession, enabled, enabled ? 7 : 2);
        return true;
      }
      refreshCommittedEquipment(clientSession, ex);
    }
    this.reply(clientSession, enabled, 0);
    return true;
  }

  private Phase3Gear.Change changeAppearance(Session session, CharacterDao.Character character,
      EquipmentActionCodec.Request request, boolean enabled) {
    if (!WearSync.selected(ctx, session)) {
      throw new IllegalArgumentException("No selected owned role");
    }
    return Phase3Gear.change(ctx.database(), character.id(), request, enabled);
  }

  private void refreshCommittedEquipment(Session session, RuntimeException failure) {
    log.warn("[equipment-use] change committed; refreshing the selected equipment snapshot", failure);
    try {
      WearSync.publish(ctx, session);
    } catch (RuntimeException unavailable) {
      log.warn("[equipment-use] snapshot deferred until selection", unavailable);
    }
  }

  private void reply(Session clientSession, boolean enabled, int replyIndex) {
    this.ctx.sendPacket(
        clientSession,
        new Packet(enabled ? '\ucd5f' : 17932, EquipmentActionCodec.result(replyIndex)));
  }
}
