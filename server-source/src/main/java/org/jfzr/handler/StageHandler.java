package org.jfzr.handler;

import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public interface StageHandler {
  Stage stage();

  default void onConnect(Session var1) {
  }

  default void onRawData(Session var1, byte[] var2, int var3) {
  }

  default void onPacket(Session var1, Packet var2) {
  }

  default void onDisconnect(Session var1) {
  }
}
