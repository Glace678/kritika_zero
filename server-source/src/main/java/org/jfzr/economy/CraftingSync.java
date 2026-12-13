package org.jfzr.economy;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.*;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Thin authenticated adapters. Socket publication never runs inside a SQLite transaction. */
public final class CraftingSync {
    private static final Map<GameContext,CraftingService> CRAFT=new WeakHashMap<>();
    private static final Map<GameContext,RepairAndOptionService> ITEMS=new WeakHashMap<>();
    private static synchronized CraftingService book(GameContext c)throws Exception{
        var v=CRAFT.get(c);if(v==null){v=new CraftingService(c.database(),Path.of(c.config().effectiveResourceRoot()));CRAFT.put(c,v);}return v;
    }
    private static synchronized RepairAndOptionService items(GameContext c)throws Exception{
        var v=ITEMS.get(c);if(v==null){v=new RepairAndOptionService(c.database(),Path.of(c.config().effectiveResourceRoot()));ITEMS.put(c,v);}return v;
    }
    private static void spent(GameContext c,Session s,List<RewardInventory.Removed> rows){
        for(var r:rows){byte[] payload=r.after()==null?BackpackSender.buildEmpty(r.before().tab(),r.before().slot()):BackpackSender.buildDefinition(r.after(),r.after().count());
            c.sendPacket(s,new Packet(60812,payload));}
    }
    public static CraftingService.Result apply(GameContext c,Session s,String npc,int recipe,int n)throws Exception{
        int owner=EconomySession.owner(c,s,true);
        if(!npc.equals(s.visibleNpc(ItemHash.of(npc))))throw new IllegalArgumentException("Craftsman not visible in this village");
        var result=book(c).craft(owner,npc,recipe,n,s.actorStatusValues().getOrDefault("TierAttackPower",0d));
        if(EconomySession.same(s,owner)){spent(c,s,result.consumed());EconomySession.grants(c,s,result.grants());GoldSender.send(c,s,result.wallet());}
        return result;
    }
    private static void changed(GameContext c,Session s,int owner,long id,String worn)throws Exception{
        if(worn==null){
            var row=new FeatureDb(c.database()).inventory(owner).stream().filter(i->i.id()==id&&!i.equipped()).findFirst();
            if(row.isPresent())c.sendPacket(s,new Packet(60812,BackpackSender.buildDefinition(row.get(),row.get().count())));
        }else{
            var snap=c.equipment().snapshot(owner);var current=snap.item(worn);var role=c.characters().findById(owner);
            if(role==null||current==null||current.inventoryId()!=id)return;
            s.equipmentSnapshot(snap);c.sendPacket(s,EquipmentSync.delta(snap,role.name(),s.playerSerial(),worn,true));s.equipmentPublishedRevision(snap.revision());
        }
    }
    public static RepairAndOptionService.Identification identify(GameContext c,Session s,long id,Long catalyst)throws Exception{
        int owner=EconomySession.owner(c,s,true);
        var result=items(c).identify(owner,id,catalyst,ThreadLocalRandom.current().nextLong());
        publishIdentification(c,s,owner,result);
        return result;
    }
    public static void identifyBag(GameContext c,Session s,int tab,int slot)throws Exception{
        int owner=EconomySession.owner(c,s,true);
        var result=items(c).identifyBag(owner,tab,slot,ThreadLocalRandom.current().nextLong());
        publishIdentification(c,s,owner,result);
    }
    private static void publishIdentification(GameContext c,Session s,int owner,RepairAndOptionService.Identification result)throws Exception{
        if(EconomySession.same(s,owner)){spent(c,s,result.consumed());changed(c,s,owner,result.instance(),result.worn());GoldSender.send(c,s,result.wallet());}
    }
    public static RepairAndOptionService.Repair repair(GameContext c,Session s,Long selected)throws Exception{
        int owner=EconomySession.owner(c,s,true);var result=items(c).repair(owner,selected);
        if(EconomySession.same(s,owner)){for(var g:result.repaired())changed(c,s,owner,g.id(),g.worn());GoldSender.send(c,s,result.wallet());}
        return result;
    }
    public static RepairAndOptionService.Repair repairAll(GameContext c,Session s)throws Exception{
        int owner=EconomySession.owner(c,s,true);var result=items(c).repairAll(owner);
        if(EconomySession.same(s,owner)){for(var g:result.repaired())changed(c,s,owner,g.id(),g.worn());GoldSender.send(c,s,result.wallet());}
        return result;
    }
    /** Resolves bag equipment (tab, slot) and a catalyst (either by consume-tab slot or itemId), executes reidentify,
     *  publishes inventory/gold updates, and returns the updated InvRow for 0x3234 RequestedItem. */
    public static FeatureDb.InvRow reidentifyBag(GameContext c,Session s,int targetTab,int targetSlot,Integer catalystSlot,String catalystItemId)throws Exception{
        int owner=EconomySession.owner(c,s,true);
        var inv=new FeatureDb(c.database()).inventory(owner);
        var target=inv.stream().filter(i->!i.equipped()&&i.tab()==targetTab&&i.slot()==targetSlot).findFirst()
            .orElseThrow(()->new IllegalArgumentException("Target equipment not found in bag"));
        var catalyst=inv.stream().filter(i->!i.equipped()&&i.count()>0&&(
                (catalystSlot!=null&&i.tab()==1&&i.slot()==catalystSlot)||
                (catalystItemId!=null&&!catalystItemId.isBlank()&&catalystItemId.equals(i.itemId()))
            )).findFirst()
            .orElseThrow(()->new IllegalArgumentException("Reidentify catalyst not found in bag"));
        var result=items(c).identify(owner,target.id(),catalyst.id(),ThreadLocalRandom.current().nextLong());
        publishIdentification(c,s,owner,result);
        return new FeatureDb(c.database()).inventory(owner).stream()
            .filter(i->i.id()==target.id()).findFirst().orElse(target);
    }
    private CraftingSync(){}
}
