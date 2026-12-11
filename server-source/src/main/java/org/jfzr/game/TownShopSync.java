package org.jfzr.game;

import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.*;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Ordinary local NPCs, normal gold offers only; special currencies/limited events fail closed. */
public final class TownShopSync {
  private static final Pattern RANGE=Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  static boolean in(String range,long n){if(range==null||range.isBlank())return true;var m=RANGE.matcher(range);return m.matches()&&n>=Long.parseLong(m.group(1))&&n<=Long.parseLong(m.group(2));}
  private record Result(long gold,List<FeatureDb.InventoryChange> additions,int tab,int slot){}
  /** Service entry for an already authenticated server owner and a server-resolved village vendor. */
  public static long sell(Database db,long owner,String vendor,int tab,int slot,int count)throws Exception{
    return trade(db,owner,0d,vendor,false,tab,slot,count).gold();
  }
  private static Result trade(Database db,long id,double tier,String vendor,boolean buy,int a,int b,int n) throws Exception{
    if(n<1||n>1000)throw new IllegalArgumentException("Unsupported trade quantity");
    try(var c=db.open();var tx=c.createStatement()){
      tx.execute("BEGIN IMMEDIATE");
      try {
        long wallet;int level;String cl;
        try(var q=c.prepareStatement("SELECT ch.gold,ch.level,ci.Id FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1")){
          q.setLong(1,id);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("missing role");wallet=r.getLong(1);level=r.getInt(2);cl=r.getString(3);}
        }
        int shop;
        try(var q=c.prepareStatement("SELECT f.Shop_row_id FROM FixedNpcInfo f JOIN ShopInfo i ON i.row_id=f.Shop_row_id WHERE f.Id=? AND f.Shop_table='ShopInfo' AND i.IsCanonical=1 ORDER BY f.row_id LIMIT 1")){
          q.setString(1,vendor);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("No shop in this town");shop=r.getInt(1);}
        }
        List<FeatureDb.InventoryChange> add=List.of();
        if(buy){
          String filter="";for(String col:List.of("FriendPoint","GuildCoin","ImprintingCoin","WarPoint","MemberSiegeCoin","DestinyPoint","MentorPoint","MenteePoint","Mileage"))
            filter+=" AND COALESCE(CAST(si.Price_"+col+" AS INTEGER),0)=0";
          try(var q=c.prepareStatement("SELECT si.OutputItemId,CAST(si.Price_Gold AS INTEGER),COALESCE(NULLIF(CAST(si.OutputItemStackCount AS INTEGER),0),1),si.RequiredLevelRange,si.RequiredTierAttackPowerRange,si.VisibleClassType FROM SellItem si WHERE si.RowKind='GOODS' AND si.Shop_row_id=? AND CAST(si.Id AS INTEGER)=? AND CAST(si.Price_Gold AS INTEGER)>0 AND COALESCE(si.RegisterTime,'')='' AND COALESCE(si.UnRegisterTime,'')='' AND COALESCE(si.RequiredGuildLevelRange,'')='' AND COALESCE(CAST(si.RequiredKirenosLevel AS INTEGER),0)=0 AND NOT EXISTS(SELECT 1 FROM SellItem l WHERE l.RowKind='LIMIT' AND l.SellItemRef_row_id=si.row_id)"+filter+" ORDER BY si.row_id LIMIT 1")){
            q.setInt(1,shop);q.setInt(2,a);try(var r=q.executeQuery()){
              if(!r.next()||!in(r.getString(4),level)||!in(r.getString(5),(long)tier)
                ||r.getString(6)!=null&&!r.getString(6).isBlank()&&!Arrays.asList(r.getString(6).split("\\|")).contains(cl))throw new IllegalArgumentException("Offer not eligible");
              long cost=Math.multiplyExact(r.getLong(2),n);if(wallet<cost)throw new IllegalArgumentException("Not enough gold");
              String item=r.getString(1);int count=Math.multiplyExact(n,r.getInt(3));if(count<1||count>10000)throw new IllegalArgumentException("Invalid stack size");
              add=RewardInventory.give(c,id,item,count);wallet-=cost;
            }
          }
        }else{
          try(var q=c.prepareStatement("SELECT v.id,v.stack_count,i.SellPrice,i.PriceCategory,i.Grade,CAST(i.ItemLevel AS INTEGER),i.CanSellTotheShop FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0")){
            q.setLong(1,id);q.setInt(2,a);q.setInt(3,b);try(var r=q.executeQuery()){
              if(!r.next()||r.getInt(2)<n||Set.of("false","no","0").contains(String.valueOf(r.getString(7)).toLowerCase(Locale.ROOT)))throw new IllegalArgumentException("Item cannot be sold");
              long price=r.getLong(3);if(r.wasNull()||price<0){if(!db.solo().enabled())throw new IllegalArgumentException("No supported canonical selling price");
                price=org.jfzr.balance.SoloEconomy.sell(r.getInt(6),r.getString(5),r.getString(4));}
              if(price<=0)throw new IllegalArgumentException("Unsellable item");
              long instance=r.getLong(1);int count=r.getInt(2);
              if(org.jfzr.feature.p5.P5FeatureService.isItemLocked(c,id,instance))throw new IllegalArgumentException("Locked item cannot be sold");
              wallet=Math.addExact(wallet,Math.multiplyExact(price,n));if(wallet>Integer.MAX_VALUE)throw new IllegalArgumentException("Native gold bound");
              long sale=org.jfzr.economy.BuyBackService.remember(c,id,vendor,instance,n,price);
              if(db.solo().enabled())org.jfzr.economy.RebuyWire.capture(c,sale,id,instance,n);
              if(count==n){
                try(var clean=c.prepareStatement("DELETE FROM equipment_instance_status WHERE instance_id=?")){
                  clean.setLong(1,instance);clean.executeUpdate();
                }
                try(var clean=c.prepareStatement("DELETE FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?")){
                  clean.setLong(1,instance);clean.setLong(2,id);clean.executeUpdate();
                }
              }
              try(var w=c.prepareStatement(count==n?"DELETE FROM character_inventory WHERE id=? AND character_id=? AND equipped=0":"UPDATE character_inventory SET stack_count=stack_count-"+n+" WHERE id=? AND character_id=? AND equipped=0")){
                w.setLong(1,instance);w.setLong(2,id);if(w.executeUpdate()!=1)throw new IllegalStateException("Inventory changed");
              }
            }
          }
        }
        try(var q=c.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")){q.setLong(1,wallet);q.setLong(2,id);if(q.executeUpdate()!=1)throw new IllegalStateException("Lost shop owner");}
        tx.execute("COMMIT");return new Result(wallet,add,a,b);
      }catch(Exception|Error e){try{tx.execute("ROLLBACK");}catch(SQLException rollback){e.addSuppressed(rollback);}throw e;}
    }
  }
  public static boolean handle(GameContext ctx,Session s,Packet p){
    boolean buy=p.opcode()==0x2878;if(!buy&&p.opcode()!=0xBE87)return false;
    if(!s.villageEntry()||s.characterId()<=0||s.combatPlayerHp()==0)return true;
    int len=buy?12:16;byte[] b=p.body();if(b.length!=len&&b.length!=len+3)return true;
    var r=new PacketReader(b);String vendor=s.visibleNpc((int)r.u32());if(vendor==null)return true;
    int x=buy?r.u16():(int)r.u32(), y=buy?0:(int)r.u32(), n=buy?r.u16():(int)r.u32();
    if(buy&&r.u32()!=0)return true;
    try{
      Result result=trade(ctx.database(),s.characterId(),s.actorStatusValues().getOrDefault("TierAttackPower",0.0),vendor,buy,x,y,n);
      for(var item:result.additions())ctx.sendPacket(s,new Packet(60812,BackpackSender.buildAcquired(item)));
      if(!buy){
        var found=new FeatureDb(ctx.database()).inventory(s.characterId()).stream().filter(row->row.tab()==x&&row.slot()==y).findFirst().orElse(null);
        ctx.sendPacket(s,new Packet(60812,found==null?BackpackSender.buildEmpty(x,y):BackpackSender.buildDefinition(found,found.count())));
      }
      if(!buy&&ctx.database().solo().enabled())org.jfzr.economy.RebuyWire.publish(ctx,s,vendor);
      GoldSender.send(ctx,s,result.gold());ctx.sendPacket(s,new Packet(buy?0x40DF:0x8A17,EquipmentActionCodec.result(0)));
    }catch(IllegalArgumentException|RewardInventory.Full e){
      ctx.sendPacket(s,new Packet(3695,RoleListBuilder.wstr("该物品当前不可交易，或金币、背包空间不足。")));
    }catch(Exception e){throw new IllegalStateException("NPC trade transaction failed",e);}
    return true;
  }
  private TownShopSync(){}
}
