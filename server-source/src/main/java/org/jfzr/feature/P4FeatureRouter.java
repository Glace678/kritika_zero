package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.EquipmentVisibilityUplink;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Routes only established local-player actions. No shared network or batching policy changes. */
public final class P4FeatureRouter {
    private static final Logger LOG = LoggerFactory.getLogger(P4FeatureRouter.class);

    private P4FeatureRouter() {}

    public static boolean handle(GameContext context, Session session, Packet packet) {
        int opcode = packet.opcode();
        try {
            if (opcode == 0xf969) {
                context.loginFrames().updateAccountOption(session, packet);
                return true;
            }
            if (opcode == 0x80ea) {
                context.sendPacket(session, context.loginFrames().requestedAccountOption(session, packet));
                return true;
            }
            if (opcode == 0x78a0) {
                if (WearSync.selected(context, session)) {
                    WearPreferences.setHidden(context.database(), session.characterId(),
                        EquipmentVisibilityUplink.decode(packet));
                    var player = context.characters().findById(session.characterId());
                    var frames = new org.jfzr.protocol.RoleBusinessFrames(context);
                    var snapshot = frames.snapshot(session.account(), player, session.villageEntry());
                    context.sendPacket(session, frames.byOpcode(snapshot, 15724));
                    WearSync.publish(context, session);
                }
                return true;
            }
            return DailyMissionSync.tryHandle(context, session, packet)
                || TitleSelectionSync.handle(context, session, packet)
                || Phase8GameplayRouter.handle(context, session, packet)
                || P4ReadOnlyQueries.handle(context, session, packet);
        } catch (IllegalArgumentException | IndexOutOfBoundsException denied) {
            LOG.debug("Rejected P4 local feature request opcode={} length={}", opcode, packet.bodyLength());
            return true;
        }
    }
}
