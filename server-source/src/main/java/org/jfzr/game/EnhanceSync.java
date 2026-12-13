package org.jfzr.game;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.balance.EnhanceService;
import org.jfzr.feature.*;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

public final class EnhanceSync {
  public static boolean handle(GameContext ctx,Session s,Packet p){
    if(p.opcode()!=0xE61E)return false;
    if(!ctx.database().solo().enabled()||!s.villageEntry()||s.characterId()<=0||s.combatPlayerHp()==0)return true;
    byte[] b=p.body();if(b.length<34||b.length>260)return true;
    int tab,slot,stone;String material;
    try{
      var r=new PacketReader(b);tab=(int)r.u32();slot=(int)r.u32();
      int runeTag=r.u16(), runeKind=r.u16();
      // JFZR.exe (0x0143c590) serializes RuneIndexes as std::map<uint32,int32> (associative_array=52878);
      // accept 14652 (array) only for backward compatibility with older unit fixtures.
      if(runeTag!=OpcodeHash.hash16("RuneIndexes")||(runeKind!=52878&&runeKind!=14652)||r.u32()!=0)return true; // supported path uses no paid rune
      stone=(int)r.u32();r.u32();r.u32();if(r.u8()!=0)return true;
      material=QuestCodec.readString(r);if(r.u8()!=0 || r.remaining()!=0&&r.remaining()!=3)return true;
    }catch(IndexOutOfBoundsException|IllegalArgumentException ex){return true;}
    try {
      var a=new EnhanceService(ctx.database(),ThreadLocalRandom.current()).apply(s.characterId(),tab,slot,stone,material);
      var inv=new FeatureDb(ctx.database()).inventory(s.characterId());
      publishTarget(ctx,s,a,inv);
      var mat=inv.stream().filter(row->row.tab()==a.materialTab()&&row.slot()==a.materialSlot()&&!row.equipped()).findFirst().orElse(null);
      ctx.sendPacket(s,new Packet(60812,mat==null?BackpackSender.buildEmpty(a.materialTab(),a.materialSlot()):BackpackSender.buildDefinition(mat,mat.count())));
      GoldSender.send(ctx,s,a.gold());
      // Dated client enum registration: SUCCESS=0, FAILED=1, DESTROYED=2. Never send DESTROYED.
      var w=new PacketWriter().u32(a.improved()?0:1).fieldTag("RewardItems").u16(14652).u32(0).fieldTag("BlockExpiration").u16(30425).u64(0).u32(a.losses()).u32(a.level());
      ctx.sendPacket(s,new Packet(0x18AE,w.toByteArray()));
      if(!a.improved())ctx.sendPacket(s,new Packet(3695,RoleListBuilder.wstr("强化未升级，装备和原等级保留。祝福次数："+a.losses())));
    }catch(IllegalArgumentException ex){ctx.sendPacket(s,new Packet(3695,RoleListBuilder.wstr("强化条件不满足，请检查装备、金币和强化石。")));}
    catch(SQLException e){throw new IllegalStateException("Local enhancement transaction failed",e);}
    return true;
  }
  // Only the caller owning the authenticated session can publish this committed mutation.
  public static void publishTarget(GameContext ctx,Session s,EnhanceService.Attempt a,java.util.List<FeatureDb.InvRow> bag){
    if(a.wornSlot()==null){
      var row=bag.stream().filter(i->i.id()==a.item()&&!i.equipped()).findFirst().orElseThrow();
      ctx.sendPacket(s,new Packet(60812,BackpackSender.buildDefinition(row,row.count())));
      return;
    }
    var snap=ctx.equipment().snapshot(s.characterId());var entry=snap.item(a.wornSlot());
    if(entry==null||entry.inventoryId()!=a.item())throw new IllegalStateException("Equipped item changed before publication");
    var role=ctx.characters().findById(s.characterId());
    if(role==null)throw new IllegalStateException("Unknown equipment owner");
    s.equipmentSnapshot(snap);
    // The ordinary SetEquipmentSlots publication also recalculates player status and town combat power.
    ctx.sendPacket(s,EquipmentSync.delta(snap,role.name(),s.playerSerial(),a.wornSlot(),true));
    s.equipmentPublishedRevision(snap.revision());
  }
  private EnhanceSync(){}
}
