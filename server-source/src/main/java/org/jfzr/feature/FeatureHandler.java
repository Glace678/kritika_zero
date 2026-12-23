// 【模块职责】协调本地商店、会员、仓储、扩容等原生功能请求。
// 【上游入口与下游输出】GameHandler 调用，校验当前会话后调用 FeatureService 与 FeatureDb。
// 【线程模型与不变量】会话网络发布与后台定时诊断分开管理，关闭时停止后台任务。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩功能前核对对应 opcode、购买限制和到账失败分支。

package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.CashProductCodec;
import org.jfzr.protocol.InventoryBuilder;
import org.jfzr.protocol.InventoryCapacitySync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.jfzr.util.SlotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureHandler {
  private static final Logger log = LoggerFactory.getLogger(FeatureHandler.class);
  public static final int OP_REQUEST_CASH_INFO = 32119;
  public static final int OP_REQUEST_NEW_LIST = 23526;
  public static final int OP_REQUEST_PRODUCT_LIST = 39909;
  public static final int OP_NEW_LIST_RESULT = 44001;
  public static final int OP_PURCHASE_PRODUCT = 49933;
  public static final int OP_EXPAND_INVENTORY = 25353;
  public static final int OP_REQUEST_STORAGE = 49569;
  public static final int OP_MOVE_TO_INVENTORY = 47580;
  public static final int OP_CHANGE_VISIBLE_AVATAR = 16273;
  public static final int OP_UPDATE_MEMBERSHIP = 5827;
  private final GameContext ctx;
  private final FeatureDb db;
  private final FeatureService service;
  private final Runnable stopAdmin;
  private final Runnable stopDaily;
  private static final int CLAIM_RESULT_SUCCESS = parseOr("jfzr.storage.claimResult", 0);

  public FeatureHandler(GameContext inputCtx) {
    this.ctx = inputCtx;
    this.db = new FeatureDb(inputCtx.database());
    this.service = new FeatureService(this.db);
    String resource = inputCtx.config().effectiveResourceRoot();
    if (resource != null && !resource.isBlank()) {
      var root = java.nio.file.Path.of(resource);
      if (java.nio.file.Files.isRegularFile(root.resolve("Common/Database/GuildInfo.xml"))) {
        try {
          SoloGuildProgress.configure(inputCtx.database(), AppearanceCatalog.load(root));
        } catch (Exception failure) {
          throw new IllegalStateException("Load avatar and guild rules", failure);
        }
      }
    }
    this.stopAdmin = AdminDbConsole.start(inputCtx.database());
    try {
      this.stopDaily = DailyTimer.start(inputCtx, this);
    } catch (RuntimeException ex) {
      this.stopAdmin.run();
      throw ex;
    }
  }

  public void close() {
    stopDaily.run();
    stopAdmin.run();
  }

  public long resolveAccountId(Session clientSession) {
    String name = clientSession.account();
    if (name == null || name.isBlank()) {
      return -1;
    }

    try {
      AccountDao.Account account = ctx.accounts().findOrCreate(name, "");
      return account == null ? -1 : account.id();
    } catch (RuntimeException error) {
      log.warn("[feature] account lookup failed", error);
      return -1;
    }
  }

  public FeatureService service() {
    return this.service;
  }

  public FeatureDb db() {
    return this.db;
  }

  private void acceptWardrobeVisibility(Session clientSession, Packet packet) {
    try {
      if (!WearSync.selected(ctx, clientSession)) {
        return;
      }

      Phase3Gear.visibility(
          ctx.database(),
          clientSession.characterId(),
          org.jfzr.protocol.PlayerEquipInfoBuilder.visibility(packet));
      WearSync.publish(ctx, clientSession);
    } catch (IllegalArgumentException rejected) {
      log.info("[avatar] visibility rejected: {}", rejected.getMessage());
    }
  }

  public boolean onUplink(Session clientSession, Packet packet) {
    int opcode = packet.opcode();
    switch (opcode) {
      case 5827:
        this.onMembershipPurchase(clientSession, packet);
        return true;
      case 16273:
        acceptWardrobeVisibility(clientSession, packet);
        return true;
      case 17583:
      case 38279:
      case 60597:
        log.info(
            "[shop] \u2605\u6536\u5230 SMART_SHOP \u4e0a\u884c"
                + " op=0x{}\uff08{}B\uff09\u542f\u7528={}",
            new Object[] {
              Integer.toHexString(opcode).toUpperCase(),
              packet.bodyLength(),
              FeatureConfig.SHOP_SMART
            });
        return FeatureConfig.SHOP_SMART && this.onSmartShopRequest(clientSession, packet, opcode);
      case 23526:
        this.onRequestNewList(clientSession, packet);
        return true;
      case 25353:
        this.onExpandInventory(clientSession, packet);
        return true;
      case 32119:
        this.onRequestCashInfo(clientSession);
        return true;
      case 39909:
        this.onProductList(clientSession, packet);
        return true;
      case 47580:
        this.onClaim(clientSession, packet);
        return true;
      case 49569:
        log.info(
            "[storage] 0xC1A1 \u8bf7\u6c42 {}B body={}",
            packet.bodyLength(),
            Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 48)));
        if (this.storageProbe(clientSession, packet)) {
          return true;
        }

        if (FeatureConfig.STORAGE_LIST_REPLY) {
          this.onRequestStorageList(clientSession, packet);
        } else {
          this.logUnhandled(
              clientSession,
              packet,
              "\u4fdd\u5b58\u7bb1\u5217\u8868\uff08\u5f00\u5173\u5173\u95ed\uff09");
        }

        return true;
      case 49933:
        this.onPurchase(clientSession, packet);
        return true;
      default:
        return false;
    }
  }

  private void onRequestCashInfo(Session clientSession) {
    long accountId = this.resolveAccountId(clientSession);
    int cashPoint = this.db.cashPoint(accountId);
    int boundCashPoint = this.db.boundCashPoint(accountId);
    byte[] cashInfo = FeaturePackets.cashInfo(cashPoint, boundCashPoint);
    this.ctx.sendPacket(clientSession, new Packet(61256, cashInfo));
    log.info(
        "[shop] \u26050x7D77 \u2192 0xEF48 \u70b9\u5238\u5e94\u7b54\uff1a\u8d26\u53f7={}"
            + " \u70b9\u5238={} \u7ed1\u5b9a\u70b9\u5238={}\uff08{}B\uff09",
        new Object[] {accountId, cashPoint, boundCashPoint, cashInfo.length});
  }

  public boolean onSmartShopRequest(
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

  private void onRequestNewList(Session clientSession, Packet packet) {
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

  private void onProductList(Session clientSession, Packet packet) {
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

  private void logUnhandled(Session clientSession, Packet packet, String logUnhandledKey) {
    log.info(
        "[feature] \u6536\u5230 {} {}B\uff08\u5b57\u7b26={}\uff09\u2014\u2014 {}\uff1bbody={}",
        new Object[] {
          logUnhandledKey,
          packet.bodyLength(),
          clientSession.characterId(),
          "\u8bb0\u5f55\u5f85\u53d6\u8bc1",
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 96))
        });
  }

  private void onSoloPurchase(
      Session clientSession, long accountId, long characterId, byte[] currentBody) {
    try {
      var rd = new org.jfzr.protocol.PacketReader(currentBody);
      long oid = rd.u32();
      String target = org.jfzr.protocol.QuestCodec.readString(rd);
      int type = (int) rd.u32();
      long coupon = rd.u64();
      long desired = rd.u32();
      var product = this.db.productByOid(oid);
      var role = this.ctx.characters().findById(characterId);
      if ((rd.remaining() != 0 && rd.remaining() != 3)
          || product == null
          || role == null
          || !target.isEmpty() && !target.equals(role.name())
          || coupon != 0
          || type != product.productType()
          || desired != product.price()) {
        this.sendPurchaseResult(clientSession, 1, type, false);
        return;
      }
      var result = this.service.purchase(accountId, characterId, product.productId());
      this.sendPurchaseResult(clientSession, result.ok() ? 0 : 1, type, false);
      if (result.ok()) {
        this.onRequestCashInfo(clientSession);
      }
      return;
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      this.sendPurchaseResult(clientSession, 1, 0, false);
      return;
    }
  }

  private void onPurchase(Session clientSession, Packet packet) {
    long accountId = this.resolveAccountId(clientSession);
    long characterId = (long) clientSession.characterId();
    byte[] currentBody = packet.body();
    log.info(
        "[shop] 0xC30D \u8d2d\u4e70\u8bf7\u6c42 {}B hex={} strings={}",
        new Object[] {
          packet.bodyLength(),
          Hex.toHex(currentBody, 0, Math.min(packet.bodyLength(), 128)),
          printable(currentBody)
        });
    if (this.db.soloEnabled()) {
      this.onSoloPurchase(clientSession, accountId, characterId, currentBody);
      return;
    }
    FeatureDb.Product currentProduct = null;
    if (currentBody.length >= 4) {
      long identifier =
          (long) currentBody[0] & 255L
              | ((long) currentBody[1] & 255L) << 8
              | ((long) currentBody[2] & 255L) << 16
              | ((long) currentBody[3] & 255L) << 24;
      currentProduct = this.db.productByOid(identifier);
      log.info(
          "[shop] 0xC30D OidProduct={} \u21d2 \u5546\u54c1={}",
          identifier,
          currentProduct == null ? "(\u672a\u547d\u4e2d)" : currentProduct.productId());
    }

    String text =
        currentProduct != null
            ? currentProduct.productId()
            : findProductId(currentBody, this.db.productIds());
    if (text == null) {
      text = this.matchMembership(currentBody);
    }

    if (text == null) {
      log.warn(
          "[shop] 0xC30D"
              + " \u672a\u5339\u914d\u5230\u5546\u54c1/\u4f1a\u5458\u6807\u8bc6\uff08{}B\uff09",
          packet.bodyLength());
      this.sendPurchaseResult(clientSession, 1, 0, false);
    } else {
      FeatureService.Result currentResult = this.service.purchase(accountId, characterId, text);
      log.info(
          "[shop] 0xC30D \u8d2d\u4e70 product={} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09",
          new Object[] {
            text, currentResult.ok(), currentResult.message(), currentResult.cashAfter()
          });
      this.sendPurchaseResult(clientSession, currentResult.ok() ? 0 : 1, 0, false);
      if (currentResult.ok()) {
        this.onRequestCashInfo(clientSession);
        FeatureDb.Product localProduct = this.db.product(text);
        if (localProduct != null && "MEMBERSHIP".equalsIgnoreCase(localProduct.category())) {
          this.pushMembership(clientSession);
        }
      }
    }
  }

  private void onExpandInventory(Session clientSession, Packet packet) {
    if (clientSession.characterId() > 0 && packet.bodyLength() == 3) {
      InventoryCapacityDao.Purchase currentPurchase;
      try {
        currentPurchase =
            new InventoryCapacityDao(this.ctx.database())
                .purchase(
                    (long) clientSession.characterId(),
                    this.resolveAccountId(clientSession),
                    UUID.randomUUID().toString());
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[inventory-expand] purchase failed char={}: {}",
            clientSession.characterId(),
            runtimeException.getMessage());
        this.sendPurchaseResult(clientSession, 9, 0, false);
        return;
      }

      String currentCode = currentPurchase.code();

      byte flag =
          switch (currentCode) {
            case "OK" -> 0;
            case "MAXIMUM" -> 5;
            case "NO_CASH" -> 7;
            default -> 9;
          };
      if (currentPurchase.ok()) {
        InventoryCapacitySync.publish(this.ctx, clientSession);
        this.onRequestCashInfo(clientSession);
      }

      this.sendPurchaseResult(clientSession, flag, currentPurchase.productType(), false);
      log.info(
          "[inventory-expand] char={} code={} slots={} cash={}",
          new Object[] {
            clientSession.characterId(),
            currentPurchase.code(),
            currentPurchase.state().slots(),
            currentPurchase.cash()
          });
    } else {
      this.sendPurchaseResult(clientSession, 9, 0, false);
    }
  }

  private void sendPurchaseResult(
      Session clientSession,
      int sendPurchaseResultIndex,
      int inputSendPurchaseResultIndex,
      boolean enabled) {
    try {
      byte[] purchaseResult =
          FeaturePackets.purchaseResult(
              sendPurchaseResultIndex, inputSendPurchaseResultIndex, enabled, 0L);
      this.ctx.sendPacket(clientSession, new Packet(1425, purchaseResult));
      log.info(
          "[shop] \u26050x0591 \u8d2d\u4e70\u7ed3\u679c\u5df2\u56de\uff1aResult={} ProductType={}"
              + " IsPresent={}\uff08{}B\uff09",
          new Object[] {
            sendPurchaseResultIndex, inputSendPurchaseResultIndex, enabled, purchaseResult.length
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[shop] 0x0591 \u56de\u5305\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private String matchMembership(byte[] payload) {
    String text = new String(payload, StandardCharsets.ISO_8859_1);
    String currentText = new String(payload, StandardCharsets.UTF_16LE);
    boolean enabled = false;

    for (String localText :
        new String[] {"MemberShip", "Membership", "MEMBERSHIP", "Cash_Contract_Membership"}) {
      if (text.contains(localText) || currentText.contains(localText)) {
        enabled = true;
        break;
      }
    }

    if (!enabled) {
      return null;
    } else {
      String text2 = "JFZR_Membership_30D";
      if (text.contains("180") || currentText.contains("180")) {
        text2 = "JFZR_Membership_180D";
      }

      if (text.contains("365") || currentText.contains("365")) {
        text2 = "JFZR_Membership_365D";
      }

      return text2;
    }
  }

  static String printable(byte[] payload) {
    StringBuilder textBuilder = new StringBuilder();
    StringBuilder currentTextBuilder = new StringBuilder();

    for (byte flag : payload) {
      int number = flag & 255;
      if (number >= 32 && number < 127) {
        currentTextBuilder.append((char) number);
      } else {
        if (currentTextBuilder.length() >= 4) {
          textBuilder.append((CharSequence) currentTextBuilder).append('|');
        }

        currentTextBuilder.setLength(0);
      }
    }

    if (currentTextBuilder.length() >= 4) {
      textBuilder.append((CharSequence) currentTextBuilder);
    }

    String index = new String(payload, StandardCharsets.UTF_16LE);
    StringBuilder localTextBuilder = new StringBuilder();

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      char character = index.charAt(currentIndex);
      if (character >= ' ' && character < 127) {
        localTextBuilder.append(character);
      } else {
        localTextBuilder.append(' ');
      }
    }

    String[] split = localTextBuilder.toString().split(" +");

    for (String text : split) {
      if (text.length() >= 5) {
        textBuilder.append("U16:").append(text).append('|');
      }
    }

    return textBuilder.toString();
  }

  private void onMembershipPurchase(Session clientSession, Packet packet) {
    byte[] currentBody = packet.body();
    int number = currentBody.length > 0 ? (currentBody[0] & 255) - 87 : 0;
    String[] parts =
        new String[] {"JFZR_Membership_30D", "JFZR_Membership_180D", "JFZR_Membership_365D"};
    if (number < 0 || number > 2) {
      number = 0;
    }

    String text = parts[number];
    log.info(
        "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70\u8bf7\u6c42 tier={} pid={} body={}",
        new Object[] {number, text, Hex.toHex(currentBody, 0, Math.min(currentBody.length, 32))});
    long accountId = this.resolveAccountId(clientSession);
    FeatureService.Result currentResult =
        this.service.purchase(accountId, (long) clientSession.characterId(), text);
    log.info(
        "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70 {} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09",
        new Object[] {
          text, currentResult.ok(), currentResult.message(), currentResult.cashAfter()
        });
    if (currentResult.ok()) {
      this.onRequestCashInfo(clientSession);
      if (clientSession.playerSerial() != 0) {
        this.pushMembership(clientSession);
      } else {
        this.pushMembershipAccount(clientSession);
      }
    }
  }

  private void onClaim(Session clientSession, Packet packet) {
    long characterId = (long) clientSession.characterId();
    byte[] currentBody = packet.body();
    long identifier = -1L;
    int number = -1;
    if (currentBody != null && currentBody.length >= 12) {
      identifier =
          (long) i32(currentBody, 0) & 4294967295L
              | ((long) i32(currentBody, 4) & 4294967295L) << 32;
      number = i32(currentBody, 8);
    }

    log.info(
        "[storage] 0xB9DC \u9886\u53d6\u8bf7\u6c42 orderNumber={} category={}({}) len={}",
        new Object[] {identifier, number, storageTabName(number), packet.bodyLength()});
    if (identifier < 0L) {
      log.warn(
          "[storage] 0xB9DC \u672a\u89e3\u6790\u51fa orderNumber\uff08{}B\uff09\uff1a{}",
          packet.bodyLength(),
          Hex.toHex(currentBody, 0, Math.min(currentBody == null ? 0 : currentBody.length, 96)));
      this.ctx.sendPacket(
          clientSession, new Packet(35415, FeaturePackets.moveToInventoryResult(2, 0L)));
    } else {
      FeatureService.ClaimResult claimResult =
          this.service.claimWithChanges(
              this.resolveAccountId(clientSession), characterId, identifier, number);
      FeatureService.Result currentResult = claimResult.result();
      log.info(
          "[storage] 0xB9DC \u9886\u53d6 storage={} \u21d2 {} {}",
          new Object[] {identifier, currentResult.ok(), currentResult.message()});

      for (FeatureDb.InventoryChange inventoryChange : claimResult.changes()) {
        this.ctx.sendPacket(
            clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
        log.info(
            "[storage] acquired order={} row={} tab={} slot={} stack={} added={}",
            new Object[] {
              identifier,
              inventoryChange.item().id(),
              inventoryChange.item().tab(),
              inventoryChange.item().slot(),
              inventoryChange.item().count(),
              inventoryChange.added()
            });
      }

      int currentNumber =
          currentResult.ok() ? CLAIM_RESULT_SUCCESS : claimFailureCode(currentResult.message());
      long currentIdentifier = 0L;
      byte[] moveToInventoryResult =
          FeaturePackets.moveToInventoryResult(currentNumber, currentIdentifier);
      this.ctx.sendPacket(clientSession, new Packet(35415, moveToInventoryResult));
      log.info(
          "[storage] \u26050x8A57"
              + " \u9886\u53d6\u7ed3\u679c\u4e0b\u53d1\uff08{}B\uff09\uff1aresultType={}"
              + " storage={}",
          new Object[] {moveToInventoryResult.length, currentNumber, identifier});
    }
  }

  private static int claimFailureCode(String claimFailureCodeKey) {
    String text = claimFailureCodeKey == null ? "" : claimFailureCodeKey;
    if (text.contains("\u80cc\u5305")) {
      return 1;
    } else if (text.contains("\u65e0\u6b64") || text.contains("NO_ITEM")) {
      return 2;
    } else {
      return text.contains("\u5df2\u9886\u53d6") ? 4 : 2;
    }
  }

  private static int parseOr(String orKey, int inputOffset) {
    try {
      return Integer.parseInt(System.getProperty(orKey, String.valueOf(inputOffset)).trim());
    } catch (RuntimeException runtimeException) {
      return inputOffset;
    }
  }

  private static final DateTimeFormatter STORAGE_DATE =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private FeaturePackets.PurchaseEntry storagePurchaseEntry(
      FeatureDb.StorageRow storageRow, long between) {
    FeaturePackets.PurchaseEntry purchaseEntry = new FeaturePackets.PurchaseEntry();
    purchaseEntry.orderNumber = storageRow.id();
    purchaseEntry.count = Math.max(1, storageRow.stackCount());
    purchaseEntry.isPresent = false;
    purchaseEntry.purchaseMicros = between;

    if (storageRow.at() != null && !storageRow.at().isBlank()) {
      try {
        LocalDateTime purchased = LocalDateTime.parse(storageRow.at(), STORAGE_DATE);
        purchaseEntry.purchaseMicros = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, purchased);
      } catch (java.time.format.DateTimeParseException invalidDate) {
        log.warn("[storage] Invalid stored purchase date for order {}; using list timestamp", storageRow.id());
      }
    }

    FeatureDb.Product currentProduct = this.db.product(storageRow.itemId());
    if (currentProduct == null) {
      currentProduct = this.db.productByItemRow(storageRow.itemRowId());
    }

    String productId =
        currentProduct != null
                && currentProduct.productId() != null
                && !currentProduct.productId().isEmpty()
            ? currentProduct.productId()
            : storageRow.itemId();
    String productName =
        currentProduct != null
                && currentProduct.productName() != null
                && !currentProduct.productName().isEmpty()
            ? currentProduct.productName()
            : productId;
    purchaseEntry.productId = productId;
    purchaseEntry.productName = productName;
    purchaseEntry.pkgProductId = productId;
    purchaseEntry.pkgProductName = productName;
    purchaseEntry.pkgCount = purchaseEntry.count;
    if (currentProduct != null) {
      purchaseEntry.oidProduct = currentProduct.oidProduct();
      purchaseEntry.pkgOidProduct = currentProduct.oidProduct();
      purchaseEntry.price = currentProduct.price();
      purchaseEntry.usedCash = currentProduct.price();
      purchaseEntry.expireProduct = currentProduct.expireProduct();
      purchaseEntry.pkgExpireProduct = currentProduct.expireProduct();
    }
    return purchaseEntry;
  }

  private void onRequestStorageList(Session clientSession, Packet packet) {
    try {
      int number = 1;
      int currentNumber = 50;
      int localNumber = 1;
      byte[] currentBody = packet.body();
      if (currentBody != null && currentBody.length >= 12) {
        localNumber = Math.max(1, i32(currentBody, 0));
        currentNumber = i32(currentBody, 4);
        number = i32(currentBody, 8);
      }

      if (currentNumber <= 0 || currentNumber > 200) {
        currentNumber = 50;
      }

      long characterId = (long) clientSession.characterId();
      LocalDateTime localDateTime = LocalDateTime.now();
      long between = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, localDateTime);
      String currentStorageTabName = storageTabName(number);
      if (!"1".equals(System.getProperty("jfzr.storage.entries", "1"))) {
        byte[] storageList = FeaturePackets.storageList(localNumber, localDateTime);
        this.ctx.sendPacket(clientSession, new Packet(14931, storageList));
        log.info(
            "[storage] \u26050x3A53 \u7a7a\u5217\u8868\uff08{}B\uff09\uff1acat={}({})"
                + " page={}\uff08entries \u672a\u542f\u7528\uff0c-Djfzr.storage.entries=1"
                + " \u5f00\u542f\uff09",
            new Object[] {storageList.length, number, currentStorageTabName, localNumber});
        return;
      }

      List entries = this.db.storage(characterId, true);
      ArrayList currentEntries = new ArrayList();
      long identifier = ((long) localNumber - 1L) * (long) currentNumber;
      long currentIdentifier = identifier + (long) currentNumber;
      int number2 = 0;

      for (FeatureDb.StorageRow storageRow :
          (java.lang.Iterable<FeatureDb.StorageRow>) (java.lang.Iterable<?>) (entries)) {
        if (tabMatches(storageRow.tab(), currentStorageTabName)) {
          if ((long) number2 >= identifier && (long) number2 < currentIdentifier) {
            number2++;
            FeaturePackets.PurchaseEntry purchaseEntry = storagePurchaseEntry(storageRow, between);
            currentEntries.add(purchaseEntry);
          } else {
            number2++;
          }
        }
      }

      byte[] storageListFull =
          FeaturePackets.storageListFull(
              0, false, number2, currentEntries.isEmpty() ? 0 : 1, number, currentEntries, between);
      this.ctx.sendPacket(clientSession, new Packet(14931, storageListFull));
      log.info(
          "[storage] \u26050x3A53 \u4e0b\u53d1\uff08{}B\uff09\uff1acat={}({}) page={}"
              + " \u5206\u9875[{}) \u672c\u9875 {} \u9879",
          new Object[] {
            storageListFull.length,
            number,
            currentStorageTabName,
            localNumber,
            currentIdentifier,
            currentEntries.size()
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[storage] 0x3A53 \u4e0b\u53d1\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private static String storageTabName(int storageTabNameIndex) {
    switch (storageTabNameIndex) {
      case 2:
        return "PLAYER";
      case 3:
        return "EVENT";
      default:
        return "ACCOUNT";
    }
  }

  private static boolean tabMatches(String tabMatchesKey, String inputTabMatchesKey) {
    String text =
        tabMatchesKey != null
                && !tabMatchesKey.isEmpty()
                && !"PURCHASE".equalsIgnoreCase(tabMatchesKey)
            ? tabMatchesKey
            : "ACCOUNT";
    return text.equalsIgnoreCase(inputTabMatchesKey);
  }

  private static int i32(byte[] payload, int i32Index) {
    return payload[i32Index] & 0xFF
        | (payload[i32Index + 1] & 0xFF) << 8
        | (payload[i32Index + 2] & 0xFF) << 16
        | (payload[i32Index + 3] & 0xFF) << 24;
  }

  private boolean storageProbe(Session clientSession, Packet packet) {
    String text = FeatureConfig.STORAGE_PROBE;
    if (text != null && !text.isBlank() && !"off".equalsIgnoreCase(text)) {
      try {
        byte[] payload;
        if ("short".equalsIgnoreCase(text)) {
          payload = new byte[] {1};
        } else if (text.startsWith("zeros:")) {
          int number = Integer.parseInt(text.substring(6).trim());
          payload = new byte[Math.max(0, Math.min(number, 4096))];
        } else {
          if (!text.startsWith("hex:")) {
            log.warn("[storage] \u672a\u77e5\u63a2\u9488\u6a21\u5f0f {}", text);
            return false;
          }

          String currentText = text.substring(4).replace(" ", "");
          payload = new byte[currentText.length() / 2];

          for (byte flag = 0; flag + 1 < currentText.length(); flag += 2) {
            payload[flag / 2] = (byte) Integer.parseInt(currentText.substring(flag, flag + 2), 16);
          }
        }

        this.ctx.sendPacket(clientSession, new Packet(14931, payload));
        log.info(
            "[storage] \u2605\u63a2\u9488\u5df2\u56de 0x3A53 mode={} len={} body={}",
            new Object[] {
              text, payload.length, Hex.toHex(payload, 0, Math.min(payload.length, 64))
            });
        return true;
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[storage] \u63a2\u9488\u56de\u5305\u5931\u8d25: {}", runtimeException.getMessage());
        return false;
      }
    } else {
      return false;
    }
  }

  static String findProductId(byte[] payload, List<String> entries) {
    if (payload != null && payload.length != 0) {
      String text = new String(payload, StandardCharsets.ISO_8859_1);
      String currentText = new String(payload, StandardCharsets.UTF_16LE);
      String localText = null;

      for (String text2 : entries) {
        if (text2 != null
            && text2.length() >= 4
            && (text.contains(text2) || currentText.contains(text2))
            && (localText == null || text2.length() > localText.length())) {
          localText = text2;
        }
      }

      return localText;
    } else {
      return null;
    }
  }

  private String inventoryCharacterName(Session clientSession) {
    String text = null;

    try {
      for (CharacterDao.Character character :
          this.ctx.characters().listByLogin(clientSession.account())) {
        if (character.id() == (long) clientSession.characterId()) {
          text = character.name();
          break;
        }
      }
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[inventory] \u89e3\u6790\u89d2\u8272\u540d\u5931\u8d25: {}",
          runtimeException.getMessage());
    }
    return text;
  }

  private void sendDynamicInventory(Session clientSession, String text) {
    TreeMap<Integer, List<InventoryDao.Item>> itemByKey = new TreeMap<>();
    int number = 0;

    for (FeatureDb.InvRow invRow : this.db.inventory((long) clientSession.characterId())) {
      if (!invRow.equipped() && invRow.slot() >= 0) {
        int currentTab = invRow.tab();
        long identifier = invRow.id();
        itemByKey
            .computeIfAbsent(currentTab, inputNumber -> new ArrayList<>())
            .add(
                new InventoryDao.Item(
                    invRow.id(),
                    (long) clientSession.characterId(),
                    SlotKey.of(invRow.slot()),
                    invRow.slot(),
                    identifier,
                    0L,
                    invRow.itemId(),
                    invRow.itemRowId(),
                    "LOW",
                    100.0,
                    invRow.count(),
                    invRow.equipped()));
        number++;
      }
    }

    int currentNumber = 0;

    for (int index = 0; index < 13; index++) {
      List entries = itemByKey.getOrDefault(index, List.of());
      int localNumber =
          new InventoryCapacityDao(this.db.database())
              .capacity((long) clientSession.characterId(), index);
      byte[] build =
          InventoryBuilder.build(clientSession.account(), text, index, entries, localNumber);
      if (build == null) {
        log.warn("[inventory] \u9875 {} \u6784\u9020\u5931\u8d25", index);
      } else {
        this.ctx.sendPacket(clientSession, new Packet(63012, build));
        currentNumber++;
        if (!entries.isEmpty()) {
          log.info(
              "[inventory]   \u2605\u9875 {} \u4e0b\u53d1 {} \u4ef6 ({}B)",
              new Object[] {index, entries.size(), build.length});
        }
      }
    }

    log.info(
        "[inventory] \u2605\u52a8\u6001\u80cc\u5305\u5df2\u4e0b\u53d1\uff1a\u89d2\u8272={}"
            + " \u7269\u54c1={} \u4ef6\uff0c\u5171 {} \u9875",
        new Object[] {text, number, currentNumber});
  }

  public void pushInventory(Session clientSession) {
    if (!FeatureConfig.INVENTORY_DYNAMIC
        || clientSession == null
        || clientSession.characterId() <= 0) {
      return;
    }
    String text = inventoryCharacterName(clientSession);
    if (text == null) {
      log.info(
          "[inventory]"
              + " \u52a8\u6001\u80cc\u5305\u8df3\u8fc7\uff1a\u672a\u89e3\u6790\u5230\u89d2\u8272\uff08id={}\uff09",
          clientSession.characterId());
    } else {
      sendDynamicInventory(clientSession, text);
    }
  }

  public void scheduleMembership(Session clientSession) {
    if (FeatureConfig.VIP_MEMBERSHIP_FRAME && clientSession != null) {
      try {
        clientSession
            .channel()
            .eventLoop()
            .schedule(
                () -> {
                  if (clientSession.channel().isActive()) {
                    this.pushMembership(clientSession);
                  }
                },
                FeatureConfig.VIP_MEMBERSHIP_DELAY_MS,
                TimeUnit.MILLISECONDS);
        log.info(
            "[vip] \u5df2\u5b89\u6392 {}ms \u540e\u4e0b\u53d1 0x4637 \u4f1a\u5458\u5e27",
            FeatureConfig.VIP_MEMBERSHIP_DELAY_MS);
      } catch (RuntimeException runtimeException) {
        log.warn("[vip] \u5b89\u6392 0x4637 \u5931\u8d25: {}", runtimeException.getMessage());
      }
    }
  }

  public void onUseItem(Session clientSession, Packet packet) {
    ConsumableUseService.use(this.ctx, clientSession, packet);
  }

  private void sendMoveResult(Session clientSession, int sendMoveResultIndex) {
    try {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(8);

      for (int index = 0; index < 4; index++) {
        payloadStream.write(sendMoveResultIndex >>> 8 * index & 0xFF);
      }

      byte[] toByteArray = payloadStream.toByteArray();
      this.ctx.sendPacket(clientSession, new Packet(1645, toByteArray));
      log.info("[move] 0x066D Result={} ({}B)", sendMoveResultIndex, toByteArray.length);
    } catch (RuntimeException runtimeException) {
      log.warn("[move] \u7ed3\u679c\u5e27\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private void sendSwapResult(Session clientSession, int sendSwapResultIndex) {
    try {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(8);

      for (int index = 0; index < 4; index++) {
        payloadStream.write(sendSwapResultIndex >>> 8 * index & 0xFF);
      }

      byte[] toByteArray = payloadStream.toByteArray();
      this.ctx.sendPacket(clientSession, new Packet(63630, toByteArray));
      log.info("[move] 0xF88E Result={} ({}B)", sendSwapResultIndex, toByteArray.length);
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[move] \u4ea4\u6362\u7ed3\u679c\u5e27\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private void sendRearrange(
      Session clientSession,
      int sendRearrangeIndex,
      int inputSendRearrangeIndex,
      int localSendRearrangeIndex,
      int sendRearrangeIndex2) {
    try {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(32);
      payloadStream.write(sendRearrangeIndex & 0xFF);
      payloadStream.write(sendRearrangeIndex >>> 8 & 0xFF);
      payloadStream.write(sendRearrangeIndex >>> 16 & 0xFF);
      payloadStream.write(sendRearrangeIndex >>> 24 & 0xFF);
      payloadStream.write(119);
      payloadStream.write(200);
      payloadStream.write(60);
      payloadStream.write(57);
      if (FeatureConfig.REARRANGE_FLAT) {
        payloadStream.write(1);
        payloadStream.write(0);
        payloadStream.write(0);
        payloadStream.write(0);
        payloadStream.write(98);
        payloadStream.write(83);
      } else {
        payloadStream.write(211);
        payloadStream.write(203);
      }

      payloadStream.write(154);
      payloadStream.write(179);
      payloadStream.write(inputSendRearrangeIndex & 0xFF);
      payloadStream.write(inputSendRearrangeIndex >>> 8 & 0xFF);
      payloadStream.write(localSendRearrangeIndex & 0xFF);
      payloadStream.write(localSendRearrangeIndex >>> 8 & 0xFF);
      payloadStream.write(sendRearrangeIndex2 & 0xFF);
      payloadStream.write(0);
      payloadStream.write(0);
      payloadStream.write(0);
      byte[] toByteArray = payloadStream.toByteArray();
      this.ctx.sendPacket(clientSession, new Packet(17233, toByteArray));
      log.info(
          "[move] 0x4351 RearrangeItem tab={} pair=({},{}) Result={} flat={} ({}B)",
          new Object[] {
            sendRearrangeIndex,
            inputSendRearrangeIndex,
            localSendRearrangeIndex,
            sendRearrangeIndex2,
            FeatureConfig.REARRANGE_FLAT,
            toByteArray.length
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[move] 0x4351 \u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private static int h16(String index) {
    int number = 0;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      number = (index.charAt(currentIndex) % 31 + number * 31) % 64000000;
    }

    return number & 65535;
  }

  private static byte[] describeMoveSlot(
      FeatureDb.InvRow localInvRow, FeatureDb.InvRow invRow2, int localNumber, int number2) {
    byte[] payload;
    if (localInvRow == null) {
      if (invRow2 != null) {
        payload = BackpackSender.buildDelete(invRow2, Math.max(1, invRow2.count()));
      } else {
        payload = BackpackSender.buildEmpty(localNumber, number2);
      }

    } else {
      payload =
          BackpackSender.buildDefinition(localInvRow, Math.max(1, localInvRow.count()), false);
    }
    return payload;
  }

  private void sendMoveSlotChanges(
      Session clientSession,
      int localNumber,
      int number,
      int currentNumber,
      FeatureDb.SlotMove slotMove,
      FeatureDb.InvRow invRow,
      FeatureDb.InvRow currentInvRow) {
    for (int number2 : new int[] {number, currentNumber}) {
      if (number2 != number || FeatureConfig.MOVE_SRC_FRAME) {
        FeatureDb.InvRow localInvRow = number2 == number ? slotMove.source() : slotMove.target();
        FeatureDb.InvRow invRow2 = number2 == number ? invRow : currentInvRow;
        byte[] payload = describeMoveSlot(localInvRow, invRow2, localNumber, number2);
        if (payload != null) {
          this.ctx.sendPacket(clientSession, new Packet(60812, payload));
          log.info(
              "[move] 0xED8C slot={} {}",
              number2,
              localInvRow == null ? "(\u7a7a\u5b9a\u4e49)" : localInvRow.itemId());
          StringBuilder textBuilder = new StringBuilder();

          for (byte flag : payload) {
            textBuilder.append(String.format("%02x", flag & 255));
          }

          log.info(
              "[move] 0xED8C hex slot={} len={} data={}",
              new Object[] {number2, payload.length, textBuilder});
        }
      }
    }
  }

  private void publishInventoryMoveResults(
      Session clientSession, int localNumber, int number, int currentNumber, boolean enabled) {
    try {
      if (FeatureConfig.MOVE_PUSH_TABLE) {
        this.pushInventory(clientSession);
      }
    } catch (RuntimeException currentRuntimeException) {
      log.warn(
          "[move] \u80cc\u5305\u8868\u91cd\u53d1\u5931\u8d25: {}",
          currentRuntimeException.getMessage());
    }

    if (FeatureConfig.MOVE_SEND_RESULT) {
      this.sendMoveResult(clientSession, FeatureConfig.MOVE_RESULT);
    }

    if (enabled) {
      for (FeatureDb.InvRow invRow3 : this.db.inventory((long) clientSession.characterId())) {
        if (!invRow3.equipped()
            && invRow3.tab() == localNumber
            && (invRow3.slot() == number || invRow3.slot() == currentNumber)
            && FeatureConfig.MOVE_SEND_RESULT) {
          this.sendSwapResult(clientSession, FeatureConfig.MOVE_RESULT);
        }
      }
    }
  }

  public void onMoveItem(Session clientSession, Packet packet) {
    try {
      byte[] currentBody = packet.body();
      if (currentBody == null || currentBody.length < 10) {
        log.warn("[move] short frame");
        return;
      }

      int number = currentBody[4] & 255 | (currentBody[5] & 255) << 8;
      int currentNumber = currentBody[8] & 255 | (currentBody[9] & 255) << 8;
      int localNumber =
          currentBody[0] & 255
              | (currentBody[1] & 255) << 8
              | (currentBody[2] & 255) << 16
              | (currentBody[3] & 255) << 24;

      FeatureDb.SlotMove slotMove =
          this.db.swapSlots((long) clientSession.characterId(), localNumber, number, currentNumber);
      FeatureDb.InvRow invRow = slotMove.beforeSource();
      FeatureDb.InvRow currentInvRow = slotMove.beforeTarget();
      boolean enabled = invRow != null && currentInvRow != null;
      if (FeatureConfig.REARRANGE_SEND) {
        this.sendRearrange(
            clientSession, localNumber, number, currentNumber, FeatureConfig.MOVE_RESULT);
      } else {
        sendMoveSlotChanges(
            clientSession, localNumber, number, currentNumber, slotMove, invRow, currentInvRow);
        publishInventoryMoveResults(clientSession, localNumber, number, currentNumber, enabled);
      }

      log.info(
          "[move] tab={} src={} dst={} stored+refreshed",
          new Object[] {localNumber, number, currentNumber});
    } catch (RuntimeException localRuntimeException) {
      log.warn("[move] failed: {}", localRuntimeException.getMessage());
    }
  }

  public void pushMembershipAccount(Session clientSession) {
    try {
      long accountId = this.resolveAccountId(clientSession);
      FeatureDb.Vip currentVip = this.db.vip(accountId);
      LocalDateTime localDateTime =
          FeaturePackets.parseExpire(this.db.displayMembership(currentVip));
      boolean enabled = localDateTime != null && localDateTime.isAfter(LocalDateTime.now());
      byte[] membership = FeaturePackets.membership(0, enabled, localDateTime);
      this.ctx.sendPacket(clientSession, new Packet(17975, membership));
      log.info(
          "[vip] \u26050x4637 \u5df2\u4e0b\u53d1(\u8d26\u53f7\u7ea7) active={} \u5230\u671f={}"
              + " ({}B)",
          new Object[] {enabled, localDateTime, membership.length});
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[vip] 0x4637 \u8d26\u53f7\u7ea7\u4e0b\u53d1\u5931\u8d25: {}",
          runtimeException.getMessage());
    }
  }

  public void pushMembership(Session clientSession) {
    if (clientSession != null && clientSession.playerSerial() != 0) {
      try {
        long accountId = this.resolveAccountId(clientSession);
        FeatureDb.Vip currentVip = this.db.vip(accountId);
        LocalDateTime localDateTime = null;
        boolean enabled = false;
        String shown = this.db.displayMembership(currentVip);
        if (shown != null && shown.length() >= 10) {
          localDateTime = LocalDate.parse(shown.substring(0, 10)).atStartOfDay();
          enabled = localDateTime.isAfter(LocalDateTime.now());
        }

        byte[] membership =
            FeaturePackets.membership(clientSession.playerSerial(), enabled, localDateTime);
        this.ctx.sendPacket(clientSession, new Packet(17975, membership));
        log.info(
            "[vip] \u26050x4637 \u5df2\u4e0b\u53d1 serial={} active={} \u5230\u671f={} ({}B)",
            new Object[] {clientSession.playerSerial(), enabled, localDateTime, membership.length});
      } catch (RuntimeException runtimeException) {
        log.warn("[vip] 0x4637 \u5931\u8d25: {}", runtimeException.getMessage());
      }
    }
  }

  public void onCharacterReady(Session clientSession) {
    if (clientSession != null) {
      long accountId = this.resolveAccountId(clientSession);
      if (accountId > 0L) {
        boolean dailyVip = this.service.dailyVip(accountId);
        FeatureDb.Vip currentVip = this.db.vip(accountId);
        ArrayList entries = new ArrayList();

        try {
          for (CharacterDao.Character character :
              this.ctx.characters().listByLogin(clientSession.account())) {
            entries.add(character.id());
          }
        } catch (RuntimeException runtimeException) {
          log.warn(
              "[vip] \u8bfb\u53d6\u8d26\u53f7\u89d2\u8272\u5931\u8d25: {}",
              runtimeException.getMessage());
        }

        if (dailyVip && !entries.isEmpty()) {
          this.service.grantStepRewards(accountId, currentVip.step(), entries);
        }
      }
    }
  }
}
