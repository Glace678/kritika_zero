package org.jfzr.combat;
import java.nio.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.w3c.dom.Element;

/** Immutable definitions are shared; cooldowns, MP and the finite contact budget are not. */
public final class SkillCast {
    public record Definition(String id,int max,int hits,double rate,double growth,double mp,double cooldown,String element,String physical){
        public double rateAt(int level){if(level<1||level>max)throw new IllegalArgumentException("skill level");return (rate+(level-1)*growth)/100;}
    }
    public record Contact(double rate,String element,String physical,String skillId,long castId,int segment){
        public Contact(double rate,String element,String physical){this(rate,element,physical,"",0,0);}
    }
    private long castSequence;
    private static final Map<Path,Map<Integer,Definition>> CATALOG=new ConcurrentHashMap<>();
    private final Map<String,Long> ready=new HashMap<>();
    private double lastMp=Double.NaN;private int manaOwner;
    private List<Contact> contacts=List.of();private int next;private long until;
    public void clearWindow(){contacts=List.of();next=0;until=0;}
    public void reset(){ready.clear();clearWindow();}
    public Contact take(long now){return now<until&&next<contacts.size()?contacts.get(next++):null;}
    static Map<Integer,Definition> load(Path root){
        return CATALOG.computeIfAbsent(root.toAbsolutePath().normalize(),r->{
            Map<Integer,Definition> ds=new HashMap<>();Set<Integer> ambiguous=new HashSet<>();
            Path dir=r.resolve("Common/Database/Skill");if(!Files.isDirectory(dir))return Map.of();
            try(var paths=Files.walk(dir)){
              for(Path file:paths.filter(Files::isRegularFile).filter(p->p.toString().endsWith(".xml")).sorted().toList()){
                Element skills=CombatXml.child(CombatXml.load(file),"Skills");
                for(Element e:CombatXml.children(skills,"item")){
                  if(!"ACTIVE".equals(CombatXml.val(e,"SkillType")))continue;
                  Element d=CombatXml.child(e,"SkillDetailInfo");String id=CombatXml.val(e,"Id");if(id.isBlank()||d==null)continue;
                  try{
                    int n=Integer.parseInt(CombatXml.val(d,"AttackNum")),m=Integer.parseInt(CombatXml.val(d,"MaxLevel"));
                    double a=Double.parseDouble(CombatXml.val(d,"AttackPowerRate")),g=Double.parseDouble(CombatXml.val(d,"AttackPowerRatePerLevel")),
                      mp=Double.parseDouble(CombatXml.val(d,"ConsumeMp")),cd=Double.parseDouble(CombatXml.val(d,"Cooldown"));
                    if(m<1||n<1||n>256||!Double.isFinite(a+g+mp+cd)||a<=0||g<0||mp<0||cd<0)continue;
                    var def=new Definition(id,m,n,a,g,mp,cd,CombatXml.val(e,"ElementalAttribute").toUpperCase(Locale.ROOT),CombatXml.val(e,"PhysicalAttribute").toUpperCase(Locale.ROOT));
                    int h=ItemHash.of(id);var before=ds.putIfAbsent(h,def);if(before!=null&&!before.equals(def))ambiguous.add(h);
                  }catch(NumberFormatException ignored){/* absent or nonnumeric payload: no cast */}
                }
              }
            }catch(Exception e){throw new IllegalStateException("Cannot load local skill catalog",e);}
            ambiguous.forEach(ds::remove);return Map.copyOf(ds);
        });
    }
    private static boolean reject(String reason){if(Boolean.getBoolean("jfzr.castDiagnostics"))org.slf4j.LoggerFactory.getLogger(SkillCast.class).info("Skill request declined: {}",reason);return false;}
    private static final Map<Path,Map<String,List<Double>>> PROJECTILES=new ConcurrentHashMap<>();
    private static List<Path> projectileFiles(Path r, Path dir) throws Exception {
        Path manifest = r.resolve("Common/Database/ProjectileList.xml");
        if (Files.isRegularFile(manifest)) {
            Element list = CombatXml.child(CombatXml.load(manifest), "ProjectileList");
            List<Path> ordered = new ArrayList<>();
            Set<Path> seen = new LinkedHashSet<>();
            for (Element item : CombatXml.children(list, "item")) {
                if (!"resource".equals(item.getAttribute("type"))) continue;
                String raw = item.getAttribute("value");
                int bar = raw.indexOf('|');
                String rel = (bar >= 0 ? raw.substring(0, bar) : raw).trim();
                if (rel.startsWith("/Database/")) rel = rel.substring("/Database/".length());
                else if (rel.startsWith("/")) rel = rel.substring(1);
                if (rel.isEmpty()) continue;
                Path candidate = r.resolve("Common/Database").resolve(rel).normalize();
                if (Files.isRegularFile(candidate) && seen.add(candidate)) ordered.add(candidate);
            }
            if (!ordered.isEmpty()) return ordered;
        }
        try (var files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).filter(x -> x.toString().endsWith(".xml")).sorted().toList();
        }
    }
    private static List<Double> fromXml(Path root,String skill){
        var table=PROJECTILES.computeIfAbsent(root.toAbsolutePath().normalize(),r->{
            Path dir=r.resolve("Common/Database/Projectile");if(!Files.isDirectory(dir))return Map.of();
            Map<String,List<Double>> all=new HashMap<>();
            try{
                for(Path path:projectileFiles(r,dir)){
                    Element doc;
                    try { doc=CombatXml.load(path); }
                    catch (Exception malformed) {
                        org.slf4j.LoggerFactory.getLogger(SkillCast.class).debug("Skipping malformed projectile XML {}: {}", path.getFileName(), malformed.getMessage());
                        continue;
                    }
                    var items=doc.getElementsByTagName("item");
                    for(int i=0;i<items.getLength();i++){
                        var p=(Element)items.item(i);if(!p.getAttribute("type").endsWith("::Projectile")||CombatXml.val(p,"Id").isBlank())continue;
                        var ids=CombatXml.child(p,"SkillIds");if(ids==null)continue;
                        List<String> matched=new ArrayList<>();if(!ids.getAttribute("value").isBlank())matched.add(ids.getAttribute("value"));
                        for(var it:CombatXml.children(ids,"item"))matched.add(it.getAttribute("value"));
                        double v;try{v=Double.parseDouble(CombatXml.val(p,"AttackPowerRate"));}catch(NumberFormatException unknown){v=Double.NaN;}
                        for(String id:matched)if(!id.isBlank())all.computeIfAbsent(id,unused->new ArrayList<>()).add(v);
                    }
                }
            }catch(Exception e){throw new IllegalStateException("Cannot read configured projectiles",e);}
            all.replaceAll((k,v)->List.copyOf(v));return Map.copyOf(all);
        });return table.getOrDefault(skill,List.of());
    }
    /** Native writer (0x014a3e80): SkillHash(i32), Param(map<wstring,wstring>), SelectedSkillTabIndex(i16), MaxDt(f32).
     *  Parses non-empty Param maps (AoE/targeted skills) and Skill Tab 0..3 while still ignoring client MaxDt & numerical Params. */
    static Integer read(byte[] body){
        if(body==null||body.length<18||body.length>2048)return null;
        try{
            var r=new PacketReader(body);
            int id=(int)r.u32();
            if(r.u16()!=OpcodeHash.hash16("Param")||r.u16()!=OpcodeHash.hash16("associative_array"))return null;
            long count=r.u32();
            if(count>16||count*4>r.remaining())return null;
            for(int i=0;i<count;i++){
                QuestCodec.readString(r);
                QuestCodec.readString(r);
            }
            int skillTab=r.u16();
            if(skillTab>3)return null;
            float maxDt=Float.intBitsToFloat((int)r.u32());
            if(!Float.isFinite(maxDt))return null;
            int rem=r.remaining();
            if(rem==0)return id;
            if(rem==3){r.u8();if(r.u16()==0x55aa)return id;}
            return null;
        }catch(IndexOutOfBoundsException|IllegalArgumentException ex){
            return null;
        }
    }
    private static String named(String v){return v.isBlank()?"":v.substring(0,1)+v.substring(1).toLowerCase(Locale.ROOT);}
    public boolean start(Database db,Path root,Session s,byte[] body,long now) {
        if(s==null||s.villageEntry()||s.characterId()<=0||s.playerSerial()==0||s.combatPlayerHp()==0)return reject("dead or unbound actor");
        Integer hash=read(body);Definition d=hash==null?null:load(root).get(hash);if(d==null)return reject("unknown skill or unsupported wire shape");if(now<ready.getOrDefault(d.id,Long.MIN_VALUE))return reject("cooldown");
        int lv;List<Double> projectile=new ArrayList<>(fromXml(root,d.id));
        try(Connection c=db.open();PreparedStatement q=c.prepareStatement("SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")){
            q.setInt(1,s.characterId());q.setString(2,d.id);
            try(ResultSet rs=q.executeQuery()){if(!rs.next()||(lv=rs.getInt(1))<1||lv>d.max)return reject("not learned or invalid learned level");}
            // The shipped runtime subset has ProjectileList.xml but no Projectile/ XML files. Its SDB projection
            // retains source-file and declaration order. Only use a complete, unambiguous segment sequence.
            if(projectile.isEmpty())try(PreparedStatement q2=c.prepareStatement("SELECT AttackPowerRate FROM Projectile WHERE SkillIds=? AND AttackPowerRate IS NOT NULL ORDER BY src_file,CAST(_ordinal AS INTEGER),row_id LIMIT 257")){
                q2.setString(1,d.id);try(ResultSet rs=q2.executeQuery()){while(rs.next())projectile.add(rs.getDouble(1));}
            }
        }catch(SQLException e){throw new IllegalStateException("Cannot read learned skill",e);}
        double total=d.rateAt(lv),mp=s.combatPlayerMp(),maximum=s.actorStatusValues().getOrDefault("MaxMp",0d);
        if(!Double.isFinite(maximum)||maximum<=0||!Double.isFinite(mp))return reject("missing authoritative MaxMp");
        // A negative value is Session's uninitialized sentinel, not an empty mana pool.
        // Do not refill on an identity reprint/sector reload: retain the last observed debit.
        if(manaOwner!=s.characterId()){lastMp=Double.NaN;manaOwner=s.characterId();}
        if(mp<0)mp=Double.isNaN(lastMp)?maximum:lastMp;
        mp=Math.clamp(mp,0d,maximum);
        double cost=Math.ceil(d.mp<=1?d.mp*maximum:d.mp);if(cost>mp)return reject("insufficient MP "+mp+" < "+cost);
        long acceptedCast=++castSequence;
        var parts=new ArrayList<Contact>();boolean mapped=projectile.size()==d.hits&&projectile.stream().allMatch(x->Double.isFinite(x)&&x>0);
        // Skill rates are per segment in SDB; 75% and 125% projectiles retain their native relative power.
        for(int i=0;i<d.hits;i++)parts.add(new Contact(total*(mapped?projectile.get(i)/100:1),named(d.element),named(d.physical),d.id,acceptedCast,i));
        lastMp=mp-cost;s.combatPlayerMp(lastMp);contacts=List.copyOf(parts);next=0;
        long cd=(long)Math.ceil(d.cooldown*1e9);ready.put(d.id,now+cd);
        until=now+(long)(Math.clamp(d.hits*.3+.5,.8,6)*1e9);return true;
    }
}
