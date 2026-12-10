package org.jfzr.feature.p5;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.p5.P5DecodeGuard;
import org.jfzr.protocol.p5.P5Opcodes;
import org.jfzr.session.Session;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified static extension router entry point for Phase 5 (S03) C2S protocols.
 * Signature of {@link #handle(GameContext, Session, Packet)} matches
 * {@code OpcodeDispatcher.registerExtensionRouter} 1:1.
 */
public final class P5ProtocolRouter {

    private static final AtomicLong ACCEPTED_COUNT = new AtomicLong();
    private static final AtomicLong GUARD_REJECTED_COUNT = new AtomicLong();
    private static final AtomicLong UNAUTH_BLOCKED_COUNT = new AtomicLong();
    private static final AtomicLong ERROR_COUNT = new AtomicLong();

    private P5ProtocolRouter() {
    }

    /**
     * Extension router entry point compatible with {@code OpcodeDispatcher.registerExtensionRouter}.
     *
     * @return {@code true} if {@code packet.opcode()} belongs to the Phase 5 supported set
     *         (whether processed or cleanly rejected by defensive guards), {@code false} otherwise.
     */
    public static boolean handle(GameContext context, Session session, Packet packet) {
        if (packet == null) {
            return false;
        }
        int opcode = packet.opcode() & 0xFFFF;
        if (!P5Opcodes.isSupportedUplink(opcode)) {
            return false;
        }

        P5DecodeGuard.ValidationResult validation = validateFrame(opcode, packet.body());
        if (!validation.valid()) {
            GUARD_REJECTED_COUNT.incrementAndGet();
            return true;
        }

        if (context == null || session == null || session.accountId() <= 0L || session.characterId() <= 0) {
            UNAUTH_BLOCKED_COUNT.incrementAndGet();
            return true;
        }

        try {
            boolean authorized = P5FeatureService.dispatchAuthenticated(context, session, validation.decoded());
            if (authorized) {
                ACCEPTED_COUNT.incrementAndGet();
            } else {
                UNAUTH_BLOCKED_COUNT.incrementAndGet();
            }
        } catch (Exception ex) {
            ERROR_COUNT.incrementAndGet();
        }
        return true;
    }

    public static Set<Integer> supportedOpcodes() {
        return P5Opcodes.supportedUplinkOpcodes();
    }

    public static P5DecodeGuard.ValidationResult validateFrame(int opcode, byte[] payload) {
        return P5DecodeGuard.validate(opcode, payload);
    }

    public static long acceptedCount() {
        return ACCEPTED_COUNT.get();
    }

    public static long guardRejectedCount() {
        return GUARD_REJECTED_COUNT.get();
    }

    public static long unauthBlockedCount() {
        return UNAUTH_BLOCKED_COUNT.get();
    }

    public static long errorCount() {
        return ERROR_COUNT.get();
    }

    public static void resetTelemetry() {
        ACCEPTED_COUNT.set(0L);
        GUARD_REJECTED_COUNT.set(0L);
        UNAUTH_BLOCKED_COUNT.set(0L);
        ERROR_COUNT.set(0L);
    }
}
