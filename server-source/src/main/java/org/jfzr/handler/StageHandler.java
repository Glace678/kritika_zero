package org.jfzr.handler;

import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public interface StageHandler {
  Stage stage();

  default void onConnect(Session clientSession) {}

  default void onRawData(Session clientSession, byte[] payload, int onRawDataIndex) {}

  default void onPacket(Session clientSession, Packet packet) {}

  default void onDisconnect(Session clientSession) {}
}
