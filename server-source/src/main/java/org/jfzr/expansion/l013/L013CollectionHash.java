// 【模块职责】统一计算 L013 图鉴与收藏协议的 32 位 SDBM CollectionIdHash。
// 【上下游】供 L013BookmarkGuardHandler、L013ItemCollectionRegisterHandler 与 L013SyncItemCollectionCodec 调用；底层委托 ItemHash.of。
// 【线程模型与不变量】无状态纯函数；空串或 null 稳定回落为 0L，非空 ID 严格等价于 Integer.toUnsignedLong(ItemHash.of(id))。
// 【修改后的验证入口】编译 server-source/build.py 后运行 L013BookmarkAndSyncTest 与 L013ItemCollectionRegisterTest。

package org.jfzr.expansion.l013;

import org.jfzr.protocol.ItemHash;

public final class L013CollectionHash {
  private L013CollectionHash() {}

  public static long of(String collectionId) {
    if (collectionId == null || collectionId.isEmpty()) {
      return 0L;
    }
    return Integer.toUnsignedLong(ItemHash.of(collectionId));
  }
}
