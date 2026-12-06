package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;

public final class LoginBatch {
  private LoginBatch() {
  }

  public static List<LoginBatch.Frame> load() {
    ArrayList var0 = new ArrayList();

    for (int var1 = 1; var1 <= 17; var1++) {
      Packet var2 = GameBatch.context().loginFrames().byIndex(GameBatch.session(), var1);
      var0.add(new LoginBatch.Frame(var1, var2.opcode(), var2.body(), "server login business protocol"));
    }

    return List.copyOf(var0);
  }

  public static LoginBatch.Frame byOpcode(int var0) {
    return load().stream().filter(var1 -> var1.opcode() == var0).findFirst().orElse(null);
  }

  public static record Frame(int idx, int opcode, byte[] body, String name) {
    public String opcodeHex() {
      return "0x" + Integer.toHexString(this.opcode).toUpperCase();
    }
  }
}
