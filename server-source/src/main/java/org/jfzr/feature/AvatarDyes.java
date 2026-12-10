package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;

/** Dye charges and all selected channels commit together. Replaying a chosen color costs nothing. */
public final class AvatarDyes {
  private AvatarDyes(){}
  public record Change(int tab,int slot,Map<Integer,Integer> channels){}
  public record Wallet(int oldPoints,int newPoints){}
  public static Map<Integer,Integer> palette(Database db,long instance){
    var colors=new TreeMap<Integer,Integer>();
    try(var c=db.open();var q=c.prepareStatement("SELECT channel,color FROM p3_dye WHERE instance=? ORDER BY channel")){q.setLong(1,instance);try(var r=q.executeQuery()){while(r.next())colors.put(r.getInt(1),r.getInt(2));}return Collections.unmodifiableMap(colors);}
    catch(SQLException e){throw new IllegalStateException("Read dye channels",e);}
  }
  public static Map<Long,Map<Integer,Integer>> palettes(Database db, Collection<Long> instances) {
    var ids=new ArrayList<>(new LinkedHashSet<>(instances));
    if (ids.isEmpty()) return Map.of();
    var result=new HashMap<Long,Map<Integer,Integer>>();
    try (var c=db.open()) {
      c.setAutoCommit(false);
      for(int start=0;start<ids.size();start+=200) {
        int count=Math.min(200,ids.size()-start);
        String marks=String.join(",",Collections.nCopies(count,"?"));
        try(var q=c.prepareStatement("SELECT instance,channel,color FROM p3_dye WHERE instance IN ("+marks+") ORDER BY instance,channel")) {
          for (int i=0;i<count;i++) q.setLong(i+1,ids.get(start+i));
          try (var row=q.executeQuery()) {
            while(row.next()) result.computeIfAbsent(row.getLong(1),k->new TreeMap<>()).put(row.getInt(2),row.getInt(3));
          }
        }
      }
      c.commit(); return result;
    } catch(SQLException ex) { throw new IllegalStateException("Read wardrobe palettes",ex); }
  }

  public static Wallet dye(Database db,long cid,List<Change> input){
    var rules=SoloGuildProgress.catalog(db);if(rules==null||input.isEmpty()||input.size()>30)throw new IllegalArgumentException("Dye catalog/request unavailable");
    try(var c=db.open();var tx=new WriteTxn(c)){
      long account;int before;
      try(var q=c.prepareStatement("SELECT ch.account_id,coalesce(a.points,0) FROM game_character ch LEFT JOIN account_dye_point a ON a.account_id=ch.account_id WHERE ch.id=?")){q.setLong(1,cid);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("Unknown character");account=r.getLong(1);before=r.getInt(2);}}
      var normal=new HashMap<Integer,Integer>();
      try(var q=c.prepareStatement("SELECT PaletteColorTable,RequiredDyePoint FROM AvatarDyePaletteInfo WHERE IsNormal='true'");var r=q.executeQuery()){while(r.next())for(String color:r.getString(1).split("\\|")){int k=Integer.parseInt(color);int rate=r.getInt(2);if(rate<0||normal.put(k,rate)!=null)throw new IllegalStateException("Ambiguous dye cost");}}
      int cost=0;var touched=new HashSet<String>();
      try(var q=c.prepareStatement("SELECT v.id,i.Id,i.Grade,i.Dyeable,i.EquipInfo_EquipPart FROM p3_worn w JOIN character_inventory v ON v.id=w.instance AND v.character_id=w.character_id AND v.equipped=1 JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id WHERE w.character_id=? AND w.tab=? AND w.slot=?");
          var old=c.prepareStatement("SELECT color FROM p3_dye WHERE instance=? AND channel=?");
          var put=c.prepareStatement("INSERT INTO p3_dye(instance,channel,color) VALUES(?,?,?) ON CONFLICT(instance,channel) DO UPDATE SET color=excluded.color")){
        for(var x:input){if(x.tab<1||x.tab>2||x.channels.isEmpty()||x.channels.size()>4||!touched.add(x.tab+":"+x.slot))throw new IllegalArgumentException("Invalid duplicate dye target");
          q.setLong(1,cid);q.setInt(2,x.tab);q.setInt(3,x.slot);long id;
          try(var r=q.executeQuery()){if(!r.next()||!"true".equals(r.getString(4))||rules.items.contains(r.getString(2))||rules.grades.contains(r.getString(3))||rules.parts.contains(r.getString(5)))throw new IllegalArgumentException("Item cannot be dyed");id=r.getLong(1);}
          for(var e:x.channels.entrySet()){int ch=e.getKey(),color=e.getValue();if(ch<0||ch>3||!normal.containsKey(color)||!rules.colors.containsKey(color))throw new IllegalArgumentException("Unknown channel or non-basic palette");
            old.setLong(1,id);old.setInt(2,ch);int prior;try(var r=old.executeQuery()){prior=r.next()?r.getInt(1):0;}if(prior==color)continue;
            cost=Math.addExact(cost,normal.get(color));put.setLong(1,id);put.setInt(2,ch);put.setInt(3,color);put.executeUpdate();
          }
        }
      }
      if(cost>0)try(var q=c.prepareStatement("UPDATE account_dye_point SET points=points-? WHERE account_id=? AND points>=?")){q.setInt(1,cost);q.setLong(2,account);q.setInt(3,cost);if(q.executeUpdate()!=1)throw new IllegalArgumentException("Insufficient dye points");}
      tx.commit();return new Wallet(before,before-cost);
    }catch(SQLException e){throw new IllegalStateException("Apply dye",e);}
  }
}
