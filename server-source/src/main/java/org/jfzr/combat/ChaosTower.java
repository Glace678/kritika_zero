package org.jfzr.combat;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.w3c.dom.Element;

/** A template is a source of geometry and NPCs, never the role's licensed or rewarded stage. */
public final class ChaosTower {
    public static final String ID="ChaosTower_Rank";
    public record Source(String stage,String sector){}
    public record Floor(double attack,double hp,double reduction,String reward){}
    public record Plan(int level,List<Source> pool,Map<Integer,List<Floor>> floors,TowerBuffs buffs,Map<String,List<TowerSettlement.Reward>> rewards){}
    public record Mob(String id,double x,double z,double dx,double dz){}
    private record Room(Source source,List<Mob> initial,List<List<Mob>> waves,List<SdbSectorReader.Gate> gates,float[] center){}
    private static final Map<Path,Plan> catalog=new ConcurrentHashMap<>();
    private final List<Floor> floors;private final List<Room> itinerary;private final int level;
    private int index,wave;private boolean delivered,servicePublished;private final TowerBuffs buffs;private final Map<String,List<TowerSettlement.Reward>> rewards;private final Set<Integer> claimed=new HashSet<>();
    public boolean claim(CombatModifiers m,long now){return buffs.claim(number(),claimed,m,now,java.util.concurrent.ThreadLocalRandom.current());}
    private ChaosTower(List<Floor> floors,List<Room> route,int level,Plan plan){this.buffs=plan.buffs;this.rewards=plan.rewards;this.floors=floors;itinerary=List.copyOf(route);this.level=level;}
    public void prepareSettlement(GameContext ctx,Session s){if(last())TowerSettlement.prepare(ctx,s,rule().reward(),rewards.get(rule().reward()),level);}
    public Packet geometry(Session s){
        float[] pos=center();return NativeScalarCodec.encode(39432,Map.of("SectorId",source().sector(),
            "TimeStamp",System.currentTimeMillis()&0xffffffffL,"ActorSerial",Integer.toUnsignedLong(s.playerSerial()),
            "Position",List.of(pos[0],pos[1],pos[2]),"StageHashByParallelMaze",Integer.toUnsignedLong(ItemHash.of(source().stage()))));
    }
    public int number(){return index+1;}public boolean last(){return index==floors.size()-1;}
    public int level(){return level;}public Floor rule(){return floors.get(index);}public Source source(){return itinerary.get(index).source;}
    public boolean hasWave(){return wave<itinerary.get(index).waves.size();}
    public float[] center(){return itinerary.get(index).center.clone();}
    /** Business start packet keeps the licensed tower hash and projects only configured sector IDs. */
    public Packet start(Session s,StartStagePacket.Result r){
        var fields=new LinkedHashMap<String,Object>();fields.put("StageHash",Integer.toUnsignedLong(ItemHash.of(ID)));
        fields.put("SectorId",source().sector());fields.put("Difficulty",(long)s.dungeonDifficulty());fields.put("TimeStamp",System.currentTimeMillis()&0xffffffffL);
        fields.put("IsRestart",r!=null&&r.restart()?1L:0L);fields.put("SelectedRouteIndex",0L);fields.put("IntrusionType",0L);
        fields.put("UsingIntrusionItem",0L);fields.put("SpecialType",0L);fields.put("ChangeStageLevel",(long)level);
        fields.put("AffixLevel",0L);fields.put("WeekDay",(long)(java.time.LocalDate.now(java.time.ZoneOffset.ofHours(8)).getDayOfWeek().getValue()%7));
        fields.put("AddStatusByQuest",List.of());fields.put("RandomSectorIds",sectorIds().stream().map(id->Map.of("Value",id)).toList());fields.put("RandomSelectedRoles",List.of());fields.put("ParallelMazeStep",0L);
        return new Packet(36249,StageLifecycleNativeCodec.encode(36249,fields));
    }
    public List<String> sectorIds(){return itinerary.stream().map(r->r.source.sector()).toList();}
    /** Shared claiming code looks up a static sector after saving its receipt. The tower has none;
     * handle only this optional scene NPC here, preserving the normal atomic claim and replay. */
    public void reserveServiceSlot(Session s){s.lastServiceNpcKey(s.characterId()+":"+s.dungeonRunId()+":"+s.combatSector());}
    public void publishService(GameContext ctx,Session s){
        if(servicePublished||!last()||s.dungeonRunId()==null)return;
        var run=new org.jfzr.data.dao.StageSettlementDao(ctx.database()).find(s.characterId(),s.dungeonRunId());
        if(run==null||run.chosenIndex()==null||!ID.equals(run.stageId()))return;
        float x=center()[0],z=center()[2];
        try(Connection c=ctx.database().open();PreparedStatement q=c.prepareStatement("SELECT COALESCE(NULLIF(s.OverrideQuickServiceNpcPosition,''),t.QuickServiceNpcPosition) FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1")){
            q.setString(1,source().stage());q.setString(2,source().sector());try(ResultSet rows=q.executeQuery()){
                if(rows.next()){var p=SdbSectorReader.parseVec(rows.getString(1));if(p!=null&&p.length==2){x=(float)p[0];z=(float)p[1];}}
            }
        }catch(SQLException e){throw new IllegalStateException("Cannot read projected service location",e);}
        String id=ctx.stageInfos().optionalSetting("stage.quick_service_npc");
        if(id==null||id.isBlank())return;
        NpcClassifier.markQuestNpcs(List.of(id));
        int actor=s.stageRoom().combat().nextWaveSerial();s.questNpc(actor,id);
        var npc=NpcSpawnCodec.wave(id,"",actor,s.playerSerial(),x,z,0,0,1,1,1,1,1);
        ctx.sendPacket(s,new Packet(27988,NpcSpawnCodec.encode(npc)));servicePublished=true;
    }
    public boolean advance(String gate){
        if(!delivered||last()||hasWave()||itinerary.get(index).gates.stream().noneMatch(g->Objects.equals(g.id(),gate)))return false;
        index++;wave=0;delivered=false;return true;
    }
    public List<Packet> spawn(Session s,boolean nextWave){
        List<Mob> mobs;
        if(nextWave){if(!delivered||!hasWave())return List.of();mobs=itinerary.get(index).waves.get(wave++);}
        else{if(delivered)return List.of();delivered=true;mobs=itinerary.get(index).initial;}
        List<Packet> out=new ArrayList<>();int i=0;
        for(Mob m:mobs){int serial=s.stageRoom().combat().baseSerial(wave*10000+i++);s.questNpc(serial,m.id);
            var npc=NpcSpawnCodec.wave(m.id,"",serial,s.playerSerial(),(float)m.x,(float)m.z,(float)m.dx,0,(float)m.dz,1,1,1,1);
            out.add(new Packet(27988,NpcSpawnCodec.encode(npc)));
        }return List.copyOf(out);
    }
    public static Plan plan(Path root){
        return catalog.computeIfAbsent(root.toAbsolutePath().normalize(),r->{
            try{
                Element cfg=CombatXml.child(CombatXml.load(r.resolve("Common/Database/ChaosTowerInfo_CN.xml")),"ChaosTowerInfo");
                if(!ID.equals(CombatXml.val(cfg,"StageId"))||!Boolean.parseBoolean(CombatXml.val(cfg,"Enable")))throw new IllegalArgumentException("disabled tower");
                int level=Integer.parseInt(CombatXml.val(cfg,"NpcLevel"));var pool=new ArrayList<Source>();
                for(var it:CombatXml.children(CombatXml.child(cfg,"CandidateStageInfos"),"item"))
                    pool.add(new Source(CombatXml.val(it,"key"),CombatXml.val(it,"value")));
                Map<Integer,List<Floor>> routes=new HashMap<>();
                for(var tier:CombatXml.children(CombatXml.child(cfg,"FloorInfos"),"item")){
                    List<Floor> levels=new ArrayList<>();
                    for(var it:CombatXml.children(CombatXml.child(tier,"value"),"item")){
                        if(Integer.parseInt(CombatXml.val(it,"key"))!=levels.size()+1)throw new IllegalArgumentException("nonconsecutive floor");
                        var v=CombatXml.child(it,"value");Map<String,Double> mods=new HashMap<>();
                        for(var mod:CombatXml.children(CombatXml.child(v,"NpcStatusBonus"),"item"))
                            mods.put(CombatXml.val(mod,"key"),Double.valueOf(CombatXml.val(mod,"value")));
                        var f=new Floor(mods.getOrDefault("AttackPower",1d),mods.getOrDefault("MaxHp",1d),mods.getOrDefault("DamageMinusRate",0d),CombatXml.val(v,"RewardId"));
                        if(!Double.isFinite(f.hp+f.attack+f.reduction)||f.hp<=0||f.attack<=0||f.reward.isBlank())throw new IllegalArgumentException("invalid tower floor");
                        levels.add(f);
                    }
                    if(levels.size()!=20)throw new IllegalArgumentException("incomplete tower");
                    routes.put(Integer.valueOf(CombatXml.val(tier,"key")),List.copyOf(levels));
                }
                Map<String,List<TowerSettlement.Reward>> rewards=new HashMap<>();
                for(var definition:CombatXml.children(CombatXml.child(cfg,"RewardTable"),"item")){
                    var rs=new ArrayList<TowerSettlement.Reward>();
                    for(var item:CombatXml.children(CombatXml.child(definition,"value"),"item")){
                        String id=CombatXml.val(item,"key");int count=Integer.parseInt(CombatXml.val(item,"value"));
                        if(id.isBlank()||count<1)throw new IllegalArgumentException("Invalid tower reward");
                        rs.add(new TowerSettlement.Reward(id,count));
                    }
                    if(!rs.isEmpty())rewards.put(CombatXml.val(definition,"key"),List.copyOf(rs));
                }
                if(pool.isEmpty()||level<1||routes.values().stream().flatMap(Collection::stream).anyMatch(f->!rewards.containsKey(f.reward())))
                    throw new IllegalArgumentException("Incomplete CN tower reward or geometry data");
                return new Plan(level,List.copyOf(pool),Map.copyOf(routes),new TowerBuffs(r,cfg),Map.copyOf(rewards));
            }catch(Exception e){throw new IllegalStateException("Invalid ChaosTowerInfo_CN.xml",e);}
        });
    }
    public static ChaosTower create(Database db,Path root,int difficulty,RandomGenerator rng){
        var p=plan(root);var fs=p.floors.get(difficulty);if(fs==null)throw new IllegalArgumentException("tower tier");
        List<Room> all=new ArrayList<>();var stats=new NpcCombatStatsResolver(db,FormulaTables.load(root),p.level,"NORMAL",true);
        java.util.function.Predicate<String> hittable=id->stats.get(id).map(s->s.actor().stats().getOrDefault("Unhitable",0d)==0).orElse(false);
        try(Connection c=db.open()){
            for(Source src:p.pool){
                long row=SdbSectorReader.sectorRowId(c,src.stage,src.sector);if(row<0)continue;
                var initial=new ArrayList<Mob>();
                for(var n:SdbSectorReader.popInfos(c,row)){
                    var m=mob(n.npcId(),n.position(),n.direction());if(m!=null&&hittable.test(m.id))initial.add(m);
                }
                if(initial.isEmpty())continue;
                var waves=new ArrayList<List<Mob>>();
                for(var g:SdbSectorReader.waveGroups(c,src.stage,src.sector)){
                    var choices=g.entries().stream().filter(e->e.rate()>0&&mob(e.npcId(),e.position(),null)!=null&&hittable.test(e.npcId())).toList();
                    if(choices.isEmpty())continue;
                    double sum=choices.stream().mapToDouble(SdbSectorReader.WaveEntry::rate).sum();
                    for(int j=0;j<Math.min(64,Math.max(1,g.repeatCount()));j++){
                        double n=rng.nextDouble(sum);var selected=choices.getLast();
                        for(var e:choices)if((n-=e.rate())<0){selected=e;break;}
                        waves.add(List.of(mob(selected.npcId(),selected.position(),null)));
                    }
                }
                var gates=SdbSectorReader.gates(c,row);float[] pos=null;
                try(PreparedStatement q=c.prepareStatement("SELECT SectorCenterPosition,SectorRebirthPosition FROM Sector WHERE row_id=?")){
                    q.setLong(1,row);try(var rs=q.executeQuery()){if(rs.next()){
                        var center=SdbSectorReader.parseVec(rs.getString(1));var start=SdbSectorReader.parseVec(rs.getString(2));
                        if(start!=null&&start.length>=2)pos=new float[]{(float)start[0],center!=null&&center.length==3?(float)center[1]:0,(float)start[start.length-1]};
                        else if(center!=null&&center.length==3)pos=new float[]{(float)center[0],(float)center[1],(float)center[2]};
                    }}
                }
                if(pos!=null)all.add(new Room(src,List.copyOf(initial),List.copyOf(waves),List.copyOf(gates),pos));
            }
        }catch(SQLException e){throw new IllegalStateException("Cannot project tower",e);}
        var through=all.stream().filter(r->!r.gates.isEmpty()).toList();if(through.isEmpty())throw new IllegalStateException("No usable tower geometry");
        var route=new ArrayList<Room>();var bag=new ArrayList<>(through);
        for(int i=0;i<fs.size()-1;i++){if(bag.isEmpty())bag.addAll(through);route.add(bag.remove(rng.nextInt(bag.size())));}
        route.add(all.get(rng.nextInt(all.size())));return new ChaosTower(fs,route,p.level,p);
    }
    private static Mob mob(String id,String pos,String facing){
        if(NpcClassifier.kindOf(id)!=NpcClassifier.Kind.HOSTILE)return null;
        double[] p=SdbSectorReader.parseVec(pos),d=SdbSectorReader.parseVec(facing);
        if(p==null||p.length<2)return null;
        return new Mob(id,p[0],p[p.length-1],d!=null?d[0]:0,d!=null?d[d.length-1]:0);
    }
}
