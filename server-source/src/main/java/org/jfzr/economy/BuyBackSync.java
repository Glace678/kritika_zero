package org.jfzr.economy;

import java.sql.SQLException;
import java.util.List;
import org.jfzr.feature.*;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** Resolve the merchant from the current scene and publish only committed server inventory. */
public final class BuyBackSync {
    private static String vendor(Session s,int npcSerial){
        String name=s.visibleNpc(npcSerial);if(name==null||name.isBlank())throw new IllegalArgumentException("Merchant is not in this scene");
        return name;
    }
    public static List<BuyBackService.Offer> list(GameContext ctx,Session s,int npcSerial)throws SQLException{
        int owner=EconomySession.owner(ctx,s,true);
        return new BuyBackService(ctx.database()).list(owner,vendor(s,npcSerial));
    }
    public static BuyBackService.Restored restore(GameContext ctx,Session s,int npcSerial,long ticket)throws Exception{
        int owner=EconomySession.owner(ctx,s,true);
        var result=new BuyBackService(ctx.database()).restore(owner,vendor(s,npcSerial),ticket);
        if(EconomySession.same(s,owner)){
            var row=new FeatureDb(ctx.database()).inventory(owner).stream().filter(x->x.id()==result.instance()).findFirst().orElseThrow();
            ctx.sendPacket(s,new Packet(60812,BackpackSender.buildDefinition(row,row.count())));
            GoldSender.send(ctx,s,result.wallet());
        }
        return result;
    }
    private BuyBackSync(){}
}
