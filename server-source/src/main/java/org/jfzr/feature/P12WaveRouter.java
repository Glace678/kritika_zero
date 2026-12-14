package org.jfzr.feature;

import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feature-flagged dispatcher for Phase 12 Waves 1-5 protocol completion (339 C2S routes).
 *
 * <p>Symbol table:
 * C2S = client-to-server uplink opcode; S2C = server-to-client reply opcode;
 * Rollback flag = {@code -Djfzr.p12.waves=false} restores 100% legacy behavior with zero writes.
 *
 * <p>Compliance boundary: SecuritySystem (5 opcodes) and AntiHackingSystem (3 opcodes) are
 * intentionally absent from {@code /p12_wire_schemas.tsv} per PROJECT_SPEC.md section 4.2.
 */
public final class P12WaveRouter {
  private static final Logger log = LoggerFactory.getLogger(P12WaveRouter.class);
  private static final String FLAG_KEY = "jfzr.p12.waves";

  private P12WaveRouter() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_KEY, "true"));
  }

  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (!isEnabled() || context == null || clientSession == null || packet == null) {
      return false;
    }
    return dispatch(
        context.database(),
        clientSession,
        packet,
        reply -> context.sendPacket(clientSession, reply));
  }

  public static boolean dispatch(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    if (!isEnabled() || database == null || clientSession == null || packet == null) {
      return false;
    }
    P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(packet.opcode());
    if (routeSchema == null) {
      return false;
    }
    P12WaveStateDao stateDao = new P12WaveStateDao(database);
    int characterId = Math.max(0, clientSession.characterId());
    Map<String, Object> overrides =
        P12WaveHandlers.applyBusinessLogic(stateDao, clientSession, routeSchema, packet);
    stateDao.recordHit(
        characterId,
        routeSchema.wave(),
        routeSchema.systemName(),
        routeSchema.c2sOpcode(),
        routeSchema.s2cOpcode(),
        packet.bodyLength());
    if (routeSchema.emitsReply() && replySink != null) {
      Packet replyPacket = P12BinaryWireCodec.encodeReply(routeSchema, overrides);
      replySink.accept(replyPacket);
      log.debug(
          "[p12-w{}] {} 0x{} -> 0x{} ({}B)",
          new Object[] {
            routeSchema.wave(),
            routeSchema.systemName(),
            Integer.toHexString(routeSchema.c2sOpcode()).toUpperCase(),
            Integer.toHexString(routeSchema.s2cOpcode()).toUpperCase(),
            replyPacket.bodyLength()
          });
    }
    return true;
  }
}
