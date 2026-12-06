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
      if(r.u16()!=OpcodeHash.hash16("RuneIndexes")||r.u16()!=14652||r.u32()!=0)return true; // supported path uses no paid rune
      stone=(int)r.u32();r.u32();r.u32();if(r.u8()!=0)return true;
      material=QuestCodec.readString(r);if(r.u8()!=0 || r.remaining()!=0&&r.remaining()!=3)return true;
    }catch(IndexOutOfBoundsException|IllegalArgumentException ex){return true;}
    try {
      var a=new EnhanceService(ctx.database(),ThreadLocalRandom.current()).apply(s.characterId(),tab,slot,stone,material);
      var inv=new FeatureDb(ctx.database()).inventory(s.characterId());
      var equip=inv.stream().filter(row->row.id()==a.item()).findFirst().orElseThrow();
      ctx.sendPacket(s,new Packet(60812,BackpackSender.buildDefinition(equip,equip.count())));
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
  private EnhanceSync(){}
}
