package org.jfzr.handler;

import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public interface StageHandler {
  Stage stage();

  default void onConnect(Session session) {}

  default void onRawData(Session session, byte[] data, int length) {}

  default void onPacket(Session session, Packet packet) {}

  default void onDisconnect(Session session) {}
}
