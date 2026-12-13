package org.jfzr.economy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.game.GameContext;
import org.jfzr.feature.*;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;

/** Application entry point for a verified local UI selector. Never derive item identity or a grant from client data. */
public final class DisassembleSync {
    private static final Map<GameContext,SalvageFormulas> FORMULAS=new WeakHashMap<>();
    private static synchronized SalvageFormulas readFormulas(GameContext ctx)throws IOException {
        var existing=FORMULAS.get(ctx);if(existing!=null)return existing;
        var built=new SalvageFormulas(Path.of(ctx.config().effectiveResourceRoot()));FORMULAS.put(ctx,built);return built;
    }
    public static DisassembleService.Result apply(GameContext ctx,Session s,List<DisassembleService.Slot> slots)throws Exception{
        int owner=EconomySession.owner(ctx,s,true);
        var result=new DisassembleService(ctx.database(),readFormulas(ctx),ThreadLocalRandom.current()).execute(owner,slots);
        if(EconomySession.same(s,owner)){
            for(var loc:result.removed())ctx.sendPacket(s,new Packet(60812,BackpackSender.buildEmpty(loc.tab(),loc.index())));
            EconomySession.grants(ctx,s,result.grants());
            GoldSender.send(ctx,s,result.wallet());
        }
        return result;
    }
    /** Native 0x6F6B -> 0x4BD5 + 0xBDF0 handler (exact JFZR.exe ItemTransformSystem state machine). */
    public static DisassembleService.Result applyNative(GameContext ctx,Session s,Phase8EconomyCodec.DisassemblyRequest req)throws Exception{
        if(req.disassemblyType()!=Phase8EconomyCodec.DISASSEMBLY_EQUIPMENT){
            throw new IllegalArgumentException("Only equipment disassembly (type 0) is supported locally");
        }
        int owner=EconomySession.owner(ctx,s,true);
        // Capture item metadata before deletion so 0x4BD5 EachResultItems carries accurate OriginalItemId & Grade.
        var beforeMap=new HashMap<DisassembleService.Slot,String[]>();
        try(var c=ctx.database().open();var q=c.prepareStatement(
            "SELECT tab,slot_index,item_id,COALESCE(grade,'') FROM character_inventory WHERE character_id=? AND equipped=0")){
            q.setLong(1,owner);try(var r=q.executeQuery()){
                while(r.next())beforeMap.put(new DisassembleService.Slot(r.getInt(1),r.getInt(2)),new String[]{r.getString(3),r.getString(4)});
            }
        }
        var slots=req.items().stream().map(e->new DisassembleService.Slot(e.tabCategory(),e.slotIndex())).toList();
        var result=apply(ctx,s,slots);
        if(EconomySession.same(s,owner)){
            var totalMap=new LinkedHashMap<String,Integer>();
            for(var g:result.grants())totalMap.merge(g.item().itemId(),g.added(),Math::addExact);
            var totalYields=totalMap.entrySet().stream()
                .map(e->new Phase8EconomyCodec.DisassemblyYield(e.getKey(),e.getValue())).toList();
            var eachList=new ArrayList<Phase8EconomyCodec.DisassemblyEach>();
            var slotIndexes=new ArrayList<Integer>();
            for(int i=0;i<slots.size();i++){
                var sl=slots.get(i);
                slotIndexes.add(sl.index());
                var meta=beforeMap.get(sl);
                String origId=meta!=null&&meta[0]!=null?meta[0]:"";
                String grade=meta!=null&&meta[1]!=null?meta[1]:"";
                eachList.add(new Phase8EconomyCodec.DisassemblyEach(origId,1,grade,i==0?totalYields:List.of()));
            }
            ctx.sendPacket(s,Phase8EconomyCodec.disassemblyResult(0,totalYields,eachList,req.disassemblyType(),slotIndexes));
            ctx.sendPacket(s,Phase8EconomyCodec.disassemblyFinished(true));
        }
        return result;
    }
    private DisassembleSync(){}
}
