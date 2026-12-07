package org.jfzr.economy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.game.GameContext;
import org.jfzr.feature.*;
import org.jfzr.protocol.Packet;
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
    private DisassembleSync(){}
}
