package org.jfzr.balance;

import java.sql.*;
import java.util.*;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;

/** Per-world catalog of native random equipment templates. The server's ordinary generated-gear
 * pathway uses these templates (their NoDropFromNpc flag forbids dropping the raw template).
 * Only instantiated grades with complete real stat factors leave this policy. */
public final class SoloLootPolicy {
  public record Ticket(String grade,boolean own,boolean guaranteed){}
  public record Gear(long row,String id,int level,String grade,boolean wearable,Map<String,Double> stats){}
  private record Entry(long row,String id,int level,String category,int min,int max){}
  public record Owner(int level,int cls){}
  private record Book(List<Entry> gear,Map<Integer,Set<String>> classes,Set<String> ids){}
  private volatile Book book;
  private static final Pattern LEVELS=Pattern.compile("\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*");
  public static int difficulty(String d){return switch(String.valueOf(d).toUpperCase(Locale.ROOT)){case "CHALLENGE","HARD"->1;case "MASTER","VERY_HARD","VERYHARD","VHARD"->2;case "EXPERT","HERO","HEROIC","EXTREME","HELL","UBERNORMAL","UBERCHALLENGE","UBERMASTER","UBERHELL"->3;default->String.valueOf(d).startsWith("INFINITE_")?3:0;};}
  public static int rank(String r){return switch(String.valueOf(r).toUpperCase(Locale.ROOT)){case "A"->1;case "S"->2;case "SS"->3;case "SSS"->4;default->0;};}
  public static boolean premium(String g){return "LEGENDARY".equals(g)||"MYTH".equals(g)||"HEAVEN".equals(g);}
  /** A guaranteed result requires both a high grade and an actual wearable item. */
  public static Ticket ticket(RandomGenerator rng,WorldTuning t,int d,int score,int misses,boolean boss){
    boolean force=boss && misses>=t.pityLimit()-1;
    int high=550+210*d+85*score+(boss?Math.max(0,misses-t.pityLimit()/3)*450:0);
    if(!boss)high=140+90*d+45*score;
    int r=rng.nextInt(10000);
    String grade = force||r<Math.min(high,7500) ? (rng.nextInt(100)<6+d*3+score?"MYTH":"LEGENDARY")
        : r<Math.min(9600,4300+600*d+300*score+(boss?900:0))?"RARE":"HIGH";
    return new Ticket(grade,force||rng.nextInt(100)<t.smartPercent(),force);
  }
  public static Owner owner(Connection c,long role)throws SQLException{
    try(var q=c.prepareStatement("SELECT level,class_id FROM game_character WHERE id=?")){
      q.setLong(1,role);try(var r=q.executeQuery()){if(!r.next())throw new SQLException("Missing loot owner");return new Owner(r.getInt(1),r.getInt(2));}
    }
  }
  private Book book(Connection c)throws SQLException{
    Book b=book;if(b!=null)return b;
    synchronized(this){if(book!=null)return book;
      var all=new ArrayList<Entry>();var ids=new HashSet<String>();var cls=new HashMap<Integer,Set<String>>();
      try(var s=c.createStatement();var r=s.executeQuery("""
        SELECT row_id,Id,CAST(ItemLevel AS INTEGER),EquipInfo_EquipCategory,EquipInfo_LimitLevel
        FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND COALESCE(trim(StatusCondition_key),'')=''
        AND EXISTS(SELECT 1 FROM stage_settlement_template_status st WHERE st.item_id=ItemInfo.Id) ORDER BY row_id
        """)){
        while(r.next()){
          var m=LEVELS.matcher(r.getString(5)==null?"":r.getString(5));if(!m.matches())continue;
          String code=r.getString(4);if(code==null||code.isBlank())continue;
          var e=new Entry(r.getLong(1),r.getString(2),r.getInt(3),code,Integer.parseInt(m.group(1)),Integer.parseInt(m.group(2)));
          if(ids.add(e.id))all.add(e);
        }
      }
      try(var s=c.createStatement();var r=s.executeQuery("SELECT CAST(class_type AS INTEGER),category FROM class_equip_category")){
        while(r.next())cls.computeIfAbsent(r.getInt(1),x->new HashSet<>()).add(r.getString(2));
      }
      cls.replaceAll((k,v)->Set.copyOf(v));return book=new Book(List.copyOf(all),Map.copyOf(cls),Set.copyOf(ids));
    }
  }
  public boolean template(Connection c,String id)throws SQLException{return book(c).ids.contains(id);}
  public boolean nativeWearable(Connection c,Owner owner,String id)throws SQLException {
    if(!book(c).classes.containsKey(owner.cls))return false;
    try(var q=c.prepareStatement("SELECT EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")){
      q.setString(1,id);try(var r=q.executeQuery()){
        if(!r.next()||r.getString(1)==null||r.getString(1).isBlank()||(r.getString(4)!=null&&!r.getString(4).isBlank()))return false;
        String rule=r.getString(3);
        if(rule!=null&&!rule.isBlank()){var m=LEVELS.matcher(rule);if(!m.matches()||owner.level<Integer.parseInt(m.group(1))||owner.level>Integer.parseInt(m.group(2)))return false;}
        String cat=r.getString(2);return cat==null||cat.isBlank()||book(c).classes.get(owner.cls).contains(cat);
      }
    }
  }
  public Gear pick(Connection c,Owner owner,int stageLevel,Ticket t,RandomGenerator rng)throws SQLException{
    Book b=book(c);Set<String> allowed=b.classes.get(owner.cls);
    if(allowed==null||allowed.isEmpty())return null; // Unmapped classes never spend the guarantee on unknown gear.
    int target=Math.max(1,Math.min(stageLevel,owner.level));
    var own=new ArrayList<Entry>();var other=new ArrayList<Entry>();int bestOwn=-1,bestOther=-1;
    for(var e:b.gear){
      if(e.min>owner.level||e.max<owner.level||e.level>target)continue;
      if(allowed.contains(e.category)){
        if(e.level>bestOwn){own.clear();bestOwn=e.level;}if(e.level==bestOwn)own.add(e);
      }else{
        if(e.level>bestOther){other.clear();bestOther=e.level;}if(e.level==bestOther)other.add(e);
      }
    }
    var pool=t.own?own:other;if(pool.isEmpty()&&!t.guaranteed)pool=t.own?other:own;
    if(pool.isEmpty())return null;
    Entry e=pool.get(rng.nextInt(pool.size()));var stats=new TreeMap<String,Double>();
    try(var q=c.prepareStatement("""
      SELECT s.status_key,s.weight,l.factor FROM stage_settlement_template_status s
      JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml'
      LEFT JOIN equipment_level_status l ON l.status_key=s.status_key AND l.level=?+CAST(g.BonusItemLevel AS INTEGER)
      WHERE s.item_id=? ORDER BY s.status_key
      """)){
      q.setString(1,t.grade);q.setInt(2,e.level);q.setString(3,e.id);
      try(var r=q.executeQuery()){while(r.next()){
        double w=r.getDouble(2),factor=r.getDouble(3);if(r.wasNull()||!Double.isFinite(w*factor))return null;
        stats.put(r.getString(1),w*factor);
      }}
    }
    if(stats.isEmpty())return null;
    return new Gear(e.row,e.id,e.level,t.grade,allowed.contains(e.category),Map.copyOf(stats));
  }
  /**
   * Supplemental solo clear-card slot, never an override of a native fixed drop. Native set
   * membership, catalogue grade, part, class and equip level all have to exist. Some early
   * chapters have no set at their item level; keep the original draw in that case.
   */
  public static int setChance(int difficulty){return switch(difficulty){case 1->14;case 2->24;case 3->36;default->8;};}
  public static int legendarySetChance(int difficulty){return switch(difficulty){case 2->18;case 3->35;default->0;};}
  public static int partWeight(boolean alreadyOwned){return alreadyOwned?1:5;}
  private record Piece(long row,String id,String set,String part,int level,boolean owned) {}
  public Gear clearSet(Connection c,long role,String stage,int floor,int ceiling,int difficulty,RandomGenerator rng) throws SQLException {
    if(stage==null||!stage.matches("Ep0[456]Stage[0-9A-F]{2}")||rng.nextInt(100)>=setChance(difficulty))return null;
    var owner=owner(c,role);
    // A HELL bonus card may reach the adjacent tier (59->60); never grant unequippable gear.
    int top=Math.min(owner.level(),Math.addExact(ceiling,difficulty==3?1:0));
    boolean legendary=rng.nextInt(100)<legendarySetChance(difficulty);
    var chosen=setPool(c,role,owner,floor,top,legendary?"LEGENDARY":"RARE");
    String grade=legendary?"LEGENDARY":"RARE";
    if(chosen.isEmpty()&&legendary){grade="RARE";chosen=setPool(c,role,owner,floor,top,grade);}
    if(chosen.isEmpty())return null;
    // Prioritise completion of an already owned, still incomplete set, without selecting a set
    // by its number of contributing item variants. Within the chosen set draw *parts* first.
    var partial=new TreeMap<String,Map<String,List<Piece>>>();
    var fresh=new TreeMap<String,Map<String,List<Piece>>>();
    var complete=new TreeMap<String,Map<String,List<Piece>>>();
    for(var set:chosen.entrySet()){
      long have=set.getValue().values().stream().filter(x->x.getFirst().owned()).count();
      (have==0?fresh:have==set.getValue().size()?complete:partial).put(set.getKey(),set.getValue());
    }
    var options=!partial.isEmpty()?partial:!fresh.isEmpty()?fresh:complete;
    var choices=new ArrayList<>(options.values());var parts=choices.get(rng.nextInt(choices.size()));
    int total=parts.values().stream().mapToInt(x->partWeight(x.getFirst().owned())).sum();
    int roll=rng.nextInt(total);
    for(var variants:parts.values()){
      roll-=partWeight(variants.getFirst().owned());
      if(roll<0){var selected=variants.get(rng.nextInt(variants.size()));
        return new Gear(selected.row(),selected.id(),selected.level(),grade,true,Map.of());}
    }
    throw new SQLException("Unreachable set-part distribution");
  }
  private Map<String,Map<String,List<Piece>>> setPool(Connection c,long role,Owner owner,int floor,int ceiling,String grade) throws SQLException {
    var owned=new HashSet<String>();
    try(var q=c.prepareStatement("""
      SELECT i.EquipInfo_EquipmentSetInfoId,i.EquipInfo_EquipPart FROM ItemInfo i JOIN
      (SELECT item_row_id AS rid FROM character_inventory WHERE character_id=? AND stack_count>0
       UNION SELECT equip_id FROM character_equipment WHERE character_id=?) o ON o.rid=i.row_id
      WHERE i.EquipInfo_EquipmentSetInfoId IS NOT NULL
      """)){
      q.setLong(1,role);q.setLong(2,role);try(var r=q.executeQuery()){while(r.next())owned.add(r.getString(1)+"/"+r.getString(2));}
    }
    var out=new TreeMap<String,Map<String,List<Piece>>>();
    // These are statically defined equipment, not random templates that need generated stats.
    try(var q=c.prepareStatement("""
      SELECT i.row_id,i.Id,i.EquipInfo_EquipmentSetInfoId,i.EquipInfo_EquipPart,CAST(i.ItemLevel AS INTEGER),i.EquipInfo_LimitLevel
      FROM ItemInfo i JOIN EquipmentSetInfo e ON e.Id=i.EquipInfo_EquipmentSetInfoId AND e.src_file='Item/EquipmentSetInfo.xml'
      WHERE i.InventoryTab='EQUIPMENT_TAB' AND i.Grade=? AND CAST(i.ItemLevel AS INTEGER) BETWEEN ? AND ?
      AND COALESCE(i.EquipInfo_EquipPart,'')<>'' AND COALESCE(i.StatusCondition_key,'')=''
      AND lower(COALESCE(i.NoDropFromStageClear,'')) NOT IN ('true','1')
      AND lower(COALESCE(i.EquipInfo_IsTemplateItem,'')) NOT IN ('true','1')
      AND (COALESCE(i.EquipInfo_EquipCategory,'')='' OR EXISTS
      (SELECT 1 FROM class_equip_category ce WHERE ce.class_type=? AND ce.category=i.EquipInfo_EquipCategory))
      ORDER BY CAST(i.ItemLevel AS INTEGER) DESC,i.row_id
      """)){
      q.setString(1,grade);q.setInt(2,floor);q.setInt(3,ceiling);q.setInt(4,owner.cls());int best=-1;
      try(var r=q.executeQuery()){while(r.next()){
        int lv=r.getInt(5);if(best>=0&&lv<best)break;
        String limits=r.getString(6);
        if(limits!=null&&!limits.isBlank()){var m=LEVELS.matcher(limits);if(!m.matches()||owner.level()<Integer.parseInt(m.group(1))||owner.level()>Integer.parseInt(m.group(2)))continue;}
        String set=r.getString(3),part=r.getString(4);best=lv;
        var piece=new Piece(r.getLong(1),r.getString(2),set,part,lv,owned.contains(set+"/"+part));
        out.computeIfAbsent(set,k->new TreeMap<>()).computeIfAbsent(part,k->new ArrayList<>()).add(piece);
      }}
    }
    return out;
  }

  public static int misses(Connection c,long role)throws SQLException{
    try(var q=c.prepareStatement("SELECT misses FROM solo_loot_pity WHERE character_id=?")){
      q.setLong(1,role);try(var r=q.executeQuery()){return r.next()?r.getInt(1):0;}
    }
  }
  public static void record(Connection c,long role,int old,boolean success,int ceiling)throws SQLException{
    try(var q=c.prepareStatement("INSERT INTO solo_loot_pity(character_id,misses) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET misses=excluded.misses")){
      q.setLong(1,role);q.setInt(2,success?0:Math.min(ceiling-1,old+1));q.executeUpdate();
    }
  }
}
