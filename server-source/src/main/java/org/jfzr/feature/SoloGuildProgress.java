package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;

/** Guild points come only from committed daily login receipts or real fatigue spending. */
public final class SoloGuildProgress {
  private SoloGuildProgress(){}
  private static final Map<Database,AppearanceCatalog> CATALOGS=Collections.synchronizedMap(new WeakHashMap<>());
  public static AppearanceCatalog catalog(Database d){return CATALOGS.get(d);}
  static void schema(Connection c)throws SQLException {
    try(var s=c.createStatement()){
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),fatigue INTEGER NOT NULL,sp INTEGER NOT NULL,skill TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER NOT NULL UNIQUE)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY REFERENCES game_guild(id) ON DELETE CASCADE,xp INTEGER NOT NULL CHECK(xp BETWEEN 0 AND 2147483647))");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_attendance(cid INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, day TEXT NOT NULL,PRIMARY KEY(cid,day))");
      String body=" INSERT INTO p3_guild_xp(gid,xp) SELECT g.id, (@DELTA@)*r.fatigue FROM guild_member m JOIN game_guild g ON g.id=m.guild_id CROSS JOIN p3_guild_rule r WHERE m.character_id=NEW.character_id AND g.novice=0 AND (@DELTA@)>0 ON CONFLICT(gid) DO UPDATE SET xp=min(2147483647,xp+excluded.xp); END";
      s.execute("CREATE TRIGGER IF NOT EXISTS p3_guild_fatigue_i AFTER INSERT ON character_fatigue BEGIN"+body.replace("@DELTA@","NEW.base_spent+NEW.membership_spent"));
      s.execute("CREATE TRIGGER IF NOT EXISTS p3_guild_fatigue_u AFTER UPDATE OF business_day,base_spent,membership_spent ON character_fatigue BEGIN"+body.replace("@DELTA@","NEW.base_spent+NEW.membership_spent-CASE WHEN NEW.business_day=OLD.business_day THEN OLD.base_spent+OLD.membership_spent ELSE 0 END"));
      for(String op:List.of("INSERT","UPDATE OF xp"))s.execute("CREATE TRIGGER IF NOT EXISTS p3_guild_level_"+op.charAt(0)+" AFTER "+op+" ON p3_guild_xp BEGIN UPDATE game_guild SET level=max(level,coalesce((SELECT max(level) FROM p3_guild_level WHERE threshold<=NEW.xp),1)) WHERE id=NEW.gid; END");
    }
  }
  static void configure(Database d,AppearanceCatalog rules) throws SQLException {
    try(var c=d.open();var tx=new WriteTxn(c)){
      try(var q=c.prepareStatement("INSERT INTO p3_guild_rule VALUES(1,?,?,?) ON CONFLICT(id) DO UPDATE SET fatigue=excluded.fatigue,sp=excluded.sp,skill=excluded.skill")){
        q.setInt(1,rules.fatigueXp);q.setInt(2,rules.spPerLevel);q.setString(3,rules.soloPassive);q.executeUpdate();}
      try(var q=c.prepareStatement("INSERT INTO p3_guild_level VALUES(?,?) ON CONFLICT(level) DO UPDATE SET threshold=excluded.threshold")){
        for(int i=0;i<rules.thresholds.size();i++){q.setInt(1,i+1);q.setInt(2,rules.thresholds.get(i));q.executeUpdate();}}
      tx.commit();CATALOGS.put(d,rules);
    }
  }
  public static void attend(Database d,long cid){
    var rules=catalog(d);if(rules==null||!d.solo().enabled())return;
    try(var c=d.open();var q=c.prepareStatement("SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id AND g.novice=0 WHERE m.character_id=? AND NOT EXISTS(SELECT 1 FROM p3_guild_attendance WHERE cid=m.character_id AND day=date('now'))")){
      q.setLong(1,cid);try(var rs=q.executeQuery()){if(!rs.next())return;}
    }catch(SQLException ex){throw new IllegalStateException("Guild eligibility",ex);}
    try(var c=d.open();var tx=new WriteTxn(c);var q=c.prepareStatement("INSERT OR IGNORE INTO p3_guild_attendance(cid,day) SELECT ?,date('now') WHERE EXISTS(SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id WHERE m.character_id=? AND g.novice=0)")){
      q.setLong(1,cid);q.setLong(2,cid);if(q.executeUpdate()==1)try(var u=c.prepareStatement("INSERT INTO p3_guild_xp SELECT guild_id,? FROM guild_member WHERE character_id=? ON CONFLICT(gid) DO UPDATE SET xp=min(2147483647,xp+excluded.xp)")){u.setInt(1,rules.loginXp);u.setLong(2,cid);u.executeUpdate();}tx.commit();
    }catch(SQLException e){throw new IllegalStateException("Guild attendance",e);}
  }
  public record Progress(int xp,String skill,int rank,int spent){
    public List<?> wire(){return rank==0?List.of():List.of(Map.of("Value",Map.of("Id",skill,"Level",rank)));}
  }
  public static Progress get(Database d,long oid){
    if(oid<=0||catalog(d)==null||!d.solo().enabled())return new Progress(0,"",0,0);
    try(var c=d.open();var q=c.prepareStatement("SELECT coalesce(x.xp,0),r.skill,g.level,r.sp,k.SkillDetailInfo_MaxLevel,k.SkillDetailInfo_SpToLearn FROM game_guild g CROSS JOIN p3_guild_rule r JOIN Skill k ON k.src_file='Skill/Guild.xml' AND k.Id=r.skill LEFT JOIN p3_guild_xp x ON x.gid=g.id WHERE g.id=? AND g.novice=0")){
      q.setLong(1,oid);try(var rs=q.executeQuery()){if(!rs.next())return new Progress(0,"",0,0);int cost=rs.getInt(6),rank=cost>0?Math.min(rs.getInt(5),Math.multiplyExact(Math.max(0,rs.getInt(3)-1),rs.getInt(4))/cost):0;return new Progress(rs.getInt(1),rs.getString(2),rank,rank*cost);}
    }catch(SQLException e){throw new IllegalStateException("Guild progress",e);}
  }
  public static Map<String,Double> bonuses(Database d,long cid) {
    if(catalog(d)==null||!d.solo().enabled())return Map.of();
    try(var c=d.open();var q=c.prepareStatement("SELECT guild_id FROM guild_member WHERE character_id=?")){
      q.setLong(1,cid);long gid;try(var r=q.executeQuery()){if(!r.next())return Map.of();gid=r.getLong(1);}
      var p=get(d,gid);if(p.rank==0)return Map.of();var result=new TreeMap<String,Double>();
      try(var u=c.prepareStatement("SELECT t.SkillLevelRange,v.Id,v.IncreaseType,v.Value FROM Skill k JOIN IncreaseStatusInfo t ON t._parent_table='Skill' AND t._parent_row_id=CAST(k.row_id AS TEXT) JOIN IncreaseStatus v ON v._parent_table='IncreaseStatusInfo' AND v._parent_row_id=CAST(t.row_id AS TEXT) WHERE k.src_file='Skill/Guild.xml' AND k.Id=?")){
        u.setString(1,p.skill);try(var r=u.executeQuery()){while(r.next()){String[] bounds=r.getString(1).replace("(","").replace(")","").split(",");if(p.rank>=Integer.parseInt(bounds[0].trim())&&p.rank<=Integer.parseInt(bounds[1].trim())&&"ADD".equals(r.getString(3)))result.merge(r.getString(2),r.getDouble(4),Double::sum);}}}
      return Map.copyOf(result);
    }catch(SQLException e){throw new IllegalStateException("Guild panel",e);}
  }
}
