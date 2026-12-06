package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;

public final class CreateReplyBuilder {
  private static volatile GameContext context;

  private CreateReplyBuilder() {
  }

  public static void bind(GameContext var0) {
    context = var0;
  }

  public static boolean available() {
    return context != null;
  }

  public static String source() {
    return "RoleBusinessFrames and RolePlayerInfoNativeCodec";
  }

  public static byte[] buildOk(GameContext var0, String var1, CharacterDao.Character var2) {
    RoleBusinessFrames var3 = new RoleBusinessFrames(var0);
    return var3.created(var3.snapshot(var1, var2, true)).body();
  }

  public static byte[] buildOk(String var0, int var1, String var2) {
    GameContext var3 = context;
    if (var3 != null && var0 != null && var2 != null) {
      try {
        Object var10;
        try (
          Connection var4 = var3.database().open();
          PreparedStatement var5 = var4.prepareStatement(
            "SELECT ch.id,a.login,ch.class_id FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.name=?"
          );
        ) {
          var5.setString(1, var0);

          try (ResultSet var6 = var5.executeQuery()) {
            if (!var6.next()) {
              return null;
            }

            long var7 = var6.getLong(1);
            String var9 = var6.getString(2);
            if (var3.classCodeOf(var6.getInt(3)).equals(var2) && !var6.next()) {
              return buildOk(var3, var9, var3.characters().findById(var7));
            }

            var10 = null;
          }
        }

        return (byte[])var10;
      } catch (SQLException var17) {
        throw new IllegalStateException("Resolve created character failed", var17);
      }
    } else {
      return null;
    }
  }

  public static byte[] buildNg(int var0) {
    return RolePlayerInfoNativeCodec.encode(Map.of("Result", (long)(var0 == 0 ? 6 : var0), "BlockExpiration", 0L));
  }

  public static int wstrLenAt(byte[] var0, int var1) {
    if (var0 != null && var1 >= 0 && var1 + 2 <= var0.length) {
      int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
      int var3 = 2 + var2 * 2;
      return var2 > 0 && var1 + var3 <= var0.length ? var3 : 0;
    } else {
      return 0;
    }
  }
}
