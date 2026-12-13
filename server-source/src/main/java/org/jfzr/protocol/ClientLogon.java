package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;

public record ClientLogon(
    String account,
    String portalUserId,
    String loginKey,
    boolean otp,
    boolean inGameWeb,
    String gameSignature) {
  public static ClientLogon read(Packet inputPacket) {
    if (inputPacket.opcode() != 28971) {
      throw new IllegalArgumentException("Not a LogOn packet");
    } else {
      PacketReader packetReader = new PacketReader(inputPacket.body());
      String currentString = QuestCodec.readString(packetReader);
      String localString = QuestCodec.readString(packetReader);
      String currentNarrow = narrow(packetReader);
      boolean currentFlag = flag(packetReader);
      boolean localFlag = flag(packetReader);
      String localNarrow = narrow(packetReader);
      return new ClientLogon(
          currentString, localString, currentNarrow, currentFlag, localFlag, localNarrow);
    }
  }

  private static String narrow(PacketReader packetReader) {
    int u16 = packetReader.u16();
    if (u16 >= 1 && u16 <= packetReader.remaining()) {
      byte[] bytes = packetReader.bytes(u16);
      if (bytes[u16 - 1] != 0) {
        throw new IllegalArgumentException("Missing native narrow string terminator");
      } else {
        return new String(bytes, 0, u16 - 1, StandardCharsets.ISO_8859_1);
      }
    } else {
      throw new IllegalArgumentException("Invalid native narrow string length");
    }
  }

  private static boolean flag(PacketReader packetReader) {
    int number = packetReader.u8();
    if (number > 1) {
      throw new IllegalArgumentException("Invalid native boolean");
    } else {
      return number == 1;
    }
  }
}
