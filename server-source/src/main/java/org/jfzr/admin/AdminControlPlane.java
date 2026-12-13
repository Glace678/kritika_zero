package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

/**
 * Local, opt-in, read-only console. No HTTP write APIs against character data.
 * Loopback, Host + Origin constraints, expiring signed HttpOnly cookie, CSRF on logout.
 */
public final class AdminControlPlane implements AutoCloseable {
    private static final Map<String,String> CONTENT=Map.of("/", "text/html; charset=utf-8",
            "/app.js","application/javascript","/app.css","text/css","/sw.js","application/javascript",
            "/manifest.webmanifest","application/manifest+json","/mark.svg","image/svg+xml");
    // Only the test source set implements this extension, with its own new isolated SQLite store.
    interface Rehearsal {
        Object run(SqliteWriteBatchEngine engine,AdminAuth.Login user,Map<String,String> input,boolean post)throws Exception;
    }
    private final Rehearsal fixture;
    private final LiveGmOperator gm;
    private final HttpServer server;
    private final SqliteWriteBatchEngine engine;
    private final AdminAuth auth;
    private final ConsoleData data;
    private final Cidr allowed;
    private final String bindHost;
    private final Semaphore inFlight=new Semaphore(48),streams=new Semaphore(12);
    private final ExecutorService tasks=Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean closed;
    public static AdminControlPlane configured(Database db,SessionManager sessions)throws Exception{
        return configured(db,sessions,null);
    }
    public static AdminControlPlane configured(Database db,SessionManager sessions,SqliteWriteBatchEngine observed)
            throws Exception{
        int port=Integer.getInteger("jfzr.p9.adminPort",0);
        if(port==0)return null;
        String bind=System.getProperty("jfzr.p9.adminBind","127.0.0.1").strip();
        boolean writes=Boolean.getBoolean("jfzr.p9.adminWrite");
        String allowCidr=System.getProperty("jfzr.p9.adminAllow",
                "127.0.0.1".equals(bind)?"127.0.0.1/32":"0.0.0.0/0").strip();
        check(port>=1024 && port<=65535,"port_range");
        check("127.0.0.1".equals(bind) || "0.0.0.0".equals(bind) || bind.matches("\\d+\\.\\d+\\.\\d+\\.\\d+"),"bind_host");
        var secrets=new HashMap<String,char[]>();
        for(String name:List.of("admin","operator","viewer")){
            var value=System.getenv("P9_"+name.toUpperCase(Locale.ROOT)+"_PASSWORD");
            if(value!=null)secrets.put(name,value.toCharArray());
        }
        if(secrets.isEmpty() && System.console()!=null){
            String temporary=AdminAuth.random(24);
            System.console().printf("Local %s console password (expires at stop): %s%n",
                    writes?"read-write GM":"read-only",temporary);
            secrets.put("admin",temporary.toCharArray());
        }
        return new AdminControlPlane(db,sessions,port,secrets,null,observed,writes,bind,allowCidr);
    }
    public AdminControlPlane(Database db,SessionManager sessions,int port,Map<String,char[]> secrets)throws Exception{
        this(db,sessions,port,secrets,null);
    }
    public AdminControlPlane(Database db,SessionManager sessions,int port,Map<String,char[]> secrets,boolean writes)throws Exception{
        this(db,sessions,port,secrets,null,null,writes,"127.0.0.1","127.0.0.1/32");
    }
    AdminControlPlane(Database db,SessionManager sessions,int port,Map<String,char[]> secrets,Rehearsal lab)throws Exception{
        this(db,sessions,port,secrets,lab,null,false,"127.0.0.1","127.0.0.1/32");
    }
    private AdminControlPlane(Database db,SessionManager sessions,int port,Map<String,char[]> secrets,Rehearsal lab,
                              SqliteWriteBatchEngine observed,boolean writes,String bind,String allowCidr)throws Exception{
        check(lab==null || port==0,"ephemeral_only");
        check(lab==null || !writes,"lab_or_live_only");
        fixture=lab;
        bindHost=bind;
        allowed="0.0.0.0/0".equals(allowCidr)?new Cidr(0,0):Cidr.parse(allowCidr);
        auth=new AdminAuth(secrets);
        engine=new SqliteWriteBatchEngine(db,8,3);
        gm=writes?new LiveGmOperator(db,sessions,engine):null;
        data=new ConsoleData(db,sessions,engine,observed,gm);
        try{
            server=HttpServer.create(new InetSocketAddress(bind,port),24);
            server.setExecutor(tasks);server.createContext("/",this::handle);server.start();
        }catch(Exception err){if(gm!=null)gm.close();engine.close();tasks.shutdownNow();throw err;}
    }
    public int port(){return server.getAddress().getPort();}
    private static Map<String,String> parse(String text){
        var result=new HashMap<String,String>();
        if(text==null || text.isBlank())return result;
        check(text.length()<=8192,"length");
        for(String s:text.split("&")){
            String[] pair=s.split("=",2);
            check(pair.length==2 && pair[0].matches("[a-zA-Z0-9_]{1,40}"),"form");
            check(result.putIfAbsent(pair[0],URLDecoder.decode(pair[1],UTF_8))==null,"duplicate");
        }
        return result;
    }
    private static Map<String,String> body(HttpExchange x)throws IOException{
        String type=x.getRequestHeaders().getFirst("Content-Type");
        check(type!=null && "application/x-www-form-urlencoded".equalsIgnoreCase(type.split(";")[0].strip()),"type");
        var bytes=x.getRequestBody().readNBytes(8193);check(bytes.length<=8192,"length");
        return parse(new String(bytes,UTF_8));
    }
    private static String cookie(HttpExchange x){
        for(String line:x.getRequestHeaders().getOrDefault("Cookie",List.of())){
            for(String part:line.split(";")){
                String piece=part.strip();if(piece.startsWith("P9="))return piece.substring(3);
            }
        }
        return null;
    }
    private static void reply(HttpExchange x,int status,Object obj)throws IOException{
        if(x.getResponseCode()!=-1)return;
        byte[] bytes=json(obj).getBytes(UTF_8);
        x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        x.sendResponseHeaders(status,bytes.length);x.getResponseBody().write(bytes);
    }
    private void handle(HttpExchange x)throws IOException{
        try(x){
            var h=x.getResponseHeaders();
            h.set("Cache-Control","private, no-store");h.set("X-Content-Type-Options","nosniff");
            h.set("X-Frame-Options","DENY");h.set("Referrer-Policy","no-referrer");
            h.set("Content-Security-Policy","default-src 'self'; frame-ancestors 'none'; "
                    +"base-uri 'none'; object-src 'none'; form-action 'self'");
            if(!inFlight.tryAcquire()){reply(x,429,Map.of("error","busy"));return;}
            try{dispatch(x);}
            catch(AdminAuth.Denied ex){reply(x,ex.status,Map.of("error","access_denied"));}
            catch(IllegalArgumentException ex){reply(x,400,Map.of("error","invalid_request"));}
            catch(Exception ex){reply(x,500,Map.of("error","unavailable"));}
            finally{inFlight.release();}
        }
    }
    private void dispatch(HttpExchange x)throws Exception{
        String addr=x.getRemoteAddress().getAddress().getHostAddress();
        var headers=x.getRequestHeaders();
        String host=headers.getFirst("Host"),origin=headers.getFirst("Origin");
        boolean hostOk="127.0.0.1".equals(bindHost)
                ? Set.of("127.0.0.1:"+port(),"localhost:"+port()).contains(host)
                : (host!=null && host.endsWith(":"+port()) && !host.contains("/") && !host.contains("@"));
        if(!allowed.contains(addr) || !hostOk
                || origin!=null && !origin.equals("http://"+host))throw new AdminAuth.Denied(403);
        String path=x.getRequestURI().getRawPath();boolean post=x.getRequestMethod().equals("POST");
        if(!post && !x.getRequestMethod().equals("GET"))throw new AdminAuth.Denied(405);
        if(!post && CONTENT.containsKey(path)){
            String name=path.equals("/")?"/index.html":path;
            try(var in=getClass().getResourceAsStream("/admin-console"+name)){
                if(in==null)throw new AdminAuth.Denied(404);
                byte[] bytes=in.readAllBytes();x.getResponseHeaders().set("Content-Type",CONTENT.get(path));
                x.sendResponseHeaders(200,bytes.length);x.getResponseBody().write(bytes);return;
            }
        }
        if(post && path.equals("/api/login")){
            var input=body(x);var id=auth.login(addr,text(input,"user",40),input.getOrDefault("password","").toCharArray());
            x.getResponseHeaders().set("Set-Cookie","P9="+id.token()+"; Path=/; SameSite=Strict; HttpOnly; Max-Age=1800");
            data.record(id.profile().user(),"login");profile(x,id.profile());return;
        }
        var token=cookie(x);var user=auth.validate(token,addr,headers.getFirst("X-P9-CSRF"),post);
        if(post && path.equals("/api/logout")){
            auth.logout(token);data.record(user.user(),"logout");
            x.getResponseHeaders().set("Set-Cookie","P9=; Max-Age=0; Path=/; SameSite=Strict; HttpOnly");
            reply(x,200,Map.of("ok",true));return;
        }
        if(fixture!=null && path.equals("/api/lab")){
            reply(x,200,fixture.run(engine,user,post?body(x):Map.of(),post));return;
        }
        if(post && gm!=null && path.equals("/api/gm")){
            var res=gm.execute(user,body(x));
            data.record(user.user(),"gm:"+res.getOrDefault("action","op"));
            reply(x,200,res);return;
        }
        if(post)throw new AdminAuth.Denied(403);
        switch(path){
            case "/api/session" -> profile(x,user);
            case "/api/events" -> stream(x,token,addr);
            case "/api/view" -> {
                var q=parse(x.getRequestURI().getRawQuery());var key=q.getOrDefault("view","live");
                var out=data.view(key,q,user.role());
                if(!key.equals("live") && !key.equals("audit"))data.record(user.user(),"view:"+key);
                reply(x,200,Map.of("rows",out,"at",now(),"view",key));
            }
            default -> throw new AdminAuth.Denied(404);
        }
    }
    private void profile(HttpExchange x,AdminAuth.Login login)throws IOException{
        String mode=fixture!=null?"isolated-fixture":(gm!=null?"read-write":"read-only");
        reply(x,200,Map.of("user",login.user(),"role",login.role(),"csrf",login.csrf(),
                "expires",login.expires(),"mode",mode));
    }
    private void stream(HttpExchange x,String token,String addr)throws Exception{
        if(!streams.tryAcquire())throw new AdminAuth.Denied(429);
        try{
            x.getResponseHeaders().set("Content-Type","text/event-stream; charset=utf-8");
            x.sendResponseHeaders(200,0);
            for(int i=0;i<300 && !closed;i++){
                var user=auth.validate(token,addr,null,false);
                var event=data.event(user.role());
                var line="data: "+json(event)+"\n\n";
                x.getResponseBody().write(line.getBytes(UTF_8));x.getResponseBody().flush();Thread.sleep(1500);
            }
        }finally{streams.release();}
    }
    @Override public void close()throws Exception{
        closed=true;server.stop(0);tasks.shutdownNow();tasks.awaitTermination(4,TimeUnit.SECONDS);
        if(gm!=null)gm.close();engine.close();
    }
}
