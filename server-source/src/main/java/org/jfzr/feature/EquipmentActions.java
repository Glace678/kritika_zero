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

  public EquipmentActions(GameContext var1) {
    this.ctx = var1;
    this.dao = new EquipmentActionDao(var1.database());
  }

  public boolean onPacket(Session var1, Packet var2) {
    if(var2.opcode()==0xB566){DyePointService.apply(ctx,var1,var2);return true;}
    if (var2.opcode() != 50234 && var2.opcode() != 43566) {
      return false;
    } else {
      boolean var3 = var2.opcode() == 50234;
      CharacterDao.Character var4 = this.ctx.characters().findById((long)var1.characterId());
      if (var4 == null) {
        this.reply(var1, var3, var3 ? 7 : 2);
        return true;
      } else {
        boolean committed = false;
        try {
          EquipmentActionCodec.Request var5 = EquipmentActionCodec.read(var2.body());
          if (var1.combatPlayerHp() == 0.0) {
            this.reply(var1, var3, 3);
            return true;
          }

          if(Phase3Gear.supports(var5.equipTab())){
            if(!WearSync.selected(ctx,var1))throw new IllegalArgumentException("No selected owned role");
            var result=Phase3Gear.change(ctx.database(),var4.id(),var5,var3);
            committed = true;
            byte[] bag=result.oldItem()==null?BackpackSender.buildEmpty(result.tab(),result.bagSlot()):BackpackSender.buildDefinition(result.oldItem(),1);
            ctx.sendPacket(var1,new Packet(60812,bag)); WearSync.publish(ctx,var1);
          } else {
          EquipmentActionDao.Change var6 = this.dao.change(var4.id(), var5, var3);
          committed = true;
          EquipmentSnapshot var7 = this.ctx.equipment().snapshot(var4.id());
          var1.equipmentSnapshot(var7);
          byte[] var8 = var6.bagItem() == null
            ? BackpackSender.buildEmpty(var6.tab(), var6.bagSlot())
            : BackpackSender.buildDefinition(var6.bagItem(), var6.bagItem().count());
          this.ctx.sendPacket(var1, new Packet(60812, var8));
          this.ctx.sendPacket(var1, EquipmentSync.delta(var7, var4.name(), var1.playerSerial(), var6.slot(), var3));
          var1.equipmentPublishedRevision(var7.revision());
          log.info(
            "[equipment-use] char={} equip={} slot={} inventorySlot={} instance={} committed",
            new Object[]{var4.id(), var3, var6.slot(), var6.bagSlot(), var6.equippedInstance()}
          );
          }
        } catch (RuntimeException ex) {
          if (!committed) {
            log.warn("[equipment-use] rejected for selected character: {}", ex.getMessage());
            this.reply(var1, var3, var3 ? 7 : 2);
            return true;
          }
          log.warn("[equipment-use] change committed; refreshing the selected equipment snapshot", ex);
          try { WearSync.publish(ctx, var1); }
          catch (RuntimeException unavailable) { log.warn("[equipment-use] snapshot deferred until selection", unavailable); }
        }
        this.reply(var1, var3, 0);
        return true;
      }
    }
  }

  private void reply(Session var1, boolean var2, int var3) {
    this.ctx.sendPacket(var1, new Packet(var2 ? '\ucd5f' : 17932, EquipmentActionCodec.result(var3)));
  }
}
