package org.jfzr.balance;

import java.sql.*;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;

/** Solo normal weapon/armor only; no destruction, hidden level loss, or cash catalysts.
 * A complete operation is one SQLite transaction; item identity and ownership are re-read after the write lock. */
public final class EnhanceService {
  public static final String MATERIAL="Event_Bind_EnhanceStone";
  public record Attempt(long item,int level,int losses,boolean improved,int fee,long gold,int materialTab,int materialSlot,String wornSlot) {}
  private final Database db;private final RandomGenerator random;
  public EnhanceService(Database db, RandomGenerator random){this.db=db;this.random=random;}
  public Attempt apply(long id,int tab,int slot,int stoneSlot,String stoneId)throws SQLException {
    return apply(id,tab,slot,stoneSlot,stoneId,false);
  }
  /** A worn and a bag item can have the same numeric slot. The caller must explicitly resolve a proven source namespace. */
  public Attempt applyWorn(long id,int equipTab,int slot,int stoneSlot,String stoneId)throws SQLException {
    return apply(id,equipTab,slot,stoneSlot,stoneId,true);
  }
  private Attempt apply(long id,int tab,int slot,int stoneSlot,String stoneId,boolean worn)throws SQLException {
    if(!db.solo().enabled()||id<1||tab<0||slot<0||stoneSlot<0||!MATERIAL.equals(stoneId))throw new IllegalArgumentException("Unsupported local enhancement selection");
    try(var c=db.open();var tx=c.createStatement()){
      tx.execute("BEGIN IMMEDIATE");
      try{
        long item,gold,stone;int lv,e,qty,stoneTab,misses=0;
        String wornSlot=null;
        String target=worn
            ? " JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1 AND m.equip_tab='BASIC' WHERE v.character_id=? AND m.tab_index=? AND m.slot_index=? AND v.equipped=1"
            : " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0";
        String projection="SELECT v.id,v.enhance_level,CAST(i.ItemLevel AS INTEGER),i.EquipInfo_EquipPart,i.EnhanceInfo_Enable,ch.gold,"+(worn?"m.slot":"NULL");
        try(var q=c.prepareStatement(projection+" FROM character_inventory v JOIN game_character ch ON ch.id=v.character_id JOIN ItemInfo i ON i.row_id=v.item_row_id"+target+" AND v.stack_count=1")){
          q.setLong(1,id);q.setInt(2,tab);q.setInt(3,slot);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("No eligible equipment");
            item=r.getLong(1);e=r.getInt(2);lv=r.getInt(3);String part=r.getString(4),flag=r.getString(5);gold=r.getLong(6);wornSlot=r.getString(7);if(r.next())throw new IllegalArgumentException("Ambiguous equipment location");
            if(part==null||!Set.of("MAIN_WEAPON","SUB_WEAPON","HEAD","UPPER","LOWER","HAND","FOOT","SHOULDER","BELT","EAR","NECK","FINGER","RING","BRACELET").contains(part)||"false".equalsIgnoreCase(flag)||"0".equals(flag)||e<0||e>=20)throw new IllegalArgumentException("Unsupported part or at cap");
          }
        }
        try(var q=c.prepareStatement("SELECT id,stack_count,tab FROM character_inventory WHERE character_id=? AND item_id=? AND slot_index=? AND equipped=0")){
          q.setLong(1,id);q.setString(2,MATERIAL);q.setInt(3,stoneSlot);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("No earned material");
            stone=r.getLong(1);qty=r.getInt(2);stoneTab=r.getInt(3);if(r.next()||stone==item||qty<1)throw new IllegalArgumentException("Invalid material");}
        }
        try(var q=c.prepareStatement("SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?")){q.setLong(1,item);q.setLong(2,id);try(var r=q.executeQuery()){if(r.next())misses=r.getInt(1);}}
        int fee=SoloEconomy.enhanceFee(lv,e);if(gold<fee)throw new IllegalArgumentException("Insufficient gold");
        boolean ok=random.nextInt(10000)<SoloEconomy.enhanceChance(e,misses);
        int next=ok?e+1:e, blessing=ok?0:Math.min(10,misses+1);
        try(var q=c.prepareStatement("UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")){q.setInt(1,fee);q.setLong(2,id);q.setInt(3,fee);if(q.executeUpdate()!=1)throw new IllegalStateException("Gold changed");}
        try(var q=c.prepareStatement(qty==1?"DELETE FROM character_inventory WHERE id=? AND character_id=?":"UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=?")){q.setLong(1,stone);q.setLong(2,id);if(q.executeUpdate()!=1)throw new IllegalStateException("Material changed");}
        try(var q=c.prepareStatement("UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=? AND enhance_level=?")){q.setInt(1,next);q.setLong(2,item);q.setLong(3,id);q.setInt(4,e);if(q.executeUpdate()!=1)throw new IllegalStateException("Equipment changed");}
        try(var q=c.prepareStatement("INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id")){q.setLong(1,item);q.setLong(2,id);q.setInt(3,blessing);q.executeUpdate();}
        tx.execute("COMMIT");return new Attempt(item,next,blessing,ok,fee,gold-fee,stoneTab,stoneSlot,wornSlot);
      }catch(Exception ex){tx.execute("ROLLBACK");throw ex;}
    }
  }
}
