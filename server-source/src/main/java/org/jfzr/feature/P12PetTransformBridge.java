/* 【模块职责】桥接 0xC452 自动喂食宠物口粮协议解包、受控关闭与 PetFoodSelection 事务落库。
 * 【上游入口与下游输出】由 P12InventoryTransformService 分发调用，读写 p12_progression_state('auto_pet_food') 并填充 0xE215 响应字段。
 * 【线程模型与不变量】无状态工具类，单事务读写交给 P12WaveStateDao；0 字节空包/截断包/非零尾字节/异主/非口粮一律返回 Result=1。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改协议载荷校验后须运行 PetAutoFeedRegression 与 ZenithLedgerRegression。
 */

package org.jfzr.feature;

import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.economy.zenith.PetFoodSelection;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class P12PetTransformBridge {
  private static final int MIN_AUTO_PET_FOOD_BYTES = 4;
  private static final int MAX_AUTO_PET_FOOD_BYTES = 516;

  private P12PetTransformBridge() {}

  static void handleSetAutoPetFood(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] payload =
        EconomyEnvelope.body(
            clientSession, packet, MIN_AUTO_PET_FOOD_BYTES, MAX_AUTO_PET_FOOD_BYTES);
    if (payload == null) {
      reject(overrides);
      return;
    }
    if (isExplicitClearFrame(payload)) {
      boolean cleared = PetFoodSelection.clear(stateDao, characterId);
      if (!cleared) {
        reject(overrides);
        return;
      }
      overrides.put("Result", 0);
      overrides.put("PetFoodItemId", "");
      return;
    }
    String foodId = P12WireDecoders.tryReadWideStringAt(payload, 0);
    if (foodId.isEmpty()
        || payload.length != foodId.length() * 2 + 4
        || readI16(payload, payload.length - 2) != 0
        || !PetFoodSelection.select(stateDao, characterId, foodId)) {
      reject(overrides);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("PetFoodItemId", foodId);
  }

  private static boolean isExplicitClearFrame(byte[] payload) {
    if (payload.length != MIN_AUTO_PET_FOOD_BYTES) {
      return false;
    }
    int codeUnits = readU16(payload, 0);
    int trailing = readI16(payload, 2);
    return (codeUnits == 0 || codeUnits == 1) && trailing == 0;
  }

  private static void reject(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("PetFoodItemId", "");
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static int readI16(byte[] body, int offset) {
    return (short) ((body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8));
  }
}
