package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

/**
 * Test-only administrative rehearsal. There is no caller-specified path, external service,
 * production account, or arbitrary SQL. The live jar doesn't contain this class.
 */
public final class AdminConsoleLab implements AutoCloseable, AdminControlPlane.Rehearsal {
    private static final String PLAYERS="SELECT g.id,g.name,g.level,g.gold,a.cash_point,v.vip_step,"
            +"f.fatigue,f.mute_until FROM game_character g JOIN account a ON a.id=g.account_id "
            +"JOIN character_vip v ON v.character_id=g.id JOIN p9_fixture f ON f.id=g.id ORDER BY g.id";
    private static final String MAIL="SELECT id,owner,milestone,title,message,sent_at,gold,item,quantity,"
            +"is_read,claimed,deleted FROM track2_mail ORDER BY id";
    private static final String LOG="SELECT revision,at,actor,event,previous,digest FROM p9_admin_audit_log";
    private final Path dir;
    private final Database db;
    private final AdminControlPlane api;
    private record Snapshot(List<Map<String,Object>> players,List<Map<String,Object>> mail,String digest){}
    private final LinkedHashMap<String,Snapshot> points=new LinkedHashMap<>();
    public AdminConsoleLab(Map<String,char[]> secrets)throws Exception{
        dir=Files.createTempDirectory("p9-offline-rehearsal-");
        var file=Files.createFile(dir.resolve("isolated.db"));
        db=new Database(file.toString());
        try{
            db.applySchema();org.jfzr.data.EquipmentMigration.apply(db);
            try(var c=db.open()){seed(c);}
            try(var guard=new org.jfzr.data.SaveGuardianService(file,2)){guard.snapshot();}
            var score=new org.jfzr.fairplay.FairPlayEnforcementEngine(
                    org.jfzr.fairplay.FairPlayEnforcementEngine.Policy.standard());
            var warm=org.jfzr.fairplay.CombatConsistencyValidator.damage(124,100);
            org.jfzr.fairplay.SessionObservations.add(db,score.assess(1,220,warm));
            var event=org.jfzr.fairplay.CombatConsistencyValidator.damage(141,100);
            org.jfzr.fairplay.SessionObservations.add(db,score.assess(1,1000,event));
            api=new AdminControlPlane(db,new SessionManager(),0,secrets,this);
        }catch(Exception ex){db.close();throw ex;}
    }
    public int port(){return api.port();}
    private static void seed(Connection c)throws Exception{
        check(scalar(c,"SELECT count(*) FROM account")==0,"not_empty");
        update(c,"CREATE TABLE p9_fixture(id INTEGER PRIMARY KEY,fatigue INTEGER,mute_until INTEGER)");
        update(c,"CREATE TABLE p9_admin_audit_log(revision INTEGER PRIMARY KEY,at,actor,event,previous,digest)");
        for(String op:List.of("UPDATE","DELETE")){
            update(c,"CREATE TRIGGER protect_"+op+" BEFORE "+op+" ON p9_admin_audit_log "
                    +"BEGIN SELECT RAISE(ABORT,'append-only'); END");
        }
        for(int i=1;i<=2;i++){
            update(c,"INSERT INTO account(id,login,cash_point) VALUES(?,?,0)",i,"isolated-"+i);
            update(c,"INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold) "
                    +"VALUES(?,?,0,?,15,3,1080)",i,i,i==1?"Jade":"Cobalt");
            update(c,"INSERT INTO character_vip(character_id) VALUES(?)",i);
            update(c,"INSERT INTO p9_fixture VALUES(?,150,0)",i);
        }
    }
    private static void ensure(Connection c)throws Exception{
        check(scalar(c,"SELECT count(*) FROM p9_fixture")==2,"wrong_fixture");
        check(scalar(c,"SELECT count(*) FROM account WHERE login IN ('isolated-1','isolated-2')")==2,"fixture");
    }
    private static String hash(long rev,long at,String who,String event,String prev)throws Exception{
        return sha(json(List.of(rev,at,who,event,prev)));
    }
    private static long revision(Connection c)throws Exception{
        return scalar(c,"SELECT coalesce(max(revision),0) FROM p9_admin_audit_log");
    }
    private static String chain(Connection c)throws Exception{
        String prev="0".repeat(64);long n=0;
        for(var row:rows(c,LOG+" ORDER BY revision")){
            long stamp=((Number)row.get("at")).longValue();
            check(((Number)row.get("revision")).longValue()==++n && row.get("previous").equals(prev),"log_gap");
            prev=hash(n,stamp,(String)row.get("actor"),(String)row.get("event"),prev);
            check(row.get("digest").equals(prev),"log_digest");
        }
        return prev;
    }
    private static void log(Connection c,long rev,String actor,String event)throws Exception{
        String prev=chain(c);long at=now();
        update(c,"INSERT INTO p9_admin_audit_log VALUES(?,?,?,?,?,?)",rev,at,actor,event,prev,hash(rev,at,actor,event,prev));
    }
    private static Snapshot image(Connection c)throws Exception{
        var p=rows(c,PLAYERS);var m=rows(c,MAIL);
        return new Snapshot(p,m,sha(json(List.of(p,m))));
    }
    private static void set(Connection c,long id,long level,long gold,long cash,long vip,long fatigue)throws Exception{
        check(update(c,"UPDATE game_character SET level=?,gold=? WHERE id=?",level,gold,id)==1,"owner");
        update(c,"UPDATE account SET cash_point=? WHERE id=(SELECT account_id FROM game_character WHERE id=?)",cash,id);
        update(c,"UPDATE character_vip SET vip_step=? WHERE character_id=?",vip,id);
        update(c,"UPDATE p9_fixture SET fatigue=? WHERE id=?",fatigue,id);
    }
    private static void restore(Connection c,Snapshot point)throws Exception{
        check(point!=null && point.digest.equals(sha(json(List.of(point.players,point.mail)))),"snapshot");
        for(var row:point.players){
            long id=(int)row.get("id");
            set(c,id,(int)row.get("level"),(int)row.get("gold"),(int)row.get("cash_point"),
                    (int)row.get("vip_step"),(int)row.get("fatigue"));
            update(c,"UPDATE p9_fixture SET mute_until=? WHERE id=?",row.get("mute_until"),id);
        }
        update(c,"DELETE FROM track2_mail WHERE owner IN (1,2)");
        for(var row:point.mail){
            update(c,"INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,"
                    +"is_read,claimed,deleted) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",row.values().toArray());
        }
        check(image(c).digest.equals(point.digest),"restore_digest");
    }
    private static long integer(Map<String,String> m,String k,int min,int max){
        check(m.containsKey(k),"missing");return number(m,k,min,max);
    }
    private static long owner(Map<String,String> m){return integer(m,"owner",1,2);}
    private static void change(Connection c,String op,Map<String,String> m,long rev)throws Exception{
        switch(op){
            case "edit" -> set(c,owner(m),integer(m,"level",1,75),integer(m,"gold",0,1_000_000_000),
                    integer(m,"points",0,1_000_000),integer(m,"vip",1,10),integer(m,"fatigue",0,999));
            case "mute" -> {
                long s=integer(m,"seconds",0,3600);
                update(c,"UPDATE p9_fixture SET mute_until=? WHERE id=?",s==0?0:now()+s,owner(m));
            }
            case "mail" -> {
                String item=text(m,"item",48);
                check(Set.of("Potion","Event_Bind_EnhanceStone").contains(item),"catalog");
                update(c,"INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) "
                        +"VALUES(?,?,'演练奖励','仅限隔离测试角色',?,0,?,?)",owner(m),-rev,now(),item,integer(m,"qty",1,99));
            }
            case "recall" -> check(update(c,"UPDATE track2_mail SET deleted=1 WHERE owner=? AND id=? "
                    +"AND claimed=0 AND deleted=0 AND milestone<0",owner(m),integer(m,"mail",1,1000000))==1,"unavailable");
            default -> throw new IllegalArgumentException("unknown");
        }
    }
    private Map<String,Object> view(Connection c)throws Exception{
        var state=image(c);
        return Map.of("revision",revision(c),"players",state.players,"mail",state.mail,
                "digest",state.digest,"points",List.copyOf(points.keySet()),"chain",chain(c),
                "audit",rows(c,LOG+" ORDER BY revision DESC LIMIT 50"));
    }
    @Override public synchronized Object run(SqliteWriteBatchEngine engine,AdminAuth.Login user,
                                              Map<String,String> args,boolean post)throws Exception{
        if(user.role()!=AdminAuth.Role.SUPER_ADMIN)throw new AdminAuth.Denied(403);
        if(!post)return engine.read(this::view);
        String op=text(args,"action",12);
        Snapshot created=engine.write(true,c->{
            ensure(c);long rev=integer(args,"revision",0,10000);
            check(revision(c)==rev && rev<10000,"stale");
            var before=image(c);
            if(op.equals("restore"))restore(c,points.get(text(args,"point",64)));
            else if(!op.equals("save"))change(c,op,args,rev+1);
            log(c,rev+1,user.user(),op+" "+before.digest+" -> "+image(c).digest);
            return op.equals("save")?before:null;
        });
        if(created!=null){
            points.put(created.digest,created);
            if(points.size()>16)points.remove(points.keySet().iterator().next());
        }
        return engine.read(this::view);
    }
    public void close()throws Exception{
        try{api.close();}finally{db.close();}
        for(String suffix:List.of("-wal","-shm",""))Files.deleteIfExists(dir.resolve("isolated.db"+suffix));
        var guard=dir.resolve("isolated.db.guard");
        if(Files.isDirectory(guard,LinkOption.NOFOLLOW_LINKS)){
            try(var paths=Files.list(guard)){
                for(var p:paths.toList()){
                    var name=p.getFileName().toString();
                    if(name.equals("single.lock") || name.matches("[0-9a-f]{64}[.]blk")
                            || name.matches("[0-9]{16}-[a-f0-9]{64}[.]idx"))Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(guard);
        }
        Files.deleteIfExists(dir);
    }
}
