package org.jfzr.economy;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.w3c.dom.Element;
import static org.jfzr.economy.SdbEconomyXml.*;

/** Immutable source tables; owner, price, current state and material balances checked under one reservation. */
public final class RepairAndOptionService {
    public record Gear(long id,String item,String part,String grade,int level,double max,double current,String worn){}
    public record Repair(long wallet,int fee,List<Gear> repaired){}
    public record Identification(long wallet,long instance,String worn,Map<String,Double> rolls,List<RewardInventory.Removed> consumed){}
    private record Stat(String id,double lo,double hi,double weight){}
    private record Pool(Range level,Range slots,List<Stat> stats,boolean extraTypes){}
    private record Cost(Range level,int gold,Map<String,Integer> mats){}
    private final Database db;
    private final SalvageFormulas prices;
    private final double rate,weaponWear,armorWear,accessoryWear;
    private final Map<String,List<Pool>> pools=new HashMap<>();
    private final Map<String,List<Cost>> costs=new HashMap<>();
    private static final String SOURCE="p3:SDB-identify";
    public RepairAndOptionService(Database db,Path resource)throws Exception {
        this.db=db;prices=new SalvageFormulas(resource);
        Path root=resource.resolve("Common/Database");var gen=only(read(root,"GeneralInfo_CN.xml"));
        rate=positiveField(gen,"RepairFeeRateOfEquipmentPrice");weaponWear=positiveField(gen,"WeaponDurabilityDecreasePerHit");
        armorWear=positiveField(gen,"ArmorDurabilityDecreasePerHit");accessoryWear=positiveField(gen,"AccessoryDurabilityDecreasePerHit");
        for(var f:kids(only(read(root,"IdentifyOptionList.xml")),"item")){
            for(var part:kids(only(read(root,file(f))),"item"))for(String kind:List.of("OptionDetails","GoodOptionDetails")){
                String key=value(part,"EquipPart")+"|"+value(part,"Grade")+"|"+kind;
                // Specialized equipment/categories must never accidentally select the generic pool.
                if(!value(part,"EquipCategory").isBlank()||!value(part,"Id").isBlank())continue;
                for(var detail:kids(child(part,kind),"item")){
                    var stats=new ArrayList<Stat>();boolean special=false;var keys=new HashSet<String>();
                    for(var x:kids(child(detail,"Statuses"),"item")){
                        if(!"ADD".equals(value(x,"IncreaseType"))){special=true;continue;}
                        String id=value(x,"Id");if(id.isBlank()||!keys.add(id)){special=true;continue;}
                        var pair=pair(value(x,"ValueRange"));double w=Double.parseDouble(value(x,"Probability"));
                        if(w>0&&Double.isFinite(w))stats.add(new Stat(id,pair[0],pair[1],w));else if(w!=0)throw new IllegalArgumentException("Invalid option weight");
                    }
                    for(String field:List.of("EventOptionCountRange","MasteryStatusCountRange")){
                        String n=value(detail,field);if(!n.isBlank()&&ints(n).hi()>0)special=true;
                    }
                    pools.computeIfAbsent(key,k->new ArrayList<>()).add(new Pool(ints(value(detail,"LevelRange")),ints(value(detail,"StatusCountRange")),List.copyOf(stats),special));
                }
            }
        }
        var identify=child(only(read(root,"Item/IdentifyUnsealCostInfo.xml")),"IdentifyCost");
        for(var c:kids(identify,"item")){
            if(!"IDENTIFY".equals(value(c,"CostType")))continue;
            var mats=new LinkedHashMap<String,Integer>();for(var e:kids(child(c,"Materials"),"item"))mats.merge(value(e,"key"),positive(value(e,"value")),Math::addExact);
            int gold=Integer.parseInt(value(c,"Gold"));if(gold<0)throw new IllegalArgumentException("Negative cost");
            costs.computeIfAbsent(value(c,"Grade"),k->new ArrayList<>()).add(new Cost(ints(value(c,"LevelRange")),gold,Map.copyOf(mats)));
        }
    }
    private static double positiveField(Element root,String k){var list=root.getElementsByTagName(k);if(list.getLength()!=1)throw new IllegalArgumentException("Missing/ambiguous "+k);
        double x=Double.parseDouble(((Element)list.item(0)).getAttribute("value"));if(x<0||!Double.isFinite(x))throw new IllegalArgumentException("Invalid "+k);return x;}
    public int repairFee(Gear g){
        if(!(g.max>0)||!Double.isFinite(g.max)||!Double.isFinite(g.current)||g.current<0||g.current>g.max)throw new IllegalArgumentException("Invalid durability");
        double fee=Math.ceil(prices.equipmentPrice(g.level,g.grade)*rate*((g.max-g.current)/g.max));
        if(!(fee>=0&&fee<=Integer.MAX_VALUE))throw new IllegalArgumentException("Invalid repair fee");return (int)fee;
    }
    private static final String GEAR="""
        SELECT v.id,v.item_id,i.EquipInfo_EquipPart,v.grade,CAST(i.ItemLevel AS INTEGER),CAST(i.EquipInfo_MaxDurability AS REAL),v.durability,e.slot
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
        LEFT JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id
        WHERE v.character_id=? AND v.stack_count=1 AND ((e.slot IS NOT NULL AND v.equipped=1) OR (e.slot IS NULL AND v.equipped=0 AND v.slot_index>=0))
        AND i.InventoryTab='EQUIPMENT_TAB' AND COALESCE(i.EquipInfo_EquipPart,'')<>'' """;
    private static Gear gear(ResultSet r)throws SQLException{return new Gear(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),r.getDouble(6),r.getDouble(7),r.getString(8));}
    private static Gear one(Connection c,long owner,long instance)throws SQLException{
        try(var q=c.prepareStatement(GEAR+" AND v.id=?")){q.setLong(1,owner);q.setLong(2,instance);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("Not owned equipment");var g=gear(r);if(r.next())throw new IllegalArgumentException("Ambiguous equipment");return g;}}
    }
    public enum Wear { WEAPON_HIT, ARMOR_HIT, ACCESSORY_HIT }
    /** Server gameplay hook only. Never accepts client wear amounts, not exposed as a packet. */
    public double wear(long owner,long instance,Wear event)throws Exception{
        return EconomyTransaction.write(db,c->{var g=one(c,owner,instance);if(g.worn==null)throw new IllegalArgumentException("Not worn");
            boolean weapon=g.part.equals("MAIN_WEAPON"),accessory=Set.of("NECKLACE","EARRING","RING").contains(g.part);
            if(event!=(weapon?Wear.WEAPON_HIT:accessory?Wear.ACCESSORY_HIT:Wear.ARMOR_HIT))throw new IllegalArgumentException("Invalid wear event");
            repairFee(g);double next=Math.max(0,g.current-switch(event){case WEAPON_HIT->weaponWear;case ARMOR_HIT->armorWear;case ACCESSORY_HIT->accessoryWear;});
            EconomyTransaction.change(c,"UPDATE character_inventory SET durability=? WHERE id=? AND character_id=?",next,instance,owner);return next;});
    }
    public Repair repair(long owner,Long selected)throws Exception{
        return repairScope(owner,selected,false);
    }
    /** Repairs ALL worn and bag equipment (0xD1E1 IsEquipmentRepair == 0). */
    public Repair repairAll(long owner)throws Exception{
        return repairScope(owner,null,true);
    }
    private Repair repairScope(long owner,Long selected,boolean includeBag)throws Exception{
        return EconomyTransaction.write(db,c->{var items=new ArrayList<Gear>();
            if(selected!=null){items.add(one(c,owner,selected));}
            else{
                String filter=includeBag
                    ? " AND CAST(i.EquipInfo_MaxDurability AS REAL)>0 ORDER BY v.id"
                    : " AND e.slot IS NOT NULL AND CAST(i.EquipInfo_MaxDurability AS REAL)>0 ORDER BY v.id";
                try(var q=c.prepareStatement(GEAR+filter)){q.setLong(1,owner);try(var r=q.executeQuery()){while(r.next())items.add(gear(r));}}
            }
            var changed=new ArrayList<Gear>();int fee=0;for(var g:items){fee=Math.addExact(fee,repairFee(g));if(g.current<g.max)changed.add(g);}
            long wallet=EconomyTransaction.gold(c,owner,-(long)fee);
            for(var g:changed)if(EconomyTransaction.change(c,"UPDATE character_inventory SET durability=? WHERE id=? AND character_id=? AND durability=?",g.max,g.id,owner,g.current)!=1)throw new SQLException("Repair target changed");
            return new Repair(wallet,fee,List.copyOf(changed));});
    }
    /** Only the server selects the seed. Stable list order and SplittableRandom make a saved seed reproducible. */
    static Map<String,Double> roll(Pool p,long seed){
        if(p.extraTypes||p.slots.hi()>p.stats.size())throw new IllegalArgumentException("Unverified non-status option family");
        var rng=new SplittableRandom(seed);int n=rng.nextInt(p.slots.lo(),p.slots.hi()+1);var remaining=new ArrayList<>(p.stats);var roll=new LinkedHashMap<String,Double>();
        for(int i=0;i<n;i++){double total=0;for(var s:remaining)total+=s.weight;double draw=rng.nextDouble(total);int pick=remaining.size()-1;
            for(int j=0;j<remaining.size();j++){draw-=remaining.get(j).weight;if(draw<0){pick=j;break;}}
            var s=remaining.remove(pick);double v=s.lo==s.hi?s.lo:rng.nextDouble(s.lo,s.hi);roll.put(s.id,v);}
        return Collections.unmodifiableMap(roll);
    }
    private static <T>T unique(List<T> values){if(values.size()!=1)throw new IllegalArgumentException("Absent or ambiguous option rule");return values.get(0);}
    public Identification identify(long owner,long instance,Long catalyst,long seed)throws Exception{
        return identify(owner,instance,null,null,catalyst,seed);
    }
    public Identification identifyBag(long owner,int tab,int slot,long seed)throws Exception{
        if(tab<0||slot<0)throw new IllegalArgumentException("Invalid bag location");
        return identify(owner,0L,tab,slot,null,seed);
    }
    private Identification identify(long owner,long instance,Integer tab,Integer slot,Long catalyst,long seed)throws Exception{
        return EconomyTransaction.write(db,c->{
            long target=instance;
            if(tab!=null)try(var q=c.prepareStatement("SELECT id FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0")){
                q.setLong(1,owner);q.setInt(2,tab);q.setInt(3,slot);try(var r=q.executeQuery()){
                    if(!r.next())throw new IllegalArgumentException("No equipment in bag position");target=r.getLong(1);
                    if(r.next())throw new IllegalArgumentException("Ambiguous bag location");}}
            Gear g=one(c,owner,target);boolean good=catalyst!=null;
            String flag,known;Map<String,Double> base=new HashMap<>();try(var q=c.prepareStatement("""
               SELECT i.EquipInfo_Identified,v.option_choice,i.EquipInfo_Status_key,i.EquipInfo_Status_value,d.attack_power,
                      i.EquipInfo_SpecificIdentifyTableId FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id
               LEFT JOIN item_detail d ON d.equip_id=i.row_id WHERE v.character_id=? AND v.id=?""")){
               q.setLong(1,owner);q.setLong(2,g.id);try(var r=q.executeQuery()){r.next();flag=r.getString(1);known=r.getString(2);
                   if(r.getString(6)!=null&&!r.getString(6).isBlank())throw new IllegalArgumentException("Special identify table");
                   if(r.getString(3)!=null){String[] k=r.getString(3).split("\\|"),v=r.getString(4).split("\\|");if(k.length!=v.length)throw new IllegalArgumentException("Invalid base stats");for(int i=0;i<k.length;i++)base.put(k[i].trim(),Double.parseDouble(v[i].trim()));}
                   if(r.getObject(5) instanceof Number n)base.put("AttackPower",n.doubleValue());}}
            boolean marked=SOURCE.equals(known)||"true".equalsIgnoreCase(flag);
            if((known!=null&&!known.isBlank()&&!SOURCE.equals(known))||marked!=good)throw new IllegalArgumentException("Wrong identify state");
            String kind=good?"GoodOptionDetails":"OptionDetails";var pool=unique(pools.getOrDefault(g.part+"|"+g.grade+"|"+kind,List.of()).stream().filter(p->p.level.has(g.level)).toList());
            var rolled=roll(pool,seed);var consumed=new ArrayList<RewardInventory.Removed>();int fee=0;
            if(good){
                // Only the unrestricted single consumable family: no paid locks, choices, pet tables, or level-restricted variants.
                try(var q=c.prepareStatement("""
                  SELECT v.id,v.stack_count,v.item_id,v.slot_index,v.tab,v.item_row_id,v.option_choice FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id
                  WHERE v.id=? AND v.character_id=? AND v.equipped=0 AND v.slot_index>=0 AND v.stack_count>0 AND i.UsableInfo_UseEffect='REIDENTIFY_ALL_GOOD'
                    AND i.UsableInfo_Params_key='TargetItemType' AND i.UsableInfo_Params_value='ALL'
                    AND replace(i.UsableInfo_TargetLimitGrade,' ','')='(0,0)' AND replace(i.UsableInfo_TargetLimitItemLevel,' ','')='(0,0)'
                    AND replace(i.UsableInfo_LimitLevel,' ','')='(0,0)'""")){
                    q.setLong(1,catalyst);q.setLong(2,owner);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("Missing eligible reforge catalyst");
                       var before=new org.jfzr.feature.FeatureDb.InvRow(r.getLong(1),r.getInt(4),r.getInt(5),r.getLong(6),r.getString(3),r.getInt(2),false,r.getString(7));
                       var after=before.count()==1?null:new org.jfzr.feature.FeatureDb.InvRow(before.id(),before.slot(),before.tab(),before.itemRowId(),before.itemId(),before.count()-1,false,before.optionChoice());
                       EconomyTransaction.change(c,after==null?"DELETE FROM character_inventory WHERE id=? AND character_id=?":"UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=?",catalyst,owner);consumed.add(new RewardInventory.Removed(before,after));}}
            }else{var cost=unique(costs.getOrDefault(g.grade,List.of()).stream().filter(x->x.level.has(g.level)).toList());fee=cost.gold;
                for(var e:cost.mats.entrySet())consumed.addAll(RewardInventory.remove(c,owner,e.getKey(),e.getValue()));}
            long wallet=EconomyTransaction.gold(c,owner,-(long)fee);
            EconomyTransaction.change(c,"DELETE FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND source=?",g.id,SOURCE);
            for(var e:rolled.entrySet()){
                double factor=1;try(var q=c.prepareStatement("SELECT factor FROM equipment_level_status WHERE level=? AND status_key=?")){
                    q.setInt(1,g.level);q.setString(2,e.getKey());try(var r=q.executeQuery()){if(r.next())factor=r.getDouble(1);else if(e.getKey().equals("AttackPower"))try(var a=c.prepareStatement("SELECT attack_power FROM item_status_by_level WHERE level=?")){a.setInt(1,g.level);try(var z=a.executeQuery()){if(z.next())factor=z.getDouble(1);}}}}
                double finalValue=(base.getOrDefault(e.getKey(),0d)+e.getValue())*factor;
                if(!Double.isFinite(finalValue))throw new IllegalArgumentException("Invalid resolved status");
                // Do not replace a status owned by an independent subsystem; the transaction rolls back on conflict.
                EconomyTransaction.change(c,"INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS',?,?,?)",g.id,e.getKey(),finalValue,SOURCE);
            }
            EconomyTransaction.change(c,"UPDATE character_inventory SET option_choice=? WHERE id=? AND character_id=?",SOURCE,g.id,owner);
            return new Identification(wallet,g.id,g.worn,rolled,List.copyOf(consumed));
        });
    }
}
