/*
 * 【模块职责】从商店业务数据生成特价与直购商品目录帧。
 * 【上游入口与下游输出】ServerFrameCatalog 调用；直购取 DirectPurchaseDao 的目录并发 0xB775。
 * 【线程模型与不变量】只组目录，不处理账户付款或商品入包；禁止用个人会话缓存替代目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改后跑 p4_feature_completion_e2e.py 的目录和登录回归。
 */
package org.jfzr.protocol;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.DirectPurchaseDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;

public final class ShopBusinessFrames {
  private final GameContext context;

  public ShopBusinessFrames(GameContext gameContext) {
    this.context = Objects.requireNonNull(gameContext);
  }

  public Packet directProducts() {
    return new Packet(46965, new DirectPurchaseDao(this.context.database()).encodedCatalog());
  }

  public Packet specialOffer() {
    try {
      Path path =
          Path.of(
              this.context.config().resourceRoot(), "Common/Database/SpecialOfferCashShopInfo.xml");
      QuestRulesDao.Value value =
          QuestRulesDao.read(QuestRulesDao.document(path).getDocumentElement())
              .child("SpecialOfferCashShopInfo");
      return new Packet(
          16849,
          MiscProtocolCodec.encode(
              16849,
              Map.of(
                  "Info",
                  Map.of(
                      "Enable",
                      Boolean.parseBoolean(value.value("Enable")) ? 1L : 0L,
                      "StartTime",
                      value.value("StartTime"),
                      "EndTime",
                      value.value("EndTime")))));
    } catch (Exception failure) {
      throw new IllegalStateException("Read special-offer business configuration failed", failure);
    }
  }
}
