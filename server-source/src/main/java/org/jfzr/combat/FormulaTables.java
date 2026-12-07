package org.jfzr.combat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/** Loads numeric declarations, never executes arbitrary scripts. Shared values are immutable. */
public final class FormulaTables {
    private static final String NUM="([-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][-+]?\\d+)?)";
    private static final Pattern NPC=Pattern.compile("^\\s*NpcStatus\\[\"(\\w+)\"\\](?:\\[(?:\"(\\w+)\"|(\\d+))\\])?(?:\\.(\\w+))?\\s*=\\s*"+NUM+"\\s*;");
    private static final Pattern SCALAR=Pattern.compile("^\\s*(\\w+)(?:\\[(\\d+)\\])?\\s*=\\s*"+NUM+"\\s*;");
    private static final Map<Path,FormulaTables> CACHE=new HashMap<>();
    private final Map<String,Double> npc, required;
    private final Map<String,Map<String,Double>> difficulties;
    final NativeNpcModifiers modifiers;
    private FormulaTables(Path root,Map<String,Double> n,Map<String,Double> r,Map<String,Map<String,Double>> d){
        modifiers=new NativeNpcModifiers(root);
        npc=Map.copyOf(n);required=Map.copyOf(r);difficulties=Map.copyOf(d);
    }
    public static synchronized FormulaTables load(Path root){
        Path key=root.toAbsolutePath().normalize();
        return CACHE.computeIfAbsent(key,FormulaTables::read);
    }
    private static FormulaTables read(Path root){
        Path f=root.resolve("Common/Script/Formula");
        try{
            Map<String,Double> n=new HashMap<>(), r=new HashMap<>();
            for(String line:Files.readAllLines(f.resolve("NpcStatus.lua"),StandardCharsets.ISO_8859_1)){
                Matcher m=NPC.matcher(line);
                if(m.find())n.put(key(m.group(1),m.group(2),m.group(3),m.group(4)),Double.parseDouble(m.group(5)));
            }
            for(String line:Files.readAllLines(f.resolve("RequiredValueTable.lua"),StandardCharsets.ISO_8859_1)){
                Matcher m=SCALAR.matcher(line);
                if(m.find())r.put(key(m.group(1),m.group(2)),Double.parseDouble(m.group(3)));
            }
            if(!n.containsKey("MaxHp/1/Basis") || !r.containsKey("RequiredArmorList/1"))
                throw new IllegalArgumentException("Incomplete NPC/required value curves");
            var factory=DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
            var settings=(Element)factory.newDocumentBuilder().parse(root.resolve("Common/Database/Stage/StageDifficultySettings.xml").toFile()).getDocumentElement().getElementsByTagName("StageDifficultySettings").item(0);
            Map<String,Map<String,Double>> ds=new HashMap<>();
            for(Node node=settings.getFirstChild();node!=null;node=node.getNextSibling()){
                if(!(node instanceof Element e)||!e.getTagName().equals("item"))continue;
                String id=((Element)e.getElementsByTagName("Id").item(0)).getAttribute("value");
                Map<String,Double> rates=new HashMap<>();
                Element a=(Element)e.getElementsByTagName("StatusIncreaseRate").item(0);
                for(Node child=a.getFirstChild();child!=null;child=child.getNextSibling()){
                    if(!(child instanceof Element item)||!item.getTagName().equals("item"))continue;
                    String k=((Element)item.getElementsByTagName("key").item(0)).getAttribute("value");
                    String v=((Element)item.getElementsByTagName("value").item(0)).getAttribute("value");
                    double x=Double.parseDouble(v);
                    if(!Double.isFinite(x)||x<0)throw new IOException("Invalid difficulty factor: "+id+"/"+k);
                    rates.put(k,x);
                }
                ds.put(id,Map.copyOf(rates));
            }
            if(!ds.containsKey("NORMAL"))throw new IOException("Missing NORMAL difficulty configuration");
            return new FormulaTables(root,n,r,ds);
        }catch(Exception ex){throw new IllegalStateException("Cannot load combat data from configured local resource root",ex);}
    }
    private static String key(String...parts){
        StringJoiner s=new StringJoiner("/");for(String p:parts)if(p!=null)s.add(p);return s.toString();
    }
    private static double number(Map<String,Double> m,String k){
        Double v=m.get(k);if(v==null || !Double.isFinite(v))throw new IllegalArgumentException("Missing combat data: "+k);return v;
    }
    public double npc(String stat,int level,String role,String rank){
        String lev=Integer.toString(level);
        String rate=switch(rank){case "ELITE"->"EliteRate";case "NAMED"->"NamedRate";case "CHAMPION"->"ChampionRate";case "BOSS"->"BossRate";default->null;};
        double value;
        if(stat.equals("MaxHp"))value=number(npc,key(stat,lev,"Basis"));
        else if(npc.containsKey(key(stat,lev)))value=number(npc,key(stat,lev));
        else value=number(npc,key(stat,"Basis"))+(level-1)*number(npc,key(stat,"Increment"));
        value*=number(npc,key(stat,role));
        if(rate!=null)value*=number(npc,stat.equals("MaxHp")?key(stat,lev,rate):key(stat,rate));
        return value;
    }
    public double factor(String difficulty,String stat){
        Map<String,Double> factors=difficulties.get(difficulty);
        if(factors==null)throw new IllegalArgumentException("Unknown difficulty: "+difficulty);
        return factors.getOrDefault(stat,1d);
    }
    public double armorBasis(int level){return number(required,key("RequiredArmorList",Integer.toString(level)));}
    public double rating(String kind,double rating,int opposingLevel){
        double threshold=number(required,key("Required"+kind+"List",Integer.toString(opposingLevel)));
        if(threshold<=0)throw new IllegalArgumentException("Invalid threshold");
        double v=number(required,kind+"_BaseProbability")+(rating/threshold-1)*number(required,kind+"_DeltaPerValueDiff");
        return Math.clamp(v,number(required,kind+"_Min"),number(required,kind+"_Max"));
    }
}
