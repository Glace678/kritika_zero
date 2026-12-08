package org.jfzr.feature;

import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Local title interaction, only after authenticating the selected role and validating the wire payload. */
final class TitleSelectionSync {
    private TitleSelectionSync() {}

    static boolean handle(GameContext c, Session s, Packet p) {
        if (p.opcode() != 0x746b && p.opcode() != 0x0641) return false;
        if (!c.database().solo().enabled()) return false;
        if (!WearSync.selected(c, s)) return true;
        if (p.opcode() == 0x0641) {
            NativeRequestEnvelope.payload(p, 0, 0);
            for (var title : new QuestAuxiliaryDao(c.database()).titles(s.characterId(), "")) {
                c.sendPacket(s, new Packet(0x23b5, QuestAuxiliaryCodec.activeTitle(title)));
            }
        } else {
            var reader = new PacketReader(NativeRequestEnvelope.payload(p, 8, 332));
            String title = QuestCodec.readString(reader);
            long slot = reader.u32();
            if (slot >= TitleSelection.SLOT_COUNT || reader.remaining() != 0) throw new IllegalArgumentException("Invalid title slot");
            var character = c.characters().findById(s.characterId());
            TitleSelection.set(c.database(), character.id(), (int) slot, title);
            c.sendPacket(s, new Packet(0x1500, new PacketWriter().bytes(RoleListBuilder.wstr(character.name()))
                .u32(0).u32(slot).bytes(RoleListBuilder.wstr(title)).u32(0).toByteArray()));
        }
        var character = c.characters().findById(s.characterId());
        var role = new RoleBusinessFrames(c);
        c.sendPacket(s, role.byOpcode(role.snapshot(s.account(), character, s.villageEntry()), 8002));
        ActorEquipmentStatusSync.publish(c, s);
        return true;
    }
}
