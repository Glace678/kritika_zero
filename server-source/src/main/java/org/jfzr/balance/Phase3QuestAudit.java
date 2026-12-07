package org.jfzr.balance;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.QuestSceneDao;

/** A read-only executable over the exact imported catalogue. No gameplay or reward fixture writes. */
public final class Phase3QuestAudit {
  private Phase3QuestAudit(){}
  /** Static catalogue and temp test-role views only: no private save, inventory or currency is touched. */
  private static void catalogDraws(Connection c) throws Exception {
    try(var s=c.createStatement()){
      s.execute("CREATE TEMP TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,class_id INTEGER)");
      s.execute("INSERT INTO temp.game_character SELECT 1,75,CAST(ClassType AS INTEGER) FROM ClassInfo WHERE Id='WARRIOR' LIMIT 1");
      s.execute("CREATE TEMP TABLE character_inventory(character_id INTEGER,stack_count INTEGER,item_row_id INTEGER)");
      s.execute("CREATE TEMP TABLE character_equipment(character_id INTEGER,equip_id INTEGER)");
      var policy=new SoloLootPolicy();
      var zero=new Random(0){@Override public int nextInt(int bound){return 0;}};
      if(policy.clearSet(c,1,"Ep04Stage01",25,29,0,zero)!=null||policy.clearSet(c,1,"Ep01Stage03",30,59,3,zero)!=null)
        throw new AssertionError("Empty/ordinary stage manufactured an equipment set");
      var first=policy.clearSet(c,1,"Ep05Stage03",35,39,0,zero);
      if(first==null||!first.grade().equals("RARE")||!policy.nativeWearable(c,SoloLootPolicy.owner(c,1),first.id()))throw new AssertionError("Missing canonical wearable rare set");
      s.execute("INSERT INTO temp.character_inventory VALUES(1,1,"+first.row()+")");
      String firstSet=setId(c,first.row());var rng=new Random(3019);int n=0,unowned=0;
      for(int k=0;k<200&&n<12;k++){
        var g=policy.clearSet(c,1,"Ep05Stage03",35,39,0,rng);if(g==null)continue;
        if(!firstSet.equals(setId(c,g.row())))throw new AssertionError("Partial set lost priority");
        if(!g.id().equals(first.id()))unowned++;n++;
      }
      if(n<8||unowned==0)throw new AssertionError("No distinct canonical gear in seeded production draws");
      var legend=policy.clearSet(c,1,"Ep04Stage0D",55,59,3,zero);
      if(legend==null||!legend.grade().equals("LEGENDARY")||legend.level()!=60||!policy.nativeWearable(c,SoloLootPolicy.owner(c,1),legend.id()))
        throw new AssertionError("No native legendary set at HELL adjacent tier");
      System.out.println("SET_DRAWS\t"+n+"\t"+unowned+"\t"+firstSet+"\t"+legend.id());
    }
  }
  private static String setId(Connection c,long id) throws SQLException {
    try(var q=c.prepareStatement("SELECT EquipInfo_EquipmentSetInfoId FROM ItemInfo WHERE row_id=?")){
      q.setLong(1,id);try(var r=q.executeQuery()){if(!r.next())throw new SQLException("Missing item row");return r.getString(1);}
    }
  }
  public static void main(String[] args) throws Exception {
    var db=java.nio.file.Path.of(args[0]).toAbsolutePath();
    try(var c=DriverManager.getConnection("jdbc:sqlite:"+db.toUri()+"?mode=ro&immutable=1");var s=c.createStatement()){
      s.execute("PRAGMA temp_store=MEMORY");
      int geometry=0;
      try(var r=s.executeQuery("""
        SELECT DISTINCT t.Id,s.Id,e.Id,l.Position FROM LocationConditionInfo l
        JOIN SectorSpecificEventInfo e ON l._parent_table='SectorSpecificEventInfo' AND CAST(l._parent_row_id AS INTEGER)=e.row_id
        JOIN Sector s ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=s.row_id
        JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id
        WHERE e.Condition_SpecificConditionType='ENTER_LOCATION' AND CAST(l.UserCount AS INTEGER)=1""")){
        while(r.next()){
          var pt=org.jfzr.protocol.SdbSectorReader.parseVec(r.getString(4));
          if(!QuestSceneDao.locationsAt(c,r.getString(1),r.getString(2),pt[0],pt[1]).contains(r.getString(3))||
             QuestSceneDao.locationsAt(c,r.getString(1),r.getString(2),pt[0]+100000,pt[1]).contains(r.getString(3)))
            throw new AssertionError("Location geometry differs from active SDB");
          geometry++;
        }
      }
      if(geometry==0)throw new AssertionError("Missing geometry");
      var met=new RunMetrics();met.kill(10);met.kill(20);met.kill(30);met.kill(1_000_000_000L);met.hitTaken(false);
      if(met.questEvidence().groupsAtLeast(3)!=1||met.questEvidence().hits()!=1)throw new AssertionError("Room combat evidence");
      met.reset();if(met.questEvidence().groupsAtLeast(1)!=0)throw new AssertionError("Leaked quest combat evidence");
      catalogDraws(c);
      for(String d:List.of("NORMAL","CHALLENGE","MASTER","HELL")){
        try(var q=c.prepareStatement("SELECT q.quest_id,e.wire_value FROM quest_rule_definition q JOIN stage_difficulty_enum e ON e.name=? WHERE instr(q.definition_xml,?)>0 ORDER BY q.quest_id LIMIT 1")){
          q.setString(1,d);q.setString(2,"<MinimumDifficulty type=\"difficulty\" value=\""+d+"\"");
          try(var r=q.executeQuery()){
            if(!r.next())throw new AssertionError(d);String quest=r.getString(1);int wire=r.getInt(2);
            if(org.jfzr.data.dao.QuestRuntimeDao.allowsDifficulty(c,quest,wire-1)||!org.jfzr.data.dao.QuestRuntimeDao.allowsDifficulty(c,quest,wire))
              throw new AssertionError("Minimum difficulty not enforced: "+quest);
            System.out.println("MIN_DIFFICULTY\t"+quest+"\t"+d+"\t"+wire);
          }
        }
      }
      System.out.println("GEOMETRY\t"+geometry);
      for(int d=0;d<4;d++)System.out.println("WEIGHT\t"+d+"\t"+SoloLootPolicy.setChance(d)+"\t"+SoloLootPolicy.legendarySetChance(d)+"\t"+SoloLootPolicy.partWeight(false)+"\t"+SoloLootPolicy.partWeight(true));
    }
  }
}
