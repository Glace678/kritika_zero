package org.jfzr.economy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the four installed Lua data/formula files, not client prices or item IDs.
 * Only their side-effect-free language subset is supported: no load, IO, reflection,
 * iteration or external modules. ASTs and the initialized price tables are shared;
 * every evaluation has private function globals, locals, PRNG and operation budget. */
public final class SalvageFormulas {
    private static final class Chunk {
        final Map<String,Fn> localFns=new HashMap<>();
        final Map<String,Object> upvalues=new HashMap<>();
        void freeze(){for(var e:upvalues.entrySet())if(e.getValue() instanceof Map<?,?> map)e.setValue(Map.copyOf(map));}
    }
    private record Fn(List<String> args,List<Stmt> body,Chunk chunk) {}
    private interface Expr { Object run(Scope s); }
    private interface Stmt { Ret run(Scope s); }
    private record Ret(Object value) {}
    private static final Object NIL=new Object();
    private static final Pattern LEX=Pattern.compile(
        "--\\[\\[.*?\\]\\]|--[^\\r\\n]*|\\s+|[A-Za-z_][A-Za-z_0-9]*|\\d+(?:\\.\\d+)?|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|~=|==|<=|>=|\\.\\.|[-+*/%=.,;()\\[\\]{}<>]",Pattern.DOTALL);
    private static final List<String> SCRIPTS=List.of("PriceTable.lua","GetPrice.lua","GetDisassembleFee.lua","GetDisassembleOutputId.lua");
    private final Map<String,Fn> fn;
    private final Map<String,Object> initial;
    public SalvageFormulas(Path resource) throws IOException {
        Map<String,Fn> defs=new HashMap<>();List<Map.Entry<Chunk,List<Stmt>>> chunks=new ArrayList<>();
        for(String name:SCRIPTS){
            Path file=resource.resolve("Common/Script/Formula").resolve(name);
            if(Files.size(file)>1024*1024)throw new IOException("Salvage formula exceeds local size limit: "+name);
            String source=Files.readString(file, StandardCharsets.ISO_8859_1);
            if (source.startsWith("\u00ef\u00bb\u00bf")) source=source.substring(3);
            Chunk chunk=new Chunk();
            Parser p=new Parser(name,source,defs,chunk);chunks.add(Map.entry(chunk,p.block(Set.of("<eof>"),true)));
        }
        fn=Map.copyOf(defs);var env=new Env(fn,new HashMap<>(),null);
        for(var entry:chunks){
            Chunk chunk=entry.getKey();
            block(entry.getValue(),new Scope(env,null,chunk,chunk.upvalues));
            chunk.freeze();
        }
        Map<String,Object> freeze=new HashMap<>();
        env.globals.forEach((k,v)->freeze.put(k,v instanceof Map<?,?> map ? Map.copyOf(map):v));initial=Map.copyOf(freeze);
        for(String key:List.of("GetSellPrice","GetDisassembleFee","GetDisassembleOutputId"))
            if(!fn.containsKey(key))throw new IllegalArgumentException("Installed salvage formula is missing "+key);
    }
    /** Execute the installed pure price function, preserving its level/grade branches. */
    public double equipmentPrice(int level,String grade){
        var env=new Env(fn,new HashMap<>(initial),null);
        double price=num(env.call("GetSellPrice",List.of((double)level,grade,"EQUIPMENT")));
        if(!Double.isFinite(price)||price<0)throw new IllegalArgumentException("Invalid equipment price");
        return price;
    }
    public record Quote(String outputKey,int fee) {}
    public Quote quote(String item,int level,String grade,String tab,String part,RandomGenerator rng){
        Objects.requireNonNull(rng);
        Env env=new Env(fn,new HashMap<>(initial),rng);
        Object amount=env.call("GetDisassembleFee",List.of(item,(double)level,grade));
        Object key=env.call("GetDisassembleOutputId",List.of(item,(double)level,grade,tab,part));
        double f=num(amount);if(!Double.isFinite(f)||f<0||f>Integer.MAX_VALUE||!(key instanceof String k)||k.isBlank()||k.length()>240)
            throw new IllegalArgumentException("Unsupported local salvage rule");
        return new Quote(k,Math.max(1,(int)Math.floor(f)));
    }
    private static final class Env{
        final Map<String,Fn> f;final Map<String,Object> globals;final RandomGenerator rng;int budget=25000,depth;
        Env(Map<String,Fn> f,Map<String,Object> globals,RandomGenerator rng){this.f=f;this.globals=globals;this.rng=rng;}
        void tick(){if(--budget<0)throw new IllegalArgumentException("Salvage formula operation limit");}
        Object call(String name,List<Object>a){return call(name,a,null);}
        Object call(String name,List<Object>a,Chunk callerChunk){
            tick();switch(name){
                case "Random": {if(rng==null||!a.isEmpty())throw new IllegalArgumentException("Invalid Random invocation");return rng.nextDouble();}
                case "math.max": return a.stream().mapToDouble(SalvageFormulas::num).max().orElseThrow();
                case "math.min": return a.stream().mapToDouble(SalvageFormulas::num).min().orElseThrow();
                case "math.floor": return Math.floor(num(a.get(0)));
                case "string.lower": return str(a.get(0)).toLowerCase(Locale.ROOT);
                case "string.upper": return str(a.get(0)).toUpperCase(Locale.ROOT);
                case "tonumber": {
                    if(a.size()!=1)throw new IllegalArgumentException("Unsupported tonumber invocation");
                    Object v=a.get(0);if(v instanceof Number n)return n.doubleValue();
                    if(v instanceof String s){try{double d=Double.parseDouble(s.trim());return Double.isFinite(d)?d:NIL;}catch(NumberFormatException ignored){return NIL;}}
                    return NIL;
                }
                case "tostring": {
                    if(a.size()!=1)throw new IllegalArgumentException("Unsupported tostring invocation");
                    Object v=a.get(0);if(v==NIL)return "nil";if(v instanceof Boolean b)return b.toString();return str(v);
                }
                case "string.find": {
                    String needle=str(a.get(1));
                    if(!needle.matches("[A-Za-z_0-9]*")||a.size()!=2)throw new IllegalArgumentException("Unsupported Lua search pattern");
                    int i=str(a.get(0)).indexOf(needle);return i==-1?NIL:(double)(i+1);
                }
            }
            Fn def=(callerChunk!=null&&callerChunk.localFns.containsKey(name))?callerChunk.localFns.get(name):f.get(name);
            if(def==null||depth>=32)throw new IllegalArgumentException("Unknown/recursive salvage formula: "+name);
            Scope sub=new Scope(this,null,def.chunk);for(int i=0;i<def.args.size();i++)sub.locals.put(def.args.get(i),i<a.size()?a.get(i):NIL);
            depth++;try{Ret v=block(def.body,sub);return v==null?NIL:v.value;}finally{depth--;}
        }
    }
    private static final class Scope{
        final Env e;final Scope parent;final Chunk chunk;final Map<String,Object> locals;
        Scope(Env e,Scope parent,Chunk chunk){this(e,parent,chunk,new HashMap<>());}
        Scope(Env e,Scope parent,Chunk chunk,Map<String,Object> locals){this.e=e;this.parent=parent;this.chunk=chunk;this.locals=locals;}
        Object get(String key){
            for(Scope s=this;s!=null;s=s.parent)if(s.locals.containsKey(key))return s.locals.get(key);
            if(chunk!=null&&chunk.upvalues.containsKey(key))return chunk.upvalues.get(key);
            return e.globals.getOrDefault(key,NIL);
        }
        void assign(String key,Object v){for(Scope s=this;s!=null;s=s.parent)if(s.locals.containsKey(key)){s.locals.put(key,v);return;}e.globals.put(key,v);}
    }
    private static Ret block(List<Stmt> body,Scope s){for(Stmt st:body){s.e.tick();Ret v=st.run(s);if(v!=null)return v;}return null;}
    private static boolean truth(Object v){return v!=NIL&&!Boolean.FALSE.equals(v);}
    private static double num(Object v){if(!(v instanceof Number n))throw new IllegalArgumentException("Missing numeric salvage rule");return n.doubleValue();}
    private static String str(Object v){if(v instanceof String s)return s;if(v instanceof Number n){double d=n.doubleValue();return (d==(long)d)?Long.toString((long)d):Double.toString(d);}throw new IllegalArgumentException("Expected formula string");}
    private static Object apply(String op,Object a,Object b){return switch(op){
        case "+"->num(a)+num(b);case "-"->num(a)-num(b);case "*"->num(a)*num(b);case "/"->num(a)/num(b);case "%"->num(a)-Math.floor(num(a)/num(b))*num(b);
        case ".."->str(a)+str(b);case "=="->Objects.equals(a,b);case "~="->!Objects.equals(a,b);case "<"->num(a)<num(b);case ">"->num(a)>num(b);case "<="->num(a)<=num(b);case ">="->num(a)>=num(b);default->throw new IllegalArgumentException(op);};}
    private static final class Parser{
        final List<String> words=new ArrayList<>();final String name;final Map<String,Fn> defs;final Chunk chunk;int at;
        Parser(String name,String src,Map<String,Fn> defs,Chunk chunk){
            this.name=name;this.defs=defs;this.chunk=chunk;Matcher m=LEX.matcher(src);int end=0;
            while(end<src.length()){
                m.region(end,src.length());if(!m.lookingAt())throw new IllegalArgumentException(name+": unsupported token at "+end);
                String t=m.group();if(!t.isBlank()&&!t.startsWith("--"))words.add(t);end=m.end();
            }words.add("<eof>");
        }
        String t(){return words.get(at);}
        String take(){String s=t();if(s.equals("<eof>"))throw error("unexpected end");at++;return s;}
        boolean accept(String k){if(t().equals(k)){take();return true;}return false;}
        void expect(String k){if(!accept(k))throw error("expected "+k);}
        String id(){if(!t().matches("[A-Za-z_][A-Za-z_0-9]*"))throw error("expected name");return take();}
        RuntimeException error(String why){return new IllegalArgumentException(name+" at token "+at+" ("+t()+"): "+why);}
        List<Stmt> block(Set<String>end,boolean top){
            List<Stmt> result=new ArrayList<>();
            while(!end.contains(t())){
                if(accept(";"))continue;
                boolean localFn=t().equals("local")&&at+1<words.size()&&words.get(at+1).equals("function");
                if(localFn)take();
                if(accept("function")){
                    if(!top)throw error("no nested definitions");String key=id();expect("(");List<String>args=new ArrayList<>();
                    if(!t().equals(")")){do{args.add(id());}while(accept(","));}expect(")");List<Stmt>b=block(Set.of("end"),false);expect("end");
                    Map<String,Fn> target=localFn?chunk.localFns:defs;
                    if(target.putIfAbsent(key,new Fn(List.copyOf(args),b,chunk))!=null)throw error("duplicate function");continue;
                }
                if(accept("if")){
                    List<Expr> conds=new ArrayList<>();List<List<Stmt>> arms=new ArrayList<>();
                    do{conds.add(expr(0));expect("then");arms.add(block(Set.of("elseif","else","end"),false));}while(accept("elseif"));
                    List<Stmt> tail=accept("else")?block(Set.of("end"),false):List.of();expect("end");
                    result.add(s->{for(int i=0;i<conds.size();i++)if(truth(conds.get(i).run(s)))return SalvageFormulas.block(arms.get(i),new Scope(s.e,s,s.chunk));return SalvageFormulas.block(tail,new Scope(s.e,s,s.chunk));});continue;
                }
                if(accept("return")){Expr v=expr(0);result.add(s->new Ret(v.run(s)));continue;}
                boolean local=accept("local");String key=id();Expr ix=null;
                if(accept("[")){if(!top)throw error("mutable global tables in a function are disallowed");ix=expr(0);expect("]");}expect("=");Expr val=expr(0),index=ix;
                result.add(s->{Object v=val.run(s);if(index!=null){
                    @SuppressWarnings("unchecked") var tab=(Map<Object,Object>)s.get(key);tab.put(index.run(s),v);
                }else if(local)s.locals.put(key,v);else s.assign(key,v);return null;});
            }return List.copyOf(result);
        }
        static int prec(String op){return switch(op){case "or"->1;case "and"->2;case "==","~=","<",">","<=",">="->3;case ".."->4;case "+","-"->5;case "*","/","%"->6;default->-1;};}
        Expr expr(int min){
            Expr n;String start=t();if(accept("-")){Expr v=expr(7);n=s->-num(v.run(s));}else if(accept("not")){Expr v=expr(7);n=s->!truth(v.run(s));}
            else if(accept("(")){n=expr(0);expect(")");}
            else if(accept("{")){
                List<Map.Entry<String,Expr>> entries=new ArrayList<>();
                if(!t().equals("}")){do{String key=id();expect("=");entries.add(Map.entry(key,expr(0)));}while(accept(",")&&!t().equals("}"));}
                expect("}");
                n=s->{Map<Object,Object> map=new HashMap<>();for(var entry:entries)map.put(entry.getKey(),entry.getValue().run(s));return map;};
            }
            else if(start.startsWith("\"")||start.startsWith("'")){String val=take().substring(1,start.length()-1);if(val.contains("\\"))throw error("escaped formula literal unsupported");n=s->val;}
            else if(Character.isDigit(start.charAt(0))){double v=Double.parseDouble(take());n=s->v;}
            else if(accept("nil"))n=s->NIL;else if(accept("true"))n=s->true;else if(accept("false"))n=s->false;
            else{String base=id();if(accept("."))base+="."+id();String key=base;if(accept("(")){List<Expr>args=new ArrayList<>();if(!t().equals(")")){do{args.add(expr(0));}while(accept(","));}expect(")");n=s->{List<Object>a=new ArrayList<>();for(Expr x:args)a.add(x.run(s));return s.e.call(key,a,s.chunk);};}else n=s->s.get(key);}
            while(accept("[")){Expr old=n,k=expr(0);expect("]");n=s->{Object table=old.run(s);if(!(table instanceof Map<?,?>m))throw new IllegalArgumentException("Missing Lua table");Object val=m.get(k.run(s));return val==null?NIL:val;};}
            while(prec(t())>=min){String op=take();Expr l=n,r=expr(prec(op)+(op.equals("..")?0:1));n=s->{s.e.tick();Object a=l.run(s);if(op.equals("or"))return truth(a)?a:r.run(s);if(op.equals("and"))return truth(a)?r.run(s):a;return apply(op,a,r.run(s));};}return n;
        }
    }
}
