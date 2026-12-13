package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.data.Database;
import org.jfzr.session.*;

/** This surface reads bounded projections only. No selectable SQL, secrets, or raw packet data. */
final class ConsoleData {
    private final Database db;
    private final SessionManager sessions;
    private final SqliteWriteBatchEngine sql,observed;
    private final LiveGmOperator gm;
    private final Semaphore verifying=new Semaphore(1);
    private final Deque<Map<String,Object>> history=new ArrayDeque<>();
    private final Map<Session,long[]> prior=new IdentityHashMap<>();
    private long sequence,lastTime;
    private String previous="0".repeat(64);
    private Map<String,Object> metrics=Map.of();
    ConsoleData(Database db,SessionManager sessions,SqliteWriteBatchEngine sql,SqliteWriteBatchEngine gameplay,LiveGmOperator gm){
        this.observed=gameplay==null?sql:gameplay;
        this.db=db;this.sessions=sessions;this.sql=sql;this.gm=gm;
    }
    synchronized void record(String actor,String action)throws Exception{
        var row=new LinkedHashMap<String,Object>();
        row.put("id",++sequence);row.put("time",now());row.put("actor",actor);row.put("event",action);
        row.put("previous",previous);previous=sha(json(row));row.put("digest",previous);
        if(history.size()==500)history.removeLast();
        history.addFirst(row);
    }
    private static long rss(){
        Path proc=Path.of("/proc/self/status");
        if(Files.isReadable(proc)){
            try(var lines=Files.lines(proc)){
                return lines.filter(x->x.startsWith("VmRSS:")).mapToLong(x->Long.parseLong(x.split("\\s+")[1])/1024)
                        .findFirst().orElse(-1);
            }catch(Exception ex){return -1;}
        }
        // Windows fallback: report JVM committed heap + non-heap footprint in MiB
        var mem=ManagementFactory.getMemoryMXBean();
        long committed=Math.max(0,mem.getHeapMemoryUsage().getCommitted())
                +Math.max(0,mem.getNonHeapMemoryUsage().getCommitted());
        return committed>>20;
    }
    synchronized Map<String,Object> sample(){
        long at=System.nanoTime();
        if(lastTime>0 && at-lastTime<800_000_000)return metrics;
        double seconds=Math.max(.1,(at-lastTime)*1e-9);
        long rx=0,tx=0,frames=0;
        var online=sessions.byStage(Stage.GAME);
        prior.keySet().retainAll(online);
        for(var p:online){
            long[] values={p.receivedBytes(),p.sentBytes(),p.receivedFrames()};
            var old=prior.put(p,values);
            if(old!=null){rx+=values[0]-old[0];tx+=values[1]-old[1];frames+=values[2]-old[2];}
        }
        Runtime rt=Runtime.getRuntime();
        var m=new LinkedHashMap<String,Object>();
        m.put("online",online.stream().filter(s->s.characterId()>0).count());
        m.put("connections",sessions.size());m.put("heapMiB",(rt.totalMemory()-rt.freeMemory())>>20);
        m.put("rssMiB",rss());m.put("queue",observed.queued());
        m.put("commits",observed.commits());m.put("errors",observed.errors());
        m.put("queueScope",observed==sql?"console":"p9-gameplay");
        m.put("rxPerSec",Math.round(rx/seconds));m.put("txPerSec",Math.round(tx/seconds));
        m.put("framesPerSec",Math.round(frames/seconds));m.put("uptime",ManagementFactory.getRuntimeMXBean().getUptime()/1000);
        lastTime=at;metrics=m;return m;
    }
    Map<String,Object> event(AdminAuth.Role role){
        var payload=new LinkedHashMap<>(sample());
        if(role!=AdminAuth.Role.VIEWER)
            payload.put("signalRevision",org.jfzr.fairplay.SessionObservations.revision(db));
        return payload;
    }
    private List<Map<String,Object>> online(boolean world)throws Exception{
        var out=new ArrayList<Map<String,Object>>();
        for(var s:sessions.byStage(Stage.GAME)){
            if(s.characterId()<=0 || out.size()>=200)continue;
            var r=new LinkedHashMap<String,Object>();
            r.put("id",s.characterId());r.put("stage",Objects.toString(s.currentStage(),"village"));
            if(world)r.put("frames",s.receivedFrames());
            else{
                r.put("account_id",s.accountId());
                var details=sql.read(c->rows(c,"SELECT name,class_id,level FROM game_character WHERE id=?",s.characterId()));
                if(!details.isEmpty())r.putAll(details.getFirst());
                r.put("rx",s.receivedBytes());r.put("tx",s.sentBytes());
            }
            out.add(r);
        }
        return out;
    }
    private List<Map<String,Object>> backups()throws Exception{
        var dir=db.file().resolveSibling(db.file().getFileName()+".guard");
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))return List.of();
        try(var files=Files.list(dir)){
            var out=new ArrayList<Map<String,Object>>();
            for(var p:files.filter(x->x.toString().endsWith(".idx")).sorted(Comparator.reverseOrder()).limit(256).toList()){
                if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS) || Files.size(p)>16_777_216)continue;
                var name=p.getFileName().toString();
                if(!name.matches("\\d{16}-[0-9a-f]{64}\\.idx"))continue;
                String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
                out.add(Map.of("manifest",name,"indexVerified",name.endsWith(hash+".idx"),"size",Files.size(p)));
            }
            return out;
        }
    }
    List<?> view(String key,Map<String,String> query,AdminAuth.Role role)throws Exception{
        if(role==AdminAuth.Role.VIEWER && !Set.of("live","world","tuning","patches").contains(key))
            throw new AdminAuth.Denied(403);
        return switch(key){
            case "live" -> List.of(sample());
            case "world","players" -> online(key.equals("world"));
            case "characters" -> {
                String search=query.getOrDefault("q","").strip();
                check(search.length()<=60,"search_too_long");
                yield sql.read(c->rows(c,"SELECT id,name,class_id,level,exp,gold FROM game_character "
                        +"WHERE delete_at IS NULL AND (instr(name,?)>0 OR CAST(id AS TEXT)=?) ORDER BY id LIMIT 100",
                        search,search));
            }
            case "inventory" -> {
                long id=number(query,"id",1,Integer.MAX_VALUE);
                yield sql.read(c->rows(c,"SELECT id,slot_index,item_id,stack_count,equipped,enhance_level "
                        +"FROM character_inventory WHERE character_id=? ORDER BY equipped DESC,slot_index LIMIT 256",id));
            }
            case "tuning" -> ServerTuning.DEFAULT.keySet().stream().sorted()
                    .map(k->Map.of("key",k,"default",ServerTuning.factor(db,k))).toList();
            case "audit" -> {
                if(gm!=null)yield gm.recentAudit();
                synchronized(this){yield List.copyOf(history);}
            }
            case "bans" -> gm!=null?gm.bans("true".equalsIgnoreCase(query.getOrDefault("active","false"))):
                    sql.read(c->scalar(c,"SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_bans'")==0
                            ?List.of():org.jfzr.fairplay.FairPlayBanStore.list(c,false));
            case "catalog" -> gm!=null?gm.searchCatalog(query.getOrDefault("q","")):List.of();
            case "mail" -> gm!=null?gm.recentMail(query.containsKey("owner")?number(query,"owner",0,Integer.MAX_VALUE):0):List.of();
            case "backups" -> backups();
            case "inspect" -> {
                if(role!=AdminAuth.Role.SUPER_ADMIN)throw new AdminAuth.Denied(403);
                if(!verifying.tryAcquire())throw new AdminAuth.Denied(429);
                try{
                    String name=text(query,"manifest",96);
                    var pass=org.jfzr.data.SaveGuardianService.inspect(db.file(),name);
                    yield List.of(Map.of("sha256",pass.sha256(),"blocks",pass.blocks(),
                            "bytes",pass.bytes(),"payloadVerified",true));
                }catch(java.io.IOException changed){
                    throw new IllegalArgumentException("snapshot_unavailable");
                }finally{verifying.release();}
            }
            case "fairplay" -> {
                var live=org.jfzr.fairplay.SessionObservations.list(db);
                if(!live.isEmpty())yield live;
                yield sql.read(c->scalar(c,"SELECT COUNT(*) FROM sqlite_master "
                    +"WHERE type='table' AND name='p9_fairplay_evidence'")==0?List.of():
                    rows(c,"SELECT id,at,owner,category,score,verdict,detail,digest FROM p9_fairplay_evidence "
                            +"ORDER BY id DESC LIMIT 100"));
            }
            case "patches" -> {
                String ref=System.getProperty("jfzr.p9.patchManifest","");
                if(ref.isEmpty())yield List.of();
                var file=Path.of(ref);check(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                        && Files.size(file)<=16_777_216,"manifest_unavailable");
                var hash=MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
                yield List.of(Map.of("manifest",file.getFileName().toString(),
                        "bytes",Files.size(file),"sha256",HexFormat.of().formatHex(hash)));
            }
            default -> throw new AdminAuth.Denied(404);
        };
    }
}
