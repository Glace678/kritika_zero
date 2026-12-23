// 【模块职责】组装目录分页、商品清单和已有余额视图。
// 【上游入口与下游输出】FeatureHandler 分派普通目录请求并发布已有回复。
// 【线程模型与不变量】沿用所属玩家会话的状态和响应顺序。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对空页、正常分页及余额，不改商品价格。
// Catalog pages, product listings and balances. Owned by the same FeatureHandler session lifecycle.
package org.jfzr.feature;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.CashProductCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class FeatureCatalogRequests {
  private static final Logger log = LoggerFactory.getLogger(FeatureHandler.class);
  private final GameContext ctx;
  private final FeatureDb db;
  private final FeatureHandler handler;

  FeatureCatalogRequests(GameContext ctx, FeatureDb db, FeatureHandler handler) {
    this.ctx = ctx;
    this.db = db;
    this.handler = handler;
  }

  void onRequestCashInfo(Session clientSession) {
    long accountId = handler.resolveAccountId(clientSession);
    int cashPoint = this.db.cashPoint(accountId);
    int boundCashPoint = this.db.boundCashPoint(accountId);
    byte[] cashInfo = FeaturePackets.cashInfo(cashPoint, boundCashPoint);
    this.ctx.sendPacket(clientSession, new Packet(61256, cashInfo));
    log.info(
        "[shop] \u26050x7D77 \u2192 0xEF48 \u70b9\u5238\u5e94\u7b54\uff1a\u8d26\u53f7={}"
            + " \u70b9\u5238={} \u7ed1\u5b9a\u70b9\u5238={}\uff08{}B\uff09",
        new Object[] {accountId, cashPoint, boundCashPoint, cashInfo.length});
  }

  boolean onSmartShopRequest(
      Session clientSession, Packet packet, int onSmartShopRequestIndex) {
    List entries = this.buildElements(this.db.productsFeatured(FeatureConfig.SHOP_LIST_LIMIT, 0));
    byte[] newProductList = CashProductCodec.newProductList(0, entries, this.db.countFeatured());
    int number = FeatureConfig.SMART_REPLY_OP;
    if (onSmartShopRequestIndex == 60597) {
      number = FeatureConfig.SMART_REPLY_OP;
    }

    this.ctx.sendPacket(clientSession, new Packet(number, newProductList));
    log.info(
        "[shop] \u2605SMART_SHOP \u8bf7\u6c42 op=0x{} \u2192 \u56de\u590d op=0x{}\uff1a\u63a8\u8350"
            + " {} \u4ef6\uff08{}B\uff09",
        new Object[] {
          Integer.toHexString(onSmartShopRequestIndex).toUpperCase(),
          Integer.toHexString(number).toUpperCase(),
          entries.size(),
          newProductList.length
        });
    return true;
  }

  void onRequestNewList(Session clientSession, Packet packet) {
    List entries = this.buildElements(this.db.productsNew(FeatureConfig.SHOP_LIST_LIMIT, 0));

    for (CashProductCodec.Element element :
        (java.lang.Iterable<CashProductCodec.Element>) (java.lang.Iterable<?>) (entries)) {
      element.productTag = 4;
    }

    byte[] payload;
    if (FeatureConfig.SHOP_PRODUCT_LIST) {
      payload = CashProductCodec.newProductList(0, entries, entries.size());
      log.info(
          "[shop] \u26050x5BE6 \u2192 0xABE1 \u65b0\u54c1\u5217\u8868\uff08\u5e93\u914d\u7f6e"
              + " product_tag=4\uff09\uff1a{} \u4ef6\uff08{}B\uff09",
          entries.size(),
          payload.length);
    } else {
      payload = CashProductCodec.newProductList(0, Collections.emptyList(), 0);
      log.info(
          "[shop] \u26050x5BE6 \u2192 0xABE1"
              + " \u7a7a\u65b0\u54c1\u5217\u8868\uff08{}B\uff09\uff08-Djfzr.shop.productList=true"
              + " \u53ef\u5207\u771f\u5b9e\u5217\u8868\uff09",
          payload.length);
    }

    this.ctx.sendPacket(clientSession, new Packet(44001, payload));
    if (FeatureConfig.SHOP_PUSH_ALL_TABS && FeatureConfig.SHOP_PRODUCT_LIST) {
      int number = 0;

      for (int currentNumber : this.db.allCategoryIds()) {
        String categoryName = this.db.categoryName(currentNumber);
        if (categoryName != null) {
          List currentEntries =
              this.buildElements(this.db.productsByCategoryId(currentNumber, 9, true, 0));
          byte[] productList =
              CashProductCodec.productList(
                  0, currentEntries, categoryName, this.db.countByCategoryId(currentNumber));
          this.ctx.sendPacket(clientSession, new Packet(64256, productList));
          number++;
        }
      }

      log.info(
          "[shop] \u2605\u6253\u5f00\u5546\u57ce\uff1a\u5df2\u540c\u65f6\u4e0b\u53d1 {}"
              + " \u4e2a\u6807\u7b7e\u9875\u5217\u8868\uff08\u5404 9 \u4ef6\u4e0a\u9650\uff09",
          number);
    }
  }

  private List<CashProductCodec.Element> buildElements(List<FeatureDb.Product> productList) {
    ArrayList entries = new ArrayList();

    for (FeatureDb.Product currentProduct : productList) {
      CashProductCodec.Element element = new CashProductCodec.Element();
      element.oidProduct = currentProduct.oidProduct();
      element.productId = currentProduct.productId();
      element.productName =
          currentProduct.productName() != null && !currentProduct.productName().isEmpty()
              ? currentProduct.productName()
              : currentProduct.itemId();
      element.count = Math.max(1, currentProduct.itemCount());
      element.usableClass = currentProduct.usableClass();
      element.price = currentProduct.price();
      element.discountPrice = currentProduct.discountPrice();
      element.category = currentProduct.categoryId();
      element.expireProduct = currentProduct.expireProduct();
      element.kpointLimit = currentProduct.kpointLimit();
      element.accountMaxQuantity = currentProduct.accountMaxQuantity();
      element.purchaseInterval = currentProduct.purchaseInterval();
      element.refundable = currentProduct.isRefundable() != 0;
      element.presentable = currentProduct.isPresentable() != 0;
      element.cashUsable = currentProduct.isCashUsable() != 0;
      element.kpointUsable = currentProduct.isKPointUsable() != 0;
      element.mileageUsable = currentProduct.isMileageUsable() != 0;
      element.goldUsable = currentProduct.isGoldUsable() != 0;
      element.relationSortDesc = currentProduct.isRelationSortDesc() != 0;
      element.productType = currentProduct.productType();
      element.productTag = currentProduct.productTag();
      element.limitProductCount = currentProduct.limitProductCount();
      element.soldCount = currentProduct.soldCount();
      element.orderCategory = currentProduct.orderCategory();
      element.limitWeek = currentProduct.limitWeek() == null ? "" : currentProduct.limitWeek();
      element.limitTime = currentProduct.limitTime() == null ? "" : currentProduct.limitTime();
      element.buyableVip = currentProduct.isBuyableVip() != 0;
      element.salePeriodMicros =
          CashProductCodec.salePeriodFromDb(
              currentProduct.salePeriodStart(), currentProduct.salePeriodEnd());
      entries.add(element);
    }

    return entries;
  }

  static int catalogOffset(int page, int limit) {
    if (limit < 1) {
      return -1;
    }

    long offset = (Math.max(1L, page) - 1) * limit;
    return offset > Integer.MAX_VALUE ? -1 : (int) offset;
  }

  private List<FeatureDb.Product> catalogPageProducts(
      int number, int number2, int offset, String text) {
    if (offset < 0) {
      return Collections.emptyList();
    }
    if (number == 601) {
      return this.db.productsFeatured(number2, offset);
    }
    if (number > 0 && text != null) {
      return this.db.productsByCategoryId(number, number2, true, offset);
    }
    if (number == 0) {
      return this.db.productsByCategoryId(number, number2, false, offset);
    }
    return Collections.emptyList();
  }

  private byte[] populatedCatalogPage(
      int number, int number2, int number3, int localNumber, int offset) {
    byte[] payload;
    String text = number > 0 ? this.db.categoryName(number) : null;
    List<FeatureDb.Product> pageProducts = catalogPageProducts(number, number2, offset, text);
    List entries = this.buildElements(pageProducts);
    String currentText = "ALL_ITEM";
    if (number > 0) {
      String categoryName = this.db.categoryName(number);
      if (categoryName != null) {
        currentText = categoryName;
      }
    }

    if (number > 0) {
      String currentCategoryName = this.db.categoryName(number);
      if (currentCategoryName != null) {
        currentText = currentCategoryName;
      }
    }

    int number4 = number == 601 ? this.db.countFeatured() : this.db.countByCategoryId(number);
    boolean enabled = number3 != 64256;
    payload =
        enabled
            ? CashProductCodec.newProductList(0, entries, number4)
            : CashProductCodec.productList(0, entries, currentText, number4);
    log.info(
        "[shop] 0x9BE5 -> 0x{} category={} name={} replyCategory={} page={} limit={} count={}"
            + " total={} ({}B)",
        new Object[] {
          Integer.toHexString(number3),
          number,
          text,
          currentText,
          localNumber,
          number2,
          entries.size(),
          number4,
          payload.length
        });
    return payload;
  }

  void onProductList(Session clientSession, Packet packet) {
    int number = 0;
    int currentNumber = 0;
    int localNumber = 1;
    if (packet.bodyLength() >= 28) {
      byte[] currentBody = packet.body();
      localNumber =
          currentBody[8] & 255
              | (currentBody[9] & 255) << 8
              | (currentBody[10] & 255) << 16
              | (currentBody[11] & 255) << 24;
      currentNumber =
          currentBody[12] & 255
              | (currentBody[13] & 255) << 8
              | (currentBody[14] & 255) << 16
              | (currentBody[15] & 255) << 24;
      number =
          currentBody[16] & 255
              | (currentBody[17] & 255) << 8
              | (currentBody[18] & 255) << 16
              | (currentBody[19] & 255) << 24;
    }

    int number2 =
        currentNumber > 0 && currentNumber <= 200 ? currentNumber : FeatureConfig.SHOP_LIST_LIMIT;
    int offset = catalogOffset(localNumber, number2);
    int number3;
    if (number == 601) {
      number3 = FeatureConfig.SMART_REPLY_OP;
    } else {
      if (FeatureConfig.SHOP_LIST_AS_NEW) {
        number3 = '\uabe1';
      } else {
        number3 = '\ufb00';
      }
    }

    byte[] payload;
    if (FeatureConfig.SHOP_PRODUCT_LIST) {
      payload = populatedCatalogPage(number, number2, number3, localNumber, offset);
    } else {
      String localText = number > 0 ? this.db.categoryName(number) : null;
      if (localText == null) {
        localText = "ALL_ITEM";
      }

      payload =
          number3 == 64256
              ? CashProductCodec.productList(0, Collections.emptyList(), localText, 0)
              : CashProductCodec.newProductList(0, Collections.emptyList(), 0);
      log.info(
          "[shop] 0x9BE5 -> 0x{} empty category={} ({}B)",
          new Object[] {Integer.toHexString(number3), number, payload.length});
    }

    this.ctx.sendPacket(clientSession, new Packet(number3, payload));
  }
}
