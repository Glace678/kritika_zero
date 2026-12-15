/*
 * 【模块职责】组装创建角色的成功、失败及角色信息包体。
 * 【上游入口与下游输出】GameContext 启动绑定；GameHandler 创角业务完成后发 0x04CE。
 * 【线程模型与不变量】只组回包，不创建角色或授予职业；角色名、外观与持久化结果要对应。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整格式后跑 zenith_native_journey.py 的原生建角与选角。
 */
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

  private CreateReplyBuilder() {}

  public static void bind(GameContext gameContext) {
    context = gameContext;
  }

  public static boolean available() {
    return context != null;
  }

  public static String source() {
    return "RoleBusinessFrames and RolePlayerInfoNativeCodec";
  }

  public static byte[] buildOk(
      GameContext gameContext, String okKey, CharacterDao.Character inputCharacter) {
    RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(gameContext);
    return roleBusinessFrames
        .created(roleBusinessFrames.snapshot(okKey, inputCharacter, true))
        .body();
  }

  public static byte[] buildOk(String okKey, int okIndex, String inputOkKey) {
    GameContext gameContext = context;
    if (gameContext == null || okKey == null || inputOkKey == null) {
      return null;
    }
    try {
      Object value;
      try (Connection connection = gameContext.database().open();
          PreparedStatement findGameCharacter =
              connection.prepareStatement(
                  "SELECT ch.id,a.login,ch.class_id FROM game_character ch JOIN account a ON"
                      + " a.id=ch.account_id WHERE ch.name=?"); ) {
        findGameCharacter.setString(1, okKey);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          long identifier = rows.getLong(1);
          String text = rows.getString(2);
          if (gameContext.classCodeOf(rows.getInt(3)).equals(inputOkKey) && !rows.next()) {
            return buildOk(gameContext, text, gameContext.characters().findById(identifier));
          }

          value = null;
        }
      }

      return (byte[]) value;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Resolve created character failed", sqlFailure);
    }
  }

  public static byte[] buildNg(int ngIndex) {
    return RolePlayerInfoNativeCodec.encode(
        Map.of("Result", (long) (ngIndex == 0 ? 6 : ngIndex), "BlockExpiration", 0L));
  }

  public static int wstrLenAt(byte[] payload, int wstrLenAtIndex) {
    if (payload != null && wstrLenAtIndex >= 0 && wstrLenAtIndex + 2 <= payload.length) {
      int number = payload[wstrLenAtIndex] & 255 | (payload[wstrLenAtIndex + 1] & 255) << 8;
      int currentNumber = 2 + number * 2;
      return number > 0 && wstrLenAtIndex + currentNumber <= payload.length ? currentNumber : 0;
    } else {
      return 0;
    }
  }
}
