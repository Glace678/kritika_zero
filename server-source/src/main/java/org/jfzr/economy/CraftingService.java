package org.jfzr.economy;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.SdbEconomyXml.*;

/** The key is scoped to the canonical shop, never global or supplied as an output item. */
public final class CraftingService {
    public record Key(String shop,int id){}
    record Recipe(String output,int count,int gold,Range level,Range tier,Map<String,Integer> materials){}
    public record Result(long wallet,int fee,List<RewardInventory.Removed> consumed,List<FeatureDb.InventoryChange> grants){}
    private final Database db;
    private final Map<Key,Recipe> book;
    private final int maxCount;

    public CraftingService(Database db,Path resource)throws Exception{
        this.db=db;Path root=resource.resolve("Common/Database");var recipes=new LinkedHashMap<Key,Recipe>();
        var general=only(read(root,"GeneralInfo_CN.xml")).getElementsByTagName("MaxCraftAndBuyCount");
        if(general.getLength()!=1)throw new IllegalArgumentException("Missing/ambiguous grant limit");
        maxCount=positive(((org.w3c.dom.Element)general.item(0)).getAttribute("value"));
        for(var ref:kids(only(read(root,"ShopInfoList.xml")),"item")){
            for(var shop:kids(only(read(root,file(ref))),"item")){
                String shopId=value(shop,"Id");
                for(var entry:kids(child(shop,"CraftItems"),"item")){
                    var item=child(entry,"value");if(item==null||!item.getAttribute("type").equals("Apple::Sdb::ShopInfo::CraftItem"))throw new IllegalArgumentException("Invalid CraftItem");
                    if(!Set.of("OutputItemId","OutputItemStackCount","Order","RequiredItems","RequiredGold","RequiredLevelRange","RequiredTierAttackPowerRange").containsAll(kids(item,null).stream().map(e->e.getTagName()).toList()))throw new IllegalArgumentException("Unsupported crafting rule");
                    var mats=new LinkedHashMap<String,Integer>();
                    for(var pair:kids(child(item,"RequiredItems"),"item")){
                        String id=value(pair,"key");int n=positive(value(pair,"value"));
                        if(id.isEmpty()||mats.putIfAbsent(id,n)!=null)throw new IllegalArgumentException("Invalid recipe ingredient");
                    }
                    String out=value(item,"OutputItemId"),g=value(item,"RequiredGold");int fee=g.isEmpty()?0:Integer.parseInt(g);
                    if(fee<0||out.isBlank()||mats.isEmpty()||shopId.isBlank())throw new IllegalArgumentException("Unsupported recipe");
                    var k=new Key(shopId,positive(value(entry,"key")));var recipe=new Recipe(out,positive(value(item,"OutputItemStackCount")),fee,ints(value(item,"RequiredLevelRange")),ints(value(item,"RequiredTierAttackPowerRange")),Collections.unmodifiableMap(mats));
                    if(recipes.putIfAbsent(k,recipe)!=null)throw new IllegalArgumentException("Duplicate craft ID in shop");
                }
            }
        }
        if(recipes.isEmpty())throw new IllegalArgumentException("Missing craft catalog");
        // Audit all references against actual usable item definitions, not just distinct names in XML.
        try(var c=db.open();var s=c.createStatement();var r=s.executeQuery("SELECT DISTINCT i.Id FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.code<>'PENDING' WHERE i.Id IS NOT NULL")){
            var ids=new HashSet<String>();while(r.next())ids.add(r.getString(1));for(var x:recipes.values())if(!ids.contains(x.output)||!ids.containsAll(x.materials.keySet()))throw new IllegalArgumentException("Unresolved craft definition: "+x.output);
        }
        book=Map.copyOf(recipes);
    }
    public int recipeCount(){return book.size();}
    /** Canonical data-only snapshot for an independent full-catalog check, not an API for choosing outputs. */
    public String auditSha256()throws java.security.NoSuchAlgorithmException{
        var digest=java.security.MessageDigest.getInstance("SHA-256");var lines=new ArrayList<String>();
        for(var entry:book.entrySet()){var k=entry.getKey();var r=entry.getValue();
            var parts=new ArrayList<String>();new TreeMap<>(r.materials).forEach((id,n)->parts.add(id+":"+n));
            lines.add(String.join("\t",k.shop,Integer.toString(k.id),r.output,Integer.toString(r.count),Integer.toString(r.gold),
                    r.level.lo()+":"+r.level.hi(),r.tier.lo()+":"+r.tier.hi(),String.join(",",parts)));
        }
        Collections.sort(lines);
        for(var line:lines)digest.update((line+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest.digest());
    }
    /** fixedNpc is a server-validated visible village NPC; tier comes from the authoritative session panel. */
    public Result craft(long owner,String fixedNpc,int recipeId,int count,double tier)throws Exception{
        if(owner<=0||count<=0||count>maxCount||!Double.isFinite(tier))throw new IllegalArgumentException("Invalid craft selection");
        return EconomyTransaction.write(db,c->{
            Recipe recipe;int level;
            try(var q=c.prepareStatement("""
                    SELECT ch.level,s.Id FROM game_character ch JOIN FixedNpcInfo f ON f.Id=? AND f.Shop_table='ShopInfo'
                    JOIN ShopInfo s ON s.row_id=f.Shop_row_id AND s.IsCanonical=1 WHERE ch.id=?
                    GROUP BY ch.level,s.Id""")){
                q.setString(1,fixedNpc);q.setLong(2,owner);try(var r=q.executeQuery()){
                    if(!r.next())throw new IllegalArgumentException("Not a configured crafting NPC");
                    level=r.getInt(1);recipe=book.get(new Key(r.getString(2),recipeId));if(r.next())throw new IllegalArgumentException("Ambiguous crafting NPC");
                }
            }
            if(recipe==null||!recipe.level.has(level)||!recipe.tier.has(tier))throw new IllegalArgumentException("Not eligible for this recipe");
            int output=Math.multiplyExact(recipe.count,count),fee=Math.multiplyExact(recipe.gold,count);
            long wallet=EconomyTransaction.gold(c,owner,-(long)fee);
            var spent=new ArrayList<RewardInventory.Removed>();
            for(var e:recipe.materials.entrySet()) {
                var used=RewardInventory.remove(c,owner,e.getKey(),Math.multiplyExact(e.getValue(),count));
                for(var x:used)if(x.after()==null){
                    EconomyTransaction.change(c,"DELETE FROM equipment_instance_status WHERE instance_id=?",x.before().id());
                    EconomyTransaction.change(c,"DELETE FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?",x.before().id(),owner);
                }
                spent.addAll(used);
            }
            // Check slots AFTER consumed stacks free their slots, still within the same reservation.
            var grants=RewardInventory.give(c,owner,recipe.output,output);
            for(var grant:grants){
                // The existing inventory allocator has already initialized the unique serial, grade and max durability.
                // Fixed base/initial options are read from the template by EquipmentDao; do not roll unidentified loot.
                var row=grant.item();
                if(grant.added()==1&&row.count()==1)
                    EconomyTransaction.change(c,"UPDATE character_inventory SET enhance_level=(SELECT CAST(COALESCE(NULLIF(EquipInfo_InitialEnhanceLevel,''),NULLIF(EnhanceInfo_InitialEnhanceLevel,''),'0') AS INTEGER) FROM ItemInfo WHERE row_id=?) WHERE id=? AND character_id=? AND EXISTS(SELECT 1 FROM ItemInfo WHERE row_id=? AND InventoryTab='EQUIPMENT_TAB')",row.itemRowId(),row.id(),owner,row.itemRowId());
            }
            return new Result(wallet,fee,List.copyOf(spent),List.copyOf(grants));
        });
    }
}
