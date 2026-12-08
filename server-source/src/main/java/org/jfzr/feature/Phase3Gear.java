package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.util.SlotKey;

/** Separate native wear tabs: do not alias avatar HEAD with the BASIC helmet or the pet bag. */
public final class Phase3Gear {
  private Phase3Gear() {}
  // Per-tab slot initializer from the pinned client: not the global EquipPart enum.
  private static final List<String> AVATAR=List.of("FACE","HEAD","UPPERACC","HAND","UPPER","BACK","FOOT","LOWER","LOWERACC","EVENT","EVENT","EVENT","EVENT","EVENT_WEAPON","FOOTPRINT");
  private static final Pattern LEVEL=Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  public static boolean supports(String tab){return "AVATAR".equals(tab)||"AVATAR_LOOK".equals(tab)||"PET".equals(tab);}
  public static int tab(String name){return switch(name){case "AVATAR"->1;case "AVATAR_LOOK"->2;case "PET"->3;default->throw new IllegalArgumentException("Unknown wear tab");};}
  static String part(int tab,int slot){
    if((tab==1||tab==2) && slot>=0 && slot<AVATAR.size())return AVATAR.get(slot);
    if(tab==3 && slot==0)return "PET"; // only the proven primary active pet slot
    throw new IllegalArgumentException("Unsupported wear slot");
  }
  static void schema(Connection c)throws SQLException{
    try(Statement s=c.createStatement()){
      s.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,tab INTEGER NOT NULL,slot INTEGER NOT NULL,instance INTEGER NOT NULL UNIQUE REFERENCES character_inventory(id) ON DELETE CASCADE,visible INTEGER NOT NULL DEFAULT 1 CHECK(visible IN(0,1)),PRIMARY KEY(character_id,tab,slot))");
      s.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),color INTEGER NOT NULL,PRIMARY KEY(instance,channel))");
    }
  }
  static void revisions(Connection c)throws SQLException {
    try(var s=c.createStatement()){
      s.execute("CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,revision INTEGER NOT NULL)");
      // All SQL identifiers are constants; also covers durable updates from other tracks.
      for(String table:List.of("p3_worn","character_skill","character_quest_permanent_stat","guild_member","character_equipment")) {
        for(String op:List.of("INSERT","UPDATE","DELETE")){
          String ref=op.equals("DELETE")?"OLD":"NEW";
          s.execute("CREATE TRIGGER IF NOT EXISTS p3_rev_"+table+"_"+op+" AFTER "+op+" ON "+table+" BEGIN INSERT INTO p3_status_revision SELECT "+ref+".character_id,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="+ref+".character_id) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
        }
      }
      for(String op:List.of("INSERT","UPDATE","DELETE")){
        String ref=op.equals("DELETE")?"OLD":"NEW";
        String worn=op.equals("UPDATE")?"OLD.equipped=1 OR NEW.equipped=1":ref+".equipped=1";
        s.execute("CREATE TRIGGER IF NOT EXISTS p3_rev_inv_"+op+" AFTER "+op+" ON character_inventory WHEN "+worn+" BEGIN INSERT INTO p3_status_revision SELECT "+ref+".character_id,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="+ref+".character_id) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
        s.execute("CREATE TRIGGER IF NOT EXISTS p3_rev_inst_"+op+" AFTER "+op+" ON equipment_instance_status BEGIN INSERT INTO p3_status_revision SELECT character_id,1 FROM character_inventory WHERE id="+ref+".instance_id AND equipped=1 ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
      }
      s.execute("CREATE TRIGGER IF NOT EXISTS p3_rev_guild_level AFTER UPDATE OF level ON game_guild WHEN OLD.level<>NEW.level BEGIN INSERT INTO p3_status_revision SELECT character_id,1 FROM guild_member WHERE guild_id=NEW.id ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
    }
  }
  public record Revision(long sequence,int vipPoints,String expiry,boolean active){}
  public static Revision revision(Database d,long cid)throws SQLException{
    try(var c=d.open();var q=c.prepareStatement("SELECT coalesce(r.revision,0),coalesce(v.vip_point,0),v.membership_expire FROM game_character ch LEFT JOIN p3_status_revision r ON r.character_id=ch.id LEFT JOIN account_vip v ON v.account_id=ch.account_id WHERE ch.id=?")){
      q.setLong(1,cid);try(var rs=q.executeQuery()){if(!rs.next())return null;var expiry=rs.getString(3);var ts=FeaturePackets.parseExpire(expiry);return new Revision(rs.getLong(1),rs.getInt(2),expiry,ts!=null&&ts.isAfter(java.time.LocalDateTime.now()));}
    }
  }
  public record Worn(int tab,int slot,long instance,long row,String id,String grade,float durability,long serial,int enhance,boolean visible,String pet,String set,String keys,String values) {}
  public static List<Worn> worn(Database db,long cid){
    try(Connection c=db.open()){return worn(c,cid);}catch(SQLException e){throw new IllegalStateException("Read wear state",e);}
  }
  private static List<Worn> worn(Connection c,long cid)throws SQLException{
    var a=new ArrayList<Worn>();
    try(var q=c.prepareStatement("SELECT f.tab,f.slot,v.id,i.row_id,i.Id,v.grade,v.durability,v.item_serial,v.item_serial_hi,v.enhance_level,coalesce(p.visible,f.visible),coalesce(i.EquipInfo_PetInfoId,''),coalesce(i.EquipInfo_EquipmentSetInfoId,''),i.EquipInfo_Status_key,i.EquipInfo_Status_value FROM p3_worn f JOIN character_inventory v ON v.id=f.instance AND v.character_id=f.character_id AND v.equipped=1 JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id LEFT JOIN p4_avatar_visibility p ON p.character_id=f.character_id AND p.tab=f.tab AND p.slot=f.slot WHERE f.character_id=? ORDER BY f.tab,f.slot")){
      q.setLong(1,cid);try(var r=q.executeQuery()){while(r.next())a.add(new Worn(r.getInt(1),r.getInt(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6),r.getFloat(7),(r.getLong(8)&0xffffffffL)|(r.getLong(9)<<32),r.getInt(10),r.getInt(11)!=0,r.getString(12),r.getString(13),r.getString(14),r.getString(15)));}
    }return List.copyOf(a);
  }
  public record Change(int tab,int bagSlot,FeatureDb.InvRow oldItem){}
  public static Change change(Database db,long cid,EquipmentActionCodec.Request req,boolean equip){
    int tab=tab(req.equipTab()),slot=req.equipSlot(); String part=part(tab,slot),bag=tab==3?"PET_TAB":"AVATAR_TAB";
    if(!bag.equals(req.inventoryTab()))throw new IllegalArgumentException("Bag tab mismatch");
    try(Connection c=db.open(); WriteTxn tx=new WriteTxn(c)){
      int bt;
      try(var q=c.prepareStatement("SELECT tab_value FROM inventory_tab_map WHERE code=? AND scope=?")){
        q.setString(1,bag);q.setString(2,tab==3?"PET":"AVATAR");try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("Absent inventory tab");bt=r.getInt(1);}
      }
      int bs=req.inventorySlot(); if(bs<0||bs>=InventoryCapacityDao.capacity(c,cid,bt))throw new IllegalArgumentException("Inventory capacity exceeded");
      FeatureDb.InvRow src=bag(c,cid,bt,bs);var old=worn(c,cid).stream().filter(x->x.tab()==tab && x.slot()==slot).findFirst().orElse(null);
      if(equip){
        if(src==null||src.count()!=1)throw new IllegalArgumentException("Missing single inventory instance");
        try(var q=c.prepareStatement("SELECT i.EquipInfo_EquipPart,i.EquipInfo_EquipCategory,i.EquipInfo_LimitLevel,i.StatusCondition_key,ch.level,cl.EquipCategories,i.EquipInfo_PetInfoId,i.InventoryTab FROM ItemInfo i JOIN game_character ch ON ch.id=? JOIN ClassInfo cl ON CAST(cl.ClassType AS INTEGER)=ch.class_id WHERE i.row_id=? AND i.Id=? ORDER BY cl.row_id LIMIT 1")){
          q.setLong(1,cid);q.setLong(2,src.itemRowId());q.setString(3,src.itemId());try(var r=q.executeQuery()){
            if(!r.next()||!part.equals(r.getString(1))||!bag.equals(r.getString(8)))throw new IllegalArgumentException("Equip part or bag mismatch");
            if(!Arrays.asList(Objects.toString(r.getString(6),"").split("\\|")).contains(r.getString(2)))throw new IllegalArgumentException("Class cannot equip this item");
            var lv=LEVEL.matcher(Objects.toString(r.getString(3),""));if(!lv.matches()||r.getInt(5)<Integer.parseInt(lv.group(1))||r.getInt(5)>Integer.parseInt(lv.group(2)))throw new IllegalArgumentException("Bad level");
            if(!Objects.toString(r.getString(4),"").isBlank() || (tab==3 && Objects.toString(r.getString(7),"").isBlank()))throw new IllegalArgumentException("Unverified item restrictions");
          }
        }
        try(var q=c.prepareStatement("UPDATE character_inventory SET equipped=1,slot_key=0,slot_index=-1 WHERE id=? AND character_id=? AND equipped=0 AND tab=? AND slot_index=? AND (coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))")){
          q.setLong(1,src.id());q.setLong(2,cid);q.setInt(3,bt);q.setInt(4,bs);if(q.executeUpdate()!=1)throw new IllegalArgumentException("Expired or changed item");
        }
      }else if(src!=null||old==null)throw new IllegalArgumentException("Unequip requires empty owned destination");
      if(old!=null){
        try(var q=c.prepareStatement("DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?")){q.setLong(1,cid);q.setInt(2,tab);q.setInt(3,slot);q.setLong(4,old.instance());if(q.executeUpdate()!=1)throw new SQLException("Worn item changed");}
        try(var q=c.prepareStatement("UPDATE character_inventory SET equipped=0,slot_index=?,slot_key=?,tab=? WHERE id=? AND character_id=? AND equipped=1")){
          q.setInt(1,bs);q.setInt(2,SlotKey.of(bs));q.setInt(3,bt);q.setLong(4,old.instance());q.setLong(5,cid);if(q.executeUpdate()!=1)throw new SQLException("Lost worn instance");
        }
      }
      if(equip)try(var q=c.prepareStatement("INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(?,?,?,?)")){q.setLong(1,cid);q.setInt(2,tab);q.setInt(3,slot);q.setLong(4,src.id());q.executeUpdate();}
      var answer=new Change(bt,bs,bag(c,cid,bt,bs));tx.commit();return answer;
    }catch(RuntimeException e){throw e;}catch(Exception e){throw new IllegalStateException("Wear transaction",e);}
  }
  private static FeatureDb.InvRow bag(Connection c,long who,int tab,int slot)throws SQLException{
    try(var q=c.prepareStatement("SELECT id,item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0")){
      q.setLong(1,who);q.setInt(2,tab);q.setInt(3,slot);try(var r=q.executeQuery()){if(!r.next())return null;var v=new FeatureDb.InvRow(r.getLong(1),slot,tab,r.getLong(2),r.getString(3),r.getInt(4),false,r.getString(5));if(r.next())throw new SQLException("Duplicate bag slot");return v;}
    }
  }
  public static void visibility(Database db,long cid,Map<Integer,Map<Integer,Boolean>> request) {
    if (cid <= 0 || request.isEmpty() || request.size() > 2) throw new IllegalArgumentException("Invalid wardrobe update");
    try (var c = db.open(); var tx = new WriteTxn(c);
         var save = c.prepareStatement("""
           INSERT INTO p4_avatar_visibility(character_id,tab,slot,visible)
           SELECT id,?,?,? FROM game_character WHERE id=? AND delete_at IS NULL
           ON CONFLICT(character_id,tab,slot) DO UPDATE SET visible=excluded.visible
           """);
         var wear = c.prepareStatement("UPDATE p3_worn SET visible=? WHERE character_id=? AND tab=? AND slot=?")) {
      for (var group : request.entrySet()) {
        int tab = group.getKey();
        if ((tab != 1 && tab != 2) || group.getValue().isEmpty() || group.getValue().size() > 15) {
          throw new IllegalArgumentException("Invalid avatar preference tab");
        }
        for (var entry : group.getValue().entrySet()) {
          int slot = entry.getKey();
          part(tab, slot);
          boolean visible = entry.getValue();
          save.setInt(1, tab); save.setInt(2, slot); save.setBoolean(3, visible); save.setLong(4, cid);
          if (save.executeUpdate() != 1) throw new IllegalArgumentException("No owned character");
          wear.setBoolean(1, visible); wear.setLong(2, cid); wear.setInt(3, tab); wear.setInt(4, slot);
          wear.executeUpdate();
        }
      }
      tx.commit();
    } catch (SQLException e) {
      throw new IllegalStateException("Avatar visibility", e);
    }
  }
  public static Map<String,Double> bonuses(Connection c,List<Worn> wear)throws SQLException{
    var stats=new TreeMap<String,Double>();var counts=new HashMap<String,Set<String>>();
    for(var x:wear){if(x.tab()==2)continue;
      if(x.keys()!=null){String[] ks=x.keys().split("\\|"),vs=Objects.toString(x.values(),"").split("\\|");if(ks.length!=vs.length)throw new SQLException("Invalid worn status map");for(int i=0;i<ks.length;i++){double value=Double.parseDouble(vs[i]);if(!Double.isFinite(value))throw new SQLException("Nonfinite status");stats.merge(ks[i],value,Double::sum);}}
      if(x.tab()==1 && !x.set().isBlank())counts.computeIfAbsent(x.set(),unused->new HashSet<>()).add(part(1,x.slot()));
    }
    if(!counts.isEmpty())try(var q=c.prepareStatement("SELECT e.MinEquipedCount,s.Id,s.IncreaseType,s.Value,t.EquipParts FROM EquipmentSetInfo t JOIN EquipEffectInfo e ON e._parent_table='EquipmentSetInfo' AND e._parent_row_id=CAST(t.row_id AS TEXT) JOIN IncreaseStatus s ON s._parent_table='EquipEffectInfo' AND s._parent_row_id=CAST(e.row_id AS TEXT) WHERE t.Id=? AND t.src_file='Item/EquipmentSetAvatarInfo_CN.xml' ORDER BY e.row_id,s.row_id")){
      for(var ce:counts.entrySet()){q.setString(1,ce.getKey());try(var r=q.executeQuery()){while(r.next()){var eligible=new HashSet<>(ce.getValue());if(r.getString(5)!=null)eligible.retainAll(List.of(r.getString(5).split("\\|")));if(eligible.size()>=r.getInt(1)&&"ADD".equals(r.getString(3)))stats.merge(r.getString(2),r.getDouble(4),Double::sum);}}}
    }return Map.copyOf(stats);
  }
  public static Map<String,Double> bonuses(Database db,long cid){try(var c=db.open()){return bonuses(c,worn(c,cid));}catch(SQLException e){throw new IllegalStateException("Worn status",e);}}
}
