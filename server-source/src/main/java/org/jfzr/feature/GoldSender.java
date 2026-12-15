// 【模块职责】按会话发送金币余额投影。
// 【上游入口与下游输出】经济与游戏同步提供已知金额；兼容现有原始字段或结构化发送。
// 【线程模型与不变量】只输出，不加减数据库钱包；回执使用对应角色当前状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改格式先核对金币单位与原字段键，保留空状态处理。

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

  private GoldSender() {}

  public static boolean sendVerbatim(GameContext gameContext, Session clientSession) {
    return clientSession.characterId() <= 0
        ? false
        : send(
            gameContext,
            clientSession,
            gameContext.features().db().gold((long) clientSession.characterId()));
  }

  public static boolean sendField(
      GameContext gameContext, Session clientSession, int sendFieldIndex, long sendFieldId) {
    return sendValue(gameContext, clientSession, sendFieldIndex, sendFieldId, 0);
  }

  public static boolean send(GameContext gameContext, Session clientSession, long sendId) {
    return sendValue(
        gameContext, clientSession, FeatureConfig.GOLD_TYPE, sendId, FeatureConfig.GOLD_MODE);
  }

  private static boolean sendValue(
      GameContext gameContext,
      Session clientSession,
      int sendValueIndex,
      long sendValueId,
      int inputSendValueIndex) {
    CharacterDao.Character character =
        gameContext.characters().findById((long) clientSession.characterId());
    if (character == null) {
      return false;
    } else {
      String text = Long.toString(Math.max(0L, sendValueId));
      Map lookup =
          Map.of(
              "PlayerId",
              character.name(),
              "Type",
              sendValueIndex,
              "Value",
              text,
              "OldValue",
              inputSendValueIndex == 3 ? text : "",
              "CauseEnum",
              12);
      gameContext.sendPacket(clientSession, NativeScalarCodec.encode(9317, lookup));
      return true;
    }
  }

  static byte[] replaceValue(byte[] payload, String replaceValueKey, int replaceValueIndex) {
    try {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 32);
      int number = payload[0] & 255 | (payload[1] & 255) << 8;
      payloadStream.write(payload, 0, 2 + number * 2);
      int currentNumber = 2 + number * 2;
      payloadStream.write(payload, currentNumber, 4);
      currentNumber += 4;
      int localNumber = payload[currentNumber] & 255 | (payload[currentNumber + 1] & 255) << 8;
      currentNumber += 2 + localNumber * 2;
      int number2 = payload[currentNumber] & 255 | (payload[currentNumber + 1] & 255) << 8;
      currentNumber += 2 + number2 * 2;
      writeWstr(payloadStream, replaceValueKey);
      writeWstr(payloadStream, replaceValueIndex == 3 ? replaceValueKey : "");
      payloadStream.write(payload, currentNumber, payload.length - currentNumber);
      return payloadStream.toByteArray();
    } catch (Exception failure) {
      return null;
    }
  }

  private static void writeWstr(ByteArrayOutputStream payloadStream, String writeWstrKey)
      throws IOException {
    if (writeWstrKey != null && !writeWstrKey.isEmpty()) {
      String text = writeWstrKey + "\u0000";
      byte[] payload = text.getBytes(StandardCharsets.UTF_16LE);
      payloadStream.write(text.length() & 0xFF);
      payloadStream.write(text.length() >>> 8 & 0xFF);
      payloadStream.write(payload);
    } else {
      payloadStream.write(0);
      payloadStream.write(0);
    }
  }
}
