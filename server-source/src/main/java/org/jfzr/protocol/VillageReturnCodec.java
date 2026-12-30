/* 【模块职责】编码回村结果，包含目标村庄、扇区与时间字段。
 * 【上游入口与下游输出】GameHandler 在回村业务决定后使用 0x2B67 下发成功包体。
 * 【线程模型与不变量】只编码调用方确认的数据；不查询角色位置或改写回城凭据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改后跑 zenith_native_journey.py 的通关回村链，保持时间字段约定。
 */

package org.jfzr.protocol;

public final class VillageReturnCodec {
  public static final int RESULT = 11111;
  public static final int MAX_KEY_LENGTH = 64;
  public static final long MAX_TIMESTAMP_U32 = 0xFFFF_FFFFL;

  private VillageReturnCodec() {}

  public static byte[] success(String successKey, String inputSuccessKey, long successId) {
    validateKey(successKey, "destination");
    validateKey(inputSuccessKey, "sector");
    if (successId < 0L || successId > MAX_TIMESTAMP_U32) {
      throw new IllegalArgumentException(
          "Return-village timestamp out of u32 range: " + successId);
    }
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(successKey))
        .bytes(RoleListBuilder.wstr(inputSuccessKey))
        .u32(successId)
        .toByteArray();
  }

  private static void validateKey(String key, String fieldName) {
    if (key == null || key.isBlank()) {
      throw new IllegalArgumentException("Missing return-village " + fieldName);
    }
    if (key.length() > MAX_KEY_LENGTH) {
      throw new IllegalArgumentException(
          "Return-village " + fieldName + " exceeds max length: " + key.length());
    }
    if (key.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException(
          "Return-village " + fieldName + " contains control character");
    }
  }
}
