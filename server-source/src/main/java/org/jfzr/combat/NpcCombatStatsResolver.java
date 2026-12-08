package org.jfzr.combat;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;

/** Room-local cache. Only loads definitions for server-spawned enemies; no client-supplied NPC IDs. */
public final class NpcCombatStatsResolver {
    public record Stats(long maxHp,DamageFormulaEngine.Actor actor){}
    private final Database database;
    private final FormulaTables tables;
    private final String difficulty;
    private final int stageLevel;private final boolean forcedLevel;
    private final org.jfzr.balance.SingleplayerBalanceProfile profile;
    private final Map<String,Optional<Stats>> known=new HashMap<>();
    public NpcCombatStatsResolver(Database db,FormulaTables t,int stageLevel,String difficulty){
        this(db,t,stageLevel,difficulty,false,org.jfzr.balance.SingleplayerBalanceProfile.VANILLA);
    }
    public NpcCombatStatsResolver(Database db,FormulaTables t,int stageLevel,String difficulty,boolean forcedLevel){
        this(db,t,stageLevel,difficulty,forcedLevel,org.jfzr.balance.SingleplayerBalanceProfile.VANILLA);
    }
    public NpcCombatStatsResolver(Database db,FormulaTables t,int stageLevel,String difficulty,boolean forcedLevel,org.jfzr.balance.SingleplayerBalanceProfile profile){
        this.forcedLevel=forcedLevel;
        if(stageLevel<1)throw new IllegalArgumentException("Missing stage level");
        this.database=Objects.requireNonNull(db);tables=t;this.stageLevel=stageLevel;this.difficulty=difficulty;
        this.profile=Objects.requireNonNull(profile);
    }
    public Optional<Stats> get(String id){
        if(id==null || id.isBlank())return Optional.empty();
        return known.computeIfAbsent(id,this::read);
    }
    private Optional<Stats> read(String id){
        String sql="""
             WITH choices AS (
               SELECT n.row_id AS rid,n.Id AS base,n.Rank AS rank,0 AS priority
                 FROM Npc n WHERE n.Id=? AND COALESCE(n._parent_type,'')=''
               UNION ALL
               SELECT n.row_id,n.Id,COALESCE(NULLIF(a.Rank,''),n.Rank),1
                 FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId AND COALESCE(n._parent_type,'')='' WHERE a.Id=?
               UNION ALL
               SELECT n.row_id,n.Id,n.Rank,2 FROM Npc n WHERE n.Id=?
             )
             SELECT n.ClassType,c.rank,n.Level,n.DeltaLevel,n.RaceId,
                    COALESCE(od.absolute_hp,d.absolute_hp) AS absolute,
                    COALESCE(od.hp_rate,d.hp_rate,1) AS hp_factor,
                    COALESCE(od.little_hp,d.little_hp,0) AS little,
                    COALESCE(r.hp_rate,1) AS race_hp, n.src_file, c.base,
                    (SELECT src_file FROM RaceInfo WHERE Id=n.RaceId ORDER BY row_id LIMIT 1) AS race_source, n.Unhitable
             FROM choices c JOIN Npc n ON n.row_id=c.rid
             LEFT JOIN npc_vital_default od ON od.npc_id=?
             LEFT JOIN npc_vital_default d ON d.npc_id=c.base
             LEFT JOIN npc_vital_race r ON r.race_id=n.RaceId ORDER BY c.priority,n.row_id LIMIT 1
             """;
        Definition source;
        try(Connection c=database.open();PreparedStatement p=c.prepareStatement(sql)){
            for(int i=1;i<=4;i++)p.setString(i,id);
            try(ResultSet r=p.executeQuery()){
                if(!r.next() || "Destructibleobject".equals(r.getString(5)))return Optional.empty();
                source=new Definition(r.getString(1),r.getString(2),r.getInt(3),r.getInt(4),r.getString(5),
                    r.getDouble(6),r.getDouble(7),r.getBoolean(8),r.getDouble(9),r.getString(10),r.getString(11),r.getString(12),Boolean.parseBoolean(r.getString(13)));
            }
        }catch(SQLException e){throw new IllegalStateException("Unable to read local NPC definition: "+id,e);}

        // Never hold an SQLite read transaction over XML I/O or CPU-heavy first-use parsing.
        int level=forcedLevel?stageLevel:source.fixedLevel>0?source.fixedLevel:Math.max(1,stageLevel+source.deltaLevel);
        String diffKey=forcedLevel?"TOWER":difficulty;
        double hp=source.absoluteHp>0 ? source.absoluteHp : tables.npc("MaxHp",level,source.role,source.rank)
            *source.hpFactor*source.raceHp*(source.littleHp?.25:1)*tables.factor(difficulty,"MaxHp")
            *profile.difficultyHpRate(diffKey);
        var own=tables.modifiers.factors(source.npcFile,NativeNpcModifiers.Kind.NPC,source.baseId);
        var race=tables.modifiers.factors(source.raceFile,NativeNpcModifiers.Kind.RACE,source.race);
        Map<String,Double> stats=new HashMap<>();if(source.unhitable)stats.put("Unhitable",1d);
        for(String stat:List.of("AttackPower","Armor","HitRating","CriticalRating","EvadeCriticalRating","DamageFloatingRange","EvadeRating","Resist_Fire","Resist_Ice","Resist_Elec","Resist_Dark","Resist_Poison")){
            double val=tables.npc(stat,level,source.role,source.rank)*own.getOrDefault(stat,1d)
                *race.getOrDefault(stat,1d)*tables.factor(difficulty,stat);
            if("AttackPower".equals(stat)) val*=profile.difficultyAttackRate(diffKey);
            stats.put(stat,val);
        }
        if(!Double.isFinite(hp)||hp<=0||hp>=Long.MAX_VALUE)throw new IllegalStateException("Invalid max HP: "+id);
        return Optional.of(new Stats(Math.max(1,(long)hp),new DamageFormulaEngine.Actor(level,false,source.rank,stats)));
    }
    private record Definition(String role,String rank,int fixedLevel,int deltaLevel,String race,double absoluteHp,
        double hpFactor,boolean littleHp,double raceHp,String npcFile,String baseId,String raceFile,boolean unhitable) {}
}
