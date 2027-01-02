// 【职责】把天梯分数映射到原有段位名称、线协议等级和软重置下限。
// 【上下游】PvpMatchService 保留公共方法，排名页和结算读取同一张表。
// 【不变量】枚举顺序就是协议等级 1 到 7；负分属于 IRON 的原有区间。
// 【验证】逐分核对各段位边界、重置及客户端名称；赛季金币表仍单独保存。
package org.jfzr.pvp;

enum PvpRankTier {
  IRON(0), BRONZE(1000), SILVER(1200), GOLD(1300), PLATINUM(1400), DIAMOND(1500), MASTER(1600);

  final int resetFloor;
  PvpRankTier(int resetFloor) {
    this.resetFloor = resetFloor;
  }

  static PvpRankTier forRating(int rating) {
    if (rating < 1200) return IRON;
    if (rating < 1400) return BRONZE;
    if (rating < 1600) return SILVER;
    if (rating < 1800) return GOLD;
    if (rating < 2000) return PLATINUM;
    if (rating < 2200) return DIAMOND;
    return MASTER;
  }
}
