// 【职责】保存箱展示与领取共用的三个业务页签，保留历史 PURCHASE 表示。
// 【上下游】从请求分类和库中标签得到同一页；未知领取分类绝不匹配任一物品。
// 【不变量】只规范识别，不改写数据库的原标签、购买日期、格子或物品数量。
// 【复核】大小写、历史空标签、错误分类、不同角色和重复领取均由库存回归覆盖。
package org.jfzr.feature;

enum StorageTab {
  ACCOUNT, PLAYER, EVENT;

  static StorageTab selected(int category) {
    return switch (category) {
      case 1 -> ACCOUNT;
      case 2 -> PLAYER;
      case 3 -> EVENT;
      default -> null;
    };
  }

  static StorageTab forList(int category) {
    var selected = selected(category);
    return selected == null ? ACCOUNT : selected;
  }

  // Preserve the stored spelling of known and private labels, as in older installations.
  static String writeLabel(String value) {
    return value == null || value.isBlank() ? "PURCHASE" : value;
  }

  static StorageTab stored(String value) {
    if (value == null || value.isBlank() || "PURCHASE".equalsIgnoreCase(value)
        || "ACCOUNT".equalsIgnoreCase(value)) {
      return ACCOUNT;
    }
    if ("PLAYER".equalsIgnoreCase(value)) {
      return PLAYER;
    }
    return "EVENT".equalsIgnoreCase(value) ? EVENT : null;
  }
}
