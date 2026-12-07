package org.jfzr.economy;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** A claimed packet must not fall through to a legacy handler a second time. */
public final class EconomyPacketRouter {
    public static boolean tryHandle(GameContext ctx,Session session,Packet packet){
        return MailSync.handle(ctx,session,packet);
    }
    private EconomyPacketRouter(){}
}
