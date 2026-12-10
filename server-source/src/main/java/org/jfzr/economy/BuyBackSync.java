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
        var receipt = new BuyBackService(ctx.database()).restore(owner, vendor(s,npcSerial), ticket, (c, item) -> {
            try (var q = c.prepareStatement("SELECT item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE character_id=? AND id=?")) {
                q.setLong(1,owner); q.setLong(2,item.instance());
                try (var row=q.executeQuery()) {
                    if (!row.next()) throw new SQLException("Restored instance absent in its transaction");
                    var data=new FeatureDb.InvRow(item.instance(),item.slot(),item.tab(),row.getLong(1),row.getString(2),
                        row.getInt(3),false,row.getString(4));
                    return new Receipt(item, BackpackSender.buildCommittedDefinition(c,data));
                }
            }
        });
        if (EconomySession.same(s,owner)) {
            ctx.sendPacket(s,new Packet(60812,receipt.definition()));
            GoldSender.send(ctx,s,receipt.item().wallet());
        }
        return receipt.item();
    }
    private record Receipt(BuyBackService.Restored item,byte[] definition) {}
    private BuyBackSync(){}
}
