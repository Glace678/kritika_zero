import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;
import org.jfzr.admin.*;
import org.jfzr.data.Database;
import org.jfzr.session.*;

/** Runs exclusively on a newly created temporary SQLite file and an ephemeral localhost listener. */
public final class AdminControlPlaneRegression {
    private static final String[] VIEWS={"live","players","characters","world","fairplay","audit","backups","tuning","patches"};
    private static final String TEST_PASSWORD=UUID.randomUUID().toString();
    private static final HttpClient CLIENT=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private static URI base;
    private static int assertions;
    private record Account(String cookie,String csrf){}
    private static void check(boolean ok,String text){
        if(!ok)throw new AssertionError(text);assertions++;
    }
    private static HttpRequest.Builder request(String path,Account a){
        var b=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(6));
        if(a!=null)b.header("Cookie",a.cookie);
        return b;
    }
    private static HttpResponse<String> get(String path,Account a,int status)throws Exception{
        var resp=CLIENT.send(request(path,a).GET().build(),HttpResponse.BodyHandlers.ofString());
        check(resp.statusCode()==status,path+" expected "+status+" got "+resp.statusCode());return resp;
    }
    private static HttpResponse<String> post(String path,Account a,String body,int status)throws Exception{
        var b=request(path,a).header("Content-Type","application/x-www-form-urlencoded");
        if(a!=null)b.header("X-P9-CSRF",a.csrf);
        var resp=CLIENT.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
        check(resp.statusCode()==status,path+" expected "+status+" got "+resp.statusCode());return resp;
    }
    private static Account login(String name,String role)throws Exception{
        var res=post("/api/login",null,"user="+name+"&password="+TEST_PASSWORD,200);
        String token=res.headers().firstValue("Set-Cookie").orElseThrow();
        check(token.contains("HttpOnly") && token.contains("SameSite=Strict"),"cookie attributes");
        check(res.body().contains(role) && !res.body().contains(TEST_PASSWORD),"role");
        Matcher csrf=Pattern.compile("\"csrf\":\"([^\"]+)\"").matcher(res.body());
        check(csrf.find() && csrf.group(1).length()==32,"csrf");return new Account(token.split(";")[0],csrf.group(1));
    }
    private static void boundedTimeline(Database db)throws Exception{
        var scorer=new org.jfzr.fairplay.FairPlayEnforcementEngine(
                org.jfzr.fairplay.FairPlayEnforcementEngine.Policy.standard());
        for(int n=0;n<104;n++){
            var ev=org.jfzr.fairplay.CombatConsistencyValidator.damage(141+n,100);
            org.jfzr.fairplay.SessionObservations.add(db,scorer.assess(1,1000+n,ev));
        }
        var list=org.jfzr.fairplay.SessionObservations.list(db);
        check(list.size()==100 && org.jfzr.fairplay.SessionObservations.revision(db)==104,"bounded");
        String parent=null;
        for(var row:list){
            var fields=new LinkedHashMap<>(row);
            String hash=(String)fields.remove("digest");
            check(hash.equals(AdminSupport.sha(AdminSupport.json(fields))),"recompute");
            if(parent!=null)check(parent.equals(hash),"no gap");
            parent=(String)row.get("previous");
        }
        check(!"0".repeat(64).equals(parent),"window is not whole history");
    }
    private static void browser()throws Exception{
        for(String path:new String[]{"/","/app.js","/app.css","/sw.js","/manifest.webmanifest","/mark.svg"}){
            var res=get(path,null,200);
            check(res.headers().firstValue("Content-Security-Policy").orElseThrow().contains("frame-ancestors 'none'"),path);
            check(!res.body().isEmpty() && !res.body().contains(TEST_PASSWORD),path);
        }
        for(String v:VIEWS)get("/api/view?view="+v,null,401);
        var viewer=login("viewer","VIEWER");
        var operator=login("operator","GM_OPERATOR");
        var admin=login("admin","SUPER_ADMIN");
        for(String v:VIEWS){
            boolean allowed=Set.of("live","world","tuning","patches").contains(v);
            var path="/api/view?view="+v;get(path,viewer,allowed?200:403);
            for(var a:List.of(operator,admin)){
                var res=get(path,a,200);
                check(res.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"),"no cache");
                check(res.body().contains("\"rows\":") && !res.body().contains(TEST_PASSWORD),v);
            }
        }
        get("/api/lab",admin,404);post("/api/lab",admin,"action=save&revision=0",403);
        String p="/api/view?view=";
        check(get(p+"characters&q=Jade",operator,200).body().contains("Jade"),"search");
        check(get(p+"characters&q=Yew",admin,200).body().contains("\"rows\":[]"),"no match");
        String index=get(p+"backups",admin,200).body();
        var id=Pattern.compile("[0-9]{16}-[0-9a-f]{64}[.]idx").matcher(index);
        check(id.find(),"disposable SaveGuardian test index");
        String audit=p+"inspect&manifest="+id.group();
        get(audit,viewer,403);get(audit,operator,403);
        String received=get(audit,admin,200).body();
        check(received.contains("\"payloadVerified\":true") && field(received,"sha256").length()==64,"full digest");
        get(p+"inspect&manifest=missing",admin,400);
        check(get(p+"inventory&id=1",admin,200).body().contains("Potion"),"inventory");
        get(p+"inventory&id=1",viewer,403);get(p+"inventory&id=0",admin,400);
        get(p+"inventory&id=1&id=1",admin,400);get(p+"not_a_view",admin,404);
        try(var in=CLIENT.send(request("/api/events",admin).GET().build(),HttpResponse.BodyHandlers.ofLines()).body()){
            String event=in.findFirst().orElseThrow();
            check(event.startsWith("data: {") && event.contains("signalRevision"),"SSE invalidation");
            check(!event.contains("owner") && !event.contains("digest"),"SSE no actor data");
        }
        try(var in=CLIENT.send(request("/api/events",viewer).GET().build(),HttpResponse.BodyHandlers.ofLines()).body()){
            check(!in.findFirst().orElseThrow().contains("signalRevision"),"operator-only invalidation");
        }
        for(var a:List.of(viewer,operator,admin)){
            post("/api/action",a,"action=readonly",403);
            post("/api/logout",new Account(a.cookie,""),"",403);
            get("/api/session",a,200);post("/api/logout",a,"",200);get("/api/session",a,401);
        }
        post("/api/login",null,"user=viewer&password=incorrect",401);
        post("/api/login",null,"user=viewer&password=incorrect",429);
    }
    private static String field(String json,String key){
        var p=Pattern.compile("\""+key+"\":\"([a-f0-9]{64})\"").matcher(json);
        check(p.find(),key);return p.group(1);
    }
    private static String command(Account a,int revision,String args,int code)throws Exception{
        return post("/api/lab",a,"revision="+revision+"&action="+args,code).body();
    }
    private static void rehearsal(String[] args)throws Exception{
        var secrets=new HashMap<String,char[]>();
        for(var n:List.of("admin","operator","viewer"))secrets.put(n,TEST_PASSWORD.toCharArray());
        try(var lab=new AdminConsoleLab(secrets)){
            base=URI.create("http://127.0.0.1:"+lab.port());
            if(args.length>0 && args[0].equals("--lab")){
                System.out.println("LOCAL_QA "+base+" "+TEST_PASSWORD);System.out.flush();System.in.read();return;
            }
            get("/api/lab",null,401);
            for(String n:List.of("viewer","operator")){
                var user=login(n,n.equals("viewer")?"VIEWER":"GM_OPERATOR");
                get("/api/lab",user,403);command(user,0,"save",403);
            }
            var a=login("admin","SUPER_ADMIN");
            check(get("/api/session",a,200).body().contains("isolated-fixture"),"explicit isolation");
            command(new Account(a.cookie,""),0,"save",403);
            var saved=command(a,0,"save",200);
            var point=Pattern.compile("\"points\":\\[\"([a-f0-9]{64})\"").matcher(saved).results().findFirst().orElseThrow().group(1);
            check(saved.contains("\"points\":[\""+point+"\""),"first snapshot digest");
            command(a,0,"save",400);
            String edit="edit&owner=1&gold=9292&level=52&points=333&vip=6&fatigue=70";
            for(String invalid:List.of("vip=6","gold=9292","fatigue=70","level=52","points=333","owner=1")){
                command(a,1,edit.replace(invalid,invalid.split("=")[0]+"=-10"),400);
            }
            String changed=command(a,1,edit,200);
            for(String field:List.of("gold\":9292","level\":52","cash_point\":333","vip_step\":6","fatigue\":70")){
                check(changed.contains(field),field);
            }
            check(changed.contains("Cobalt") && changed.contains("\"gold\":1080"),"second role untouched");
            command(a,2,"mail&item=Invalid&owner=1&qty=1",400);
            String reward="mail&item=Potion&qty=8&owner=1";
            var first=command(a,2,reward,200);
            check(first.contains("Potion") && first.contains("\"quantity\":8"),"reward delivered");
            command(a,2,reward,400);command(a,3,"recall&mail=1&owner=2",400);
            var receipt=command(a,3,"save",200);
            var savedMail=Pattern.compile("\"points\":\\[\"[a-f0-9]{64}\",\"([a-f0-9]{64})\"").matcher(receipt);
            check(savedMail.find(),"second point");
            String old=command(a,4,"recall&mail=1&owner=1",200);
            check(old.contains("\"deleted\":1"),"recalled");
            command(a,5,"recall&mail=1&owner=1",400);
            check(command(a,5,"mute&owner=1&seconds=90",200).matches(".*\"mute_until\":[1-9][0-9]{9}.*"),"mute status");
            command(a,6,"mute&owner=1&seconds=0",200);
            command(a,7,"restore&point="+"f".repeat(64),400);
            var again=command(a,7,"restore&point="+savedMail.group(1),200);
            check(again.contains("Potion") && again.contains("\"deleted\":0"),"restore mail");
            var restored=command(a,8,"restore&point="+point,200);
            check(restored.contains("\"mail\":[]") && restored.contains("\"revision\":9"),"no mail");
            check(restored.contains("\"gold\":1080") && restored.contains("\"points\":[\""+point+"\""),"pre-edit data");
            check(restored.contains("\"digest\":\""+point+"\""),"original digest");
            check(!field(restored,"chain").equals(field(saved,"chain")),"audit not rolled back");
            post("/api/logout",a,"",200);get("/api/lab",a,401);
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0 && args[0].equals("--lab")){rehearsal(args);return;}
        var dir=Files.createTempDirectory("p9-console-");
        try(var db=new Database(dir.resolve("fixture.db").toString())){
            try(var c=db.open();var s=c.createStatement()){
                s.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,class_id,level,exp,gold,delete_at)");
                s.execute("INSERT INTO game_character VALUES(1,'Jade',3,15,827,1080,NULL)");
                s.execute("CREATE TABLE character_inventory(id,character_id,slot_index,item_id,stack_count,equipped,enhance_level)");
                s.execute("INSERT INTO character_inventory VALUES(1,1,0,'Potion',2,0,0)");
            }
            var secrets=new HashMap<String,char[]>();
            for(var n:List.of("admin","operator","viewer"))secrets.put(n,TEST_PASSWORD.toCharArray());
            try(var guard=new org.jfzr.data.SaveGuardianService(db.file(),2)){
                Path seal=guard.snapshot();
                String block=Files.readAllLines(seal).getFirst();
                Path path=seal.resolveSibling(block+".blk");
                var original=Files.readAllBytes(path);
                var proof=org.jfzr.data.SaveGuardianService.inspect(db.file(),seal.getFileName().toString());
                check(proof.bytes()==original.length && proof.blocks()==1,"small fixture");
                Files.write(path,new byte[]{12});
                try{
                    org.jfzr.data.SaveGuardianService.inspect(db.file(),seal.getFileName().toString());
                    throw new AssertionError("bad test-only chunk was accepted");
                }catch(IllegalArgumentException expected){assertions++;}
                finally{Files.write(path,original);}
            }
            var sessions=new SessionManager();
            try(var api=new AdminControlPlane(db,sessions,0,secrets)){
                base=URI.create("http://127.0.0.1:"+api.port());
                if(args.length>0 && args[0].equals("--preview")){
                    var scorer=new org.jfzr.fairplay.FairPlayEnforcementEngine(
                            org.jfzr.fairplay.FairPlayEnforcementEngine.Policy.standard());
                    var event=org.jfzr.fairplay.CombatConsistencyValidator.damage(141,100);
                    org.jfzr.fairplay.SessionObservations.add(db,scorer.assess(1,1000,event));
                    System.out.println("LOCAL_QA "+base+" "+TEST_PASSWORD);System.out.flush();System.in.read();
                }else {boundedTimeline(db);browser();}
                try(var c=db.open()){check(AdminSupport.scalar(c,"SELECT gold FROM game_character WHERE id=1")==1080,"unchanged");}
            }
        }
        int readOnly=assertions;
        if(args.length==0)rehearsal(args);
        System.out.println("{\"offlineOnlyAssertions\":"+(assertions-readOnly)+"}");
        System.out.println("{\"httpReadOnlyAssertions\":"+readOnly+",\"writesEnabled\":false}");
    }
}
