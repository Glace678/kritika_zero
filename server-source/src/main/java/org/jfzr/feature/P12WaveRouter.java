package org.jfzr.feature;

import io.netty.channel.Channel;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feature-flagged dispatcher for Phase 12 Waves 1-5 protocol completion (482 C2S routes).
 *
 * <p>Symbol table:
 * C2S = client-to-server uplink opcode; S2C = server-to-client reply opcode;
 * Rollback flag = {@code -Djfzr.p12.waves=false} restores 100% legacy behavior with zero writes.
 *
 * <p>Compliance boundary: SecuritySystem (5 opcodes) and AntiHackingSystem (3 opcodes) are
 * strictly excluded per PROJECT_SPEC.md section 4.2 and rejected prior to route lookup.
 */
public final class P12WaveRouter {
  private static final Logger log = LoggerFactory.getLogger(P12WaveRouter.class);
  private static final String FLAG_KEY = "jfzr.p12.waves";
  private static final Set<Integer> REDLINE_OPCODES =
      Set.of(0x0019, 0x764E, 0xA528, 0x35DF, 0x38F0, 0xA14C, 0xD9D9, 0xDCE6);

  private P12WaveRouter() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_KEY, "true"));
  }

  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (!isEnabled() || context == null || clientSession == null || packet == null) {
      return false;
    }
    Channel channel = clientSession.channel();
    boolean canBatch = channel != null && channel.eventLoop() != null && channel.eventLoop().inEventLoop();
    if (canBatch) {
      try (WriteBatchScope ignored = context.writeBatch(clientSession)) {
        return dispatch(
            context.database(),
            null,
            clientSession,
            packet,
            reply -> context.sendPacket(clientSession, reply));
      }
    }
    return dispatch(
        context.database(),
        null,
        clientSession,
        packet,
        reply -> context.sendPacket(clientSession, reply));
  }

  public static boolean dispatch(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    return dispatch(database, null, clientSession, packet, replySink);
  }

  public static boolean dispatch(
      Database database,
      SqliteWriteBatchEngine batchEngine,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink) {
    if (!isEnabled() || database == null || clientSession == null || packet == null) {
      return false;
    }
    if (REDLINE_OPCODES.contains(packet.opcode())) {
      return false;
    }
    P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(packet.opcode());
    if (routeSchema == null) {
      return false;
    }
    P12WaveStateDao stateDao = new P12WaveStateDao(database, batchEngine);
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
