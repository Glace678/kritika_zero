package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GoldSender {
  private static final Logger log = LoggerFactory.getLogger(GoldSender.class);

  private GoldSender() {
  }

  public static boolean sendVerbatim(GameContext var0, Session var1) {
    return var1.characterId() <= 0 ? false : send(var0, var1, var0.features().db().gold((long)var1.characterId()));
  }

  public static boolean sendField(GameContext var0, Session var1, int var2, long var3) {
    return sendValue(var0, var1, var2, var3, 0);
  }

  public static boolean send(GameContext var0, Session var1, long var2) {
    return sendValue(var0, var1, FeatureConfig.GOLD_TYPE, var2, FeatureConfig.GOLD_MODE);
  }

  private static boolean sendValue(GameContext var0, Session var1, int var2, long var3, int var5) {
    CharacterDao.Character var6 = var0.characters().findById((long)var1.characterId());
    if (var6 == null) {
      return false;
    } else {
      String var7 = Long.toString(Math.max(0L, var3));
      Map var8 = Map.of("PlayerId", var6.name(), "Type", var2, "Value", var7, "OldValue", var5 == 3 ? var7 : "", "CauseEnum", 12);
      var0.sendPacket(var1, NativeScalarCodec.encode(9317, var8));
      return true;
    }
  }

  static byte[] replaceValue(byte[] var0, String var1, int var2) {
    try {
      ByteArrayOutputStream var3 = new ByteArrayOutputStream(var0.length + 32);
      int var4 = var0[0] & 255 | (var0[1] & 255) << 8;
      var3.write(var0, 0, 2 + var4 * 2);
      int var5 = 2 + var4 * 2;
      var3.write(var0, var5, 4);
      var5 += 4;
      int var6 = var0[var5] & 255 | (var0[var5 + 1] & 255) << 8;
      var5 += 2 + var6 * 2;
      int var7 = var0[var5] & 255 | (var0[var5 + 1] & 255) << 8;
      var5 += 2 + var7 * 2;
      writeWstr(var3, var1);
      writeWstr(var3, var2 == 3 ? var1 : "");
      var3.write(var0, var5, var0.length - var5);
      return var3.toByteArray();
    } catch (Exception var8) {
      return null;
    }
  }

  private static void writeWstr(ByteArrayOutputStream var0, String var1) throws IOException {
    if (var1 != null && !var1.isEmpty()) {
      String var2 = var1 + "\u0000";
      byte[] var3 = var2.getBytes(StandardCharsets.UTF_16LE);
      var0.write(var2.length() & 0xFF);
      var0.write(var2.length() >>> 8 & 0xFF);
      var0.write(var3);
    } else {
      var0.write(0);
      var0.write(0);
    }
  }
}
