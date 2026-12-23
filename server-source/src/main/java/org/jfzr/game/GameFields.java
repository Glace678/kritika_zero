// 【模块职责】按原顺序构建游戏业务帧的字段表。
// 【上游入口与下游输出】普通公会和副本构帧共用；保留字段和值，不改线格式。
// 【线程模型与不变量】每次调用建立独立映射，以 int 遍历全部名值对。
// 【安全修改指南】维护正常小报文，同时覆盖超过 63 对的输入和字段顺序。
package org.jfzr.game;

import java.util.LinkedHashMap;
import java.util.Map;

final class GameFields {
  private GameFields() {}

  static Map<String, Object> ordered(Object... fields) {
    if ((fields.length & 1) != 0) {
      throw new IllegalArgumentException("Game fields must be name/value pairs");
    }
    var result = new LinkedHashMap<String, Object>();
    for (int index = 0; index < fields.length; index += 2) {
      result.put((String) fields[index], fields[index + 1]);
    }
    return result;
  }
}
