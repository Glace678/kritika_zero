package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;

public final class LoginBatch {
  private LoginBatch() {}

  public static List<LoginBatch.Frame> load() {
    ArrayList entries = new ArrayList();

    for (int index = 1; index <= 17; index++) {
      Packet packet = GameBatch.context().loginFrames().byIndex(GameBatch.session(), index);
      entries.add(
          new LoginBatch.Frame(
              index, packet.opcode(), packet.body(), "server login business protocol"));
    }

    return List.copyOf(entries);
  }

  public static LoginBatch.Frame byOpcode(int byOpcodeIndex) {
    return load().stream()
        .filter(frame -> frame.opcode() == byOpcodeIndex)
        .findFirst()
        .orElse(null);
  }

  public static record Frame(int idx, int opcode, byte[] body, String name) {
    public String opcodeHex() {
      return "0x" + Integer.toHexString(this.opcode).toUpperCase();
    }
  }
}
