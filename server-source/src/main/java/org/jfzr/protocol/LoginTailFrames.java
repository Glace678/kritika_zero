package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class LoginTailFrames {
  private static final int[] REFERENCES = new int[]{32, 33, 34, 35, 36, 37, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 51, 53, 55, 57, 58};

  private LoginTailFrames() {
  }

  public static List<LoginTailFrames.Item> build(String var0) {
    return build(GameBatch.context(), GameBatch.session());
  }

  public static List<LoginTailFrames.Item> build(GameContext var0, Session var1) {
    ServerFrameCatalog var2 = new ServerFrameCatalog(var0).readOnlyBurst(var1);
    ArrayList var3 = new ArrayList();

    for (int var7 : REFERENCES) {
      GameBatch.Frame var8 = var2.frame(var1, var7);
      if (var8 != null) {
        var3.add(new LoginTailFrames.Item(var7, var8.opcode(), var8.body(), var8.name()));
      }
    }

    return List.copyOf(var3);
  }

  public static byte[] adapt(int var0, byte[] var1, String var2) {
    if (var0 == 59898) {
      return QuestCodec.playerOwned(var1, var2);
    } else if (var0 == 39455) {
      LinkedHashMap var3 = new LinkedHashMap<>(NativeScalarCodec.decode(new Packet(var0, var1)));
      if (var3.containsKey("PlayerId")) {
        var3.put("PlayerId", var2);
      }

      return NativeScalarCodec.encode(var0, var3).body();
    } else {
      return var1 == null ? new byte[0] : (byte[])var1.clone();
    }
  }

  public static byte[] timeTail() {
    return new byte[]{95, 68, 70, 0};
  }

  public static record Item(int idx, int opcode, byte[] body, String name) {
  }
}
