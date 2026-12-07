package org.jfzr.balance;

import java.sql.*;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.launcher.ExperiencePolicy;

/** Local XP read model. Never write to imported XP/quest/reward tables. */
public final class SoloProgressionPolicy {
  private SoloProgressionPolicy() {}
  public static int maxLevel(Connection c)throws SQLException{
    try(var s=c.createStatement();var r=s.executeQuery("SELECT value FROM gameplay_setting WHERE key='progression.max_level'")){
      if(!r.next())throw new SQLException("Missing level cap"); return r.getInt(1);
    }
  }
  /** Inputs/results before the server's existing launch multiplier.
   * Preserve the tutorial and meaningful native rewards; limit one roll to 12.5% of a level.
   * A stage more than four levels behind never gains the catch-up subsidy. */
  public static long kill(long nativeBase,long needed,int level,int stage,int cap,int global,WorldTuning t){
    if(nativeBase<=0||level<4||level>=cap||stage<level-4)return nativeBase;
    long normal=Math.max(1,needed/(long)global/t.kills(level));
    double gap=Math.clamp((stage-level+5)/5.0,0.2,1.25);
    long floor=Math.max(1,Math.round(normal*gap));
    long ceiling=Math.max(1,needed/(long)global/8);
    return Math.max(1,Math.min(ceiling,Math.max(nativeBase,floor)));
  }
  /** Scope boundary: QuestRuntimeDao owns submission. Settle its recorded completions on the next
   * eligible kill, inside the monster transaction. Never double-pay or alter its original award. */
  public static long dueOnKill(Connection c,long role,int level,int stage,long base,WorldTuning tuning)throws Exception{
    if(base<=0)return base;
    long needed=CharacterProgressionDao.required(c,level);
    int cap=maxLevel(c),launch=ExperiencePolicy.get(c);
    long result=kill(base,needed,level,stage,cap,launch,tuning);
    if(level>=cap)return result;
    // Journal positions delimit mode switches. A vanilla-era quest must never earn a deferred solo bonus.
    long floor;
    try(var q=c.createStatement();var r=q.executeQuery("SELECT floor_event FROM solo_track3_epoch WHERE id=1")){
      if(!r.next())throw new SQLException("Missing solo XP epoch");floor=r.getLong(1);
    }
    long last=floor;
    try(var q=c.prepareStatement("SELECT last_event FROM solo_quest_cursor WHERE character_id=?")){
      q.setLong(1,role);try(var r=q.executeQuery()){if(r.next())last=Math.max(last,r.getLong(1));}
    }
    String sql="""
      SELECT e.rowid,q.category,q.level FROM character_exp_event e LEFT JOIN quest_rule_definition q
      ON q.quest_id=substr(e.event_key,7,instr(substr(e.event_key,7),':')-1)
      WHERE e.character_id=? AND e.source='quest' AND e.rowid>? ORDER BY e.rowid LIMIT 1
      """;
    try(var q=c.prepareStatement(sql)){
      q.setLong(1,role);q.setLong(2,last);try(var r=q.executeQuery()){
        if(!r.next())return result;
        last=r.getLong(1);String category=r.getString(2);int qlevel=r.getInt(3);
        int percent="MAIN".equals(category)?tuning.mainPercent():("SIDE".equals(category)||"SUB".equals(category)?tuning.sidePercent():0);
        if(percent>0 && qlevel>0){
          long ref=CharacterProgressionDao.required(c,Math.min(level,qlevel));
          result+=Math.min(needed,ref)*percent/(100L*launch);
        }
      }
    }
    try(var q=c.prepareStatement("INSERT INTO solo_quest_cursor(character_id,last_event) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET last_event=excluded.last_event")){
      q.setLong(1,role);q.setLong(2,last);q.executeUpdate();
    }
    return result;
  }

  /** A stage-band bridge is earned only through a normal, claimable clear. At most one level
   * per claim, and never beyond the actual recommended upper gate. Obsolete stages cannot be farmed. */
  public static void clear(Connection c,long role,String run,String stage,int stageLevel)throws Exception {
    if(stageLevel<4)return; // preserve the original tutorial/first unlock sequence
    var before=CharacterProgressionDao.state(c,role);int level=before.level(),cap=maxLevel(c);
    if(level>=cap||level<stageLevel-1)return;
    int upper;
    try(var q=c.prepareStatement("SELECT RecommandLevel FROM StageInfo WHERE Id=? AND StageType='STAGE' ORDER BY row_id LIMIT 1")){
      q.setString(1,stage);try(var rows=q.executeQuery()){
        if(!rows.next())return;String band=rows.getString(1);if(band==null)return;
        var m=GATE.matcher(band);if(!m.matches())return;
        int lower=Integer.parseInt(m.group(1));upper=Math.min(cap,Math.min(Integer.parseInt(m.group(2)),lower+2));
        if(level<lower-1||level>=upper)return;
      }
    }
    boolean first;
    try(var q=c.prepareStatement("SELECT 1 FROM solo_clear_income WHERE character_id=? AND stage_id=? LIMIT 1")){
      q.setLong(1,role);q.setString(2,stage);try(var rows=q.executeQuery()){first=!rows.next();}
    }
    int launch=ExperiencePolicy.get(c);
    long remaining=CharacterProgressionDao.required(c,level)-before.exp();
    if(remaining<=0)return;
    // First run can bridge half the remaining bar; repeated on-level clears can finish just one bar.
    long credit=first?(remaining+1)/2:remaining;
    long base=(credit+launch-1)/launch;
    if(base>0)CharacterProgressionDao.grant(c,role,"solo:clear:"+run,base,"SOLO_STAGE_BRIDGE");
  }
  private static final java.util.regex.Pattern GATE=java.util.regex.Pattern.compile("\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*");
  public static void init(Connection c,boolean enabled)throws SQLException{
    try(var s=c.createStatement()){
      s.execute("CREATE TABLE IF NOT EXISTS solo_track3_epoch(id INTEGER PRIMARY KEY CHECK(id=1),enabled INTEGER NOT NULL,floor_event INTEGER NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS solo_quest_cursor(character_id INTEGER PRIMARY KEY,last_event INTEGER NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS solo_loot_pity(character_id INTEGER PRIMARY KEY,misses INTEGER NOT NULL CHECK(misses>=0))");
      boolean hasEvents;
      try(var r=s.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='character_exp_event'")){hasEvents=r.next();}
      String max=hasEvents?"(SELECT COALESCE(MAX(rowid),0) FROM character_exp_event)":"0";
      s.executeUpdate("INSERT INTO solo_track3_epoch VALUES(1,"+(enabled?1:0)+","+max+") ON CONFLICT(id) DO UPDATE SET floor_event=CASE WHEN enabled!=excluded.enabled THEN excluded.floor_event ELSE floor_event END,enabled=excluded.enabled");
    }
  }
}
