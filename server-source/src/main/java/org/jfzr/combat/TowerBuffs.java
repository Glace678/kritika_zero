package org.jfzr.combat;

import java.nio.file.Path;
import java.util.*;
import org.w3c.dom.Element;

/** Tower choices are drawn once per earned floor. Never consume a client-supplied delta or buff id. */
final class TowerBuffs {
    private record Effect(Map<String,Double> values,double seconds){}
    private final Map<Integer,List<String>> pools=new HashMap<>();
    private final Map<String,Effect> effects=new HashMap<>();
    private static Map<String,String> pairs(Element parent){
        Map<String,String> pairs=new HashMap<>();
        for(var e:CombatXml.children(parent,"item"))pairs.put(CombatXml.val(e,"key"),CombatXml.val(e,"value"));
        return pairs;
    }
    TowerBuffs(Path root,Element cfg) throws Exception{
        for(var p:CombatXml.children(CombatXml.child(cfg,"SelectBuffListOnFloor"),"item")){
            List<String> ids=CombatXml.children(CombatXml.child(p,"value"),"item").stream().map(x->x.getAttribute("value")).toList();
            if(!ids.isEmpty())pools.put(Integer.parseInt(CombatXml.val(p,"key")),ids);
        }
        Map<String,Element> defs=new HashMap<>();
        var db=root.resolve("Common/Database");
        for(var e:items(CombatXml.load(db.resolve("Buff/StageBuff.xml"))))defs.put(CombatXml.val(e,"Id"),e);
        Map<String,Element> deltas=new HashMap<>();
        for(var e:items(CombatXml.load(db.resolve("StatusDeltaInfo.xml"))))deltas.put(CombatXml.val(e,"Id"),e);
        for(var p:CombatXml.children(CombatXml.child(cfg,"BuffTable"),"item")){
            if(!CombatXml.val(p,"ConditionFunc").isBlank()||Double.parseDouble(CombatXml.val(p,"StartTime"))!=0)continue;
            String id=CombatXml.val(p,"BuffId"),lv=CombatXml.val(p,"Level");
            var def=defs.get(id);if(def==null)continue;
            var info=CombatXml.children(CombatXml.child(def,"Levels"),"item").stream().filter(a->lv.equals(CombatXml.val(a,"Level"))).findFirst();
            if(info.isEmpty())continue;
            var source=deltas.get(CombatXml.val(def,"StatusDeltaInfoId"));Map<String,Double> add=new TreeMap<>();
            if(source!=null&&"BUFF_LEVEL_ADD".equals(CombatXml.val(source,"StatusDeltaType"))){
                String prefix=pairs(CombatXml.child(source,"StringParams")).get(lv);
                if(prefix!=null&&!prefix.isBlank())pairs(CombatXml.child(source,"NumberParams")).forEach((k,v)->{
                    if(k.startsWith(prefix)&&k.length()>prefix.length())add.put(k.substring(prefix.length()),Double.parseDouble(v));
                });
            }else if("Buff_SetStatusDelta".equals(CombatXml.val(def,"StateId"))){
                var v=pairs(CombatXml.child(info.get(),"Params"));if(v.containsKey("StatusId")&&v.containsKey("StatusDeltaValue"))
                    add.put(v.get("StatusId"),Double.parseDouble(v.get("StatusDeltaValue")));
            }
            double sec=Double.parseDouble(CombatXml.val(p,"Duration"));
            if((sec==-1||sec>0)&&!add.isEmpty()&&add.values().stream().allMatch(Double::isFinite))effects.put(id,new Effect(Map.copyOf(add),sec));
        }
    }
    private static List<Element> items(Element root){
        List<Element> entries=new ArrayList<>();
        for(var n=root.getFirstChild();n!=null;n=n.getNextSibling())if(n instanceof Element e)entries.addAll(CombatXml.children(e,"item"));
        return entries;
    }
    boolean claim(int floor,Set<Integer> claimed,CombatModifiers mods,long now,java.util.random.RandomGenerator rng){
        var choices=pools.get(floor);if(choices==null||!claimed.add(floor))return false;
        String id=choices.get(rng.nextInt(choices.size()));var effect=effects.get(id);
        if(effect==null)return false; // Script-only states require their actual host, not an invented fixed bonus.
        mods.put(id,effect.values,effect.seconds<0?Long.MAX_VALUE:now+(long)(effect.seconds*1e9));return true;
    }
}
