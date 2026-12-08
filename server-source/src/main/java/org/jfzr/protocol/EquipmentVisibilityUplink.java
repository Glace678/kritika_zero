package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;

/** Reader for the observed native equipment-preference map, separate from avatar wear tabs. */
public final class EquipmentVisibilityUplink {
    private static final int MAP_TAG = 0xce8ec044;
    private static final long WIRE_OBSERVED_SELECTOR = 16;

    private EquipmentVisibilityUplink() {}

    public static Map<Integer, Boolean> decode(Packet packet) {
        if (packet.opcode() != 0x78a0) throw new IllegalArgumentException("Wrong preference message");
        var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 13, 13));
        if (reader.u32() != Integer.toUnsignedLong(MAP_TAG) || reader.u32() != 1
            || reader.u32() != WIRE_OBSERVED_SELECTOR) {
            throw new IllegalArgumentException("Unverified equipment preference selector");
        }
        int visible = reader.u8();
        if (visible > 1) throw new IllegalArgumentException("Invalid visibility boolean");
        Map<Integer, Boolean> entries = new LinkedHashMap<>();
        entries.put((int) WIRE_OBSERVED_SELECTOR, visible == 1);
        return Map.copyOf(entries);
    }
}
