// 【模块职责】只缓存离线兼容模式的波次回执，正式房间不分配。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Legacy offline replies, isolated from the production wave engine. The battle monitor owns this holder. */
final class StageWaveReplies {
    final Map<Integer, byte[]> bodies = new ConcurrentHashMap<>();
    byte[] ack;
    int owner;

    void reset() {
      bodies.clear();
      ack = null;
    }

    Map<Integer, byte[]> takeBodies() {
      var orderedLookup = new LinkedHashMap<>(bodies);
      bodies.clear();
      return orderedLookup;
    }

    byte[] takeAck() {
      byte[] payload = ack;
      ack = null;
      return payload;
    }
  }
