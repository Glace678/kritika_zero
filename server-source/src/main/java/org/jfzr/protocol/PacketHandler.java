package org.jfzr.protocol;

import org.jfzr.session.Session;

/**
 * Packet event listener interface for standalone Netty ConnectionHandler & TcpService harnesses.
 */
public interface PacketHandler {
  default void onConnect(Session session) {}

  void onPacket(Session session, Packet packet);

  default void onDisconnect(Session session) {}
}
