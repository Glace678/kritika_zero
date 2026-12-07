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
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
  private final Map<Session, Integer> lastShopCat = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> accountIdCache = new ConcurrentHashMap<>();
  private final GameContext ctx;
  private final FeatureDb db;
  private final FeatureService service;
  private static final int CLAIM_RESULT_SUCCESS = parseOr("jfzr.storage.claimResult", 0);

  public FeatureHandler(GameContext var1) {
    this.ctx = var1;
    this.db = new FeatureDb(var1.database());
    this.service = new FeatureService(this.db);
    String resource=var1.config().effectiveResourceRoot();
    if(resource!=null && !resource.isBlank()) {
      var root=java.nio.file.Path.of(resource);
      if(java.nio.file.Files.isRegularFile(root.resolve("Common/Database/GuildInfo.xml")))try{
        SoloGuildProgress.configure(var1.database(),AppearanceCatalog.load(root));
      }catch(Exception e){throw new IllegalStateException("Load avatar and guild rules",e);}
    }
    AdminDbConsole.start(var1.database());
    DailyTimer.start(var1, this);
  }

  public long resolveAccountId(Session var1) {
    String var2 = var1.account();
    if (var2 != null && !var2.isEmpty()) {
      Long var3 = this.accountIdCache.get(var2);
      if (var3 != null) {
        return var3;
      } else {
        try {
          AccountDao.Account var4 = this.ctx.accounts().findOrCreate(var2, "");
          if (var4 != null) {
            this.accountIdCache.put(var2, var4.id());
            return var4.id();
          }
        } catch (RuntimeException var5) {
          log.warn("[feature] \u89e3\u6790\u8d26\u53f7 id \u5931\u8d25 {}: {}", var2, var5.getMessage());
        }

        return var1.accountId();
      }
    } else {
      return var1.accountId();
    }
  }

  public FeatureService service() {
    return this.service;
  }

  public FeatureDb db() {
    return this.db;
  }

  public boolean onUplink(Session var1, Packet var2) {
    int var3 = var2.opcode();
    switch (var3) {
      case 5827:
        this.onMembershipPurchase(var1, var2);
        return true;
      case 16273:
        try{
          if(!WearSync.selected(ctx,var1))return true;
          Phase3Gear.visibility(ctx.database(),var1.characterId(),org.jfzr.protocol.PlayerEquipInfoBuilder.visibility(var2.body()));
          WearSync.publish(ctx,var1);
        }catch(IllegalArgumentException rejected){log.info("[avatar] visibility rejected: {}",rejected.getMessage());}
        return true;
      case 0xB566:
        DyePointService.apply(ctx,var1,var2);return true;
      case 17583:
      case 38279:
      case 60597:
        log.info(
          "[shop] \u2605\u6536\u5230 SMART_SHOP \u4e0a\u884c op=0x{}\uff08{}B\uff09\u542f\u7528={}",
          new Object[]{Integer.toHexString(var3).toUpperCase(), var2.bodyLength(), FeatureConfig.SHOP_SMART}
        );
        return FeatureConfig.SHOP_SMART && this.onSmartShopRequest(var1, var2, var3);
      case 23526:
        this.onRequestNewList(var1, var2);
        return true;
      case 25353:
        this.onExpandInventory(var1, var2);
        return true;
      case 32119:
        this.onRequestCashInfo(var1);
        return true;
      case 39909:
        this.onProductList(var1, var2);
        return true;
      case 47580:
        this.onClaim(var1, var2);
        return true;
      case 49569:
        log.info("[storage] 0xC1A1 \u8bf7\u6c42 {}B body={}", var2.bodyLength(), Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 48)));
        if (this.storageProbe(var1, var2)) {
          return true;
        }

        if (FeatureConfig.STORAGE_LIST_REPLY) {
          this.onRequestStorageList(var1, var2);
        } else {
          this.logUnhandled(var1, var2, "\u4fdd\u5b58\u7bb1\u5217\u8868\uff08\u5f00\u5173\u5173\u95ed\uff09");
        }

        return true;
      case 49933:
        this.onPurchase(var1, var2);
        return true;
      default:
        return false;
    }
  }

  private void onRequestCashInfo(Session var1) {
    long var2 = this.resolveAccountId(var1);
    int var4 = this.db.cashPoint(var2);
    int var5 = this.db.boundCashPoint(var2);
    byte[] var6 = FeaturePackets.cashInfo(var4, var5);
    this.ctx.sendPacket(var1, new Packet(61256, var6));
    log.info(
      "[shop] \u26050x7D77 \u2192 0xEF48 \u70b9\u5238\u5e94\u7b54\uff1a\u8d26\u53f7={} \u70b9\u5238={} \u7ed1\u5b9a\u70b9\u5238={}\uff08{}B\uff09",
      new Object[]{var2, var4, var5, var6.length}
    );
  }

  public boolean onSmartShopRequest(Session var1, Packet var2, int var3) {
    List var4 = this.buildElements(this.db.productsFeatured(FeatureConfig.SHOP_LIST_LIMIT, 0));
    byte[] var5 = CashProductCodec.newProductList(0, var4, this.db.countFeatured());
    int var6 = FeatureConfig.SMART_REPLY_OP;
    if (var3 == 60597) {
      var6 = FeatureConfig.SMART_REPLY_OP;
    }

    this.ctx.sendPacket(var1, new Packet(var6, var5));
    log.info(
      "[shop] \u2605SMART_SHOP \u8bf7\u6c42 op=0x{} \u2192 \u56de\u590d op=0x{}\uff1a\u63a8\u8350 {} \u4ef6\uff08{}B\uff09",
      new Object[]{Integer.toHexString(var3).toUpperCase(), Integer.toHexString(var6).toUpperCase(), var4.size(), var5.length}
    );
    return true;
  }

  private void onRequestNewList(Session var1, Packet var2) {
    List var3 = this.buildElements(this.db.productsNew(FeatureConfig.SHOP_LIST_LIMIT, 0));

    for (CashProductCodec.Element var5 : (java.lang.Iterable<CashProductCodec.Element>)(java.lang.Iterable<?>)(var3)) {
      var5.productTag = 4;
    }

    byte[] var11;
    if (FeatureConfig.SHOP_PRODUCT_LIST) {
      var11 = CashProductCodec.newProductList(0, var3, var3.size());
      log.info(
        "[shop] \u26050x5BE6 \u2192 0xABE1 \u65b0\u54c1\u5217\u8868\uff08\u5e93\u914d\u7f6e product_tag=4\uff09\uff1a{} \u4ef6\uff08{}B\uff09",
        var3.size(),
        var11.length
      );
    } else {
      var11 = CashProductCodec.newProductList(0, Collections.emptyList(), 0);
      log.info(
        "[shop] \u26050x5BE6 \u2192 0xABE1 \u7a7a\u65b0\u54c1\u5217\u8868\uff08{}B\uff09\uff08-Djfzr.shop.productList=true \u53ef\u5207\u771f\u5b9e\u5217\u8868\uff09",
        var11.length
      );
    }

    this.ctx.sendPacket(var1, new Packet(44001, var11));
    if (FeatureConfig.SHOP_PUSH_ALL_TABS && FeatureConfig.SHOP_PRODUCT_LIST) {
      int var12 = 0;

      for (int var7 : this.db.allCategoryIds()) {
        String var8 = this.db.categoryName(var7);
        if (var8 != null) {
          List var9 = this.buildElements(this.db.productsByCategoryId(var7, 9, true, 0));
          byte[] var10 = CashProductCodec.productList(0, var9, var8, this.db.countByCategoryId(var7));
          this.ctx.sendPacket(var1, new Packet(64256, var10));
          var12++;
        }
      }

      log.info(
        "[shop] \u2605\u6253\u5f00\u5546\u57ce\uff1a\u5df2\u540c\u65f6\u4e0b\u53d1 {} \u4e2a\u6807\u7b7e\u9875\u5217\u8868\uff08\u5404 9 \u4ef6\u4e0a\u9650\uff09",
        var12
      );
    }
  }

  private List<CashProductCodec.Element> buildElements(List<FeatureDb.Product> var1) {
    ArrayList var2 = new ArrayList();

    for (FeatureDb.Product var4 : var1) {
      CashProductCodec.Element var5 = new CashProductCodec.Element();
      var5.oidProduct = var4.oidProduct();
      var5.productId = var4.productId();
      var5.productName = var4.productName() != null && !var4.productName().isEmpty() ? var4.productName() : var4.itemId();
      var5.count = Math.max(1, var4.itemCount());
      var5.usableClass = var4.usableClass();
      var5.price = var4.price();
      var5.discountPrice = var4.discountPrice();
      var5.category = var4.categoryId();
      var5.expireProduct = var4.expireProduct();
      var5.kpointLimit = var4.kpointLimit();
      var5.accountMaxQuantity = var4.accountMaxQuantity();
      var5.purchaseInterval = var4.purchaseInterval();
      var5.refundable = var4.isRefundable() != 0;
      var5.presentable = var4.isPresentable() != 0;
      var5.cashUsable = var4.isCashUsable() != 0;
      var5.kpointUsable = var4.isKPointUsable() != 0;
      var5.mileageUsable = var4.isMileageUsable() != 0;
      var5.goldUsable = var4.isGoldUsable() != 0;
      var5.relationSortDesc = var4.isRelationSortDesc() != 0;
      var5.productType = var4.productType();
      var5.productTag = var4.productTag();
      var5.limitProductCount = var4.limitProductCount();
      var5.soldCount = var4.soldCount();
      var5.orderCategory = var4.orderCategory();
      var5.limitWeek = var4.limitWeek() == null ? "" : var4.limitWeek();
      var5.limitTime = var4.limitTime() == null ? "" : var4.limitTime();
      var5.buyableVip = var4.isBuyableVip() != 0;
      var5.salePeriodMicros = CashProductCodec.salePeriodFromDb(var4.salePeriodStart(), var4.salePeriodEnd());
      var2.add(var5);
    }

    return var2;
  }

  private void onProductList(Session var1, Packet var2) {
    int var4 = 0;
    int var5 = 0;
    int var6 = 1;
    if (var2.bodyLength() >= 28) {
      byte[] var7 = var2.body();
      var6 = var7[8] & 255 | (var7[9] & 255) << 8 | (var7[10] & 255) << 16 | (var7[11] & 255) << 24;
      var5 = var7[12] & 255 | (var7[13] & 255) << 8 | (var7[14] & 255) << 16 | (var7[15] & 255) << 24;
      var4 = var7[16] & 255 | (var7[17] & 255) << 8 | (var7[18] & 255) << 16 | (var7[19] & 255) << 24;
    }

    int var14 = var5 > 0 && var5 <= 200 ? var5 : FeatureConfig.SHOP_LIST_LIMIT;
    this.lastShopCat.put(var1, var4);
    int var8 = var4 == 601 ? FeatureConfig.SMART_REPLY_OP : (FeatureConfig.SHOP_LIST_AS_NEW ? '\uabe1' : '\ufb00');
    byte[] var3;
    if (FeatureConfig.SHOP_PRODUCT_LIST) {
      String var9 = var4 > 0 ? this.db.categoryName(var4) : null;
      List var10 = this.buildElements(
        var4 == 601
          ? this.db.productsFeatured(var14, (var6 - 1) * var14)
          : (
            var4 > 0 && var9 != null
              ? this.db.productsByCategoryId(var4, var14, true, (var6 - 1) * var14)
              : (var4 == 0 ? this.db.productsByCategoryId(var4, var14, false, (var6 - 1) * var14) : Collections.emptyList())
          )
      );
      String var11 = "ALL_ITEM";
      if (var4 > 0) {
        String var12 = this.db.categoryName(var4);
        if (var12 != null) {
          var11 = var12;
        }
      }

      if (var4 > 0) {
        String var16 = this.db.categoryName(var4);
        if (var16 != null) {
          var11 = var16;
        }
      }

      int var17 = var4 == 601 ? this.db.countFeatured() : this.db.countByCategoryId(var4);
      boolean var13 = var8 != 64256;
      var3 = var13 ? CashProductCodec.newProductList(0, var10, var17) : CashProductCodec.productList(0, var10, var11, var17);
      log.info(
        "[shop] 0x9BE5 -> 0x{} category={} name={} replyCategory={} page={} limit={} count={} total={} ({}B)",
        new Object[]{Integer.toHexString(var8), var4, var9, var11, var6, var14, var10.size(), var17, var3.length}
      );
    } else {
      String var15 = var4 > 0 ? this.db.categoryName(var4) : null;
      if (var15 == null) {
        var15 = "ALL_ITEM";
      }

      var3 = var8 == 64256
        ? CashProductCodec.productList(0, Collections.emptyList(), var15, 0)
        : CashProductCodec.newProductList(0, Collections.emptyList(), 0);
      log.info("[shop] 0x9BE5 -> 0x{} empty category={} ({}B)", new Object[]{Integer.toHexString(var8), var4, var3.length});
    }

    this.ctx.sendPacket(var1, new Packet(var8, var3));
  }

  private void logUnhandled(Session var1, Packet var2, String var3) {
    log.info(
      "[feature] \u6536\u5230 {} {}B\uff08\u5b57\u7b26={}\uff09\u2014\u2014 {}\uff1bbody={}",
      new Object[]{var3, var2.bodyLength(), var1.characterId(), "\u8bb0\u5f55\u5f85\u53d6\u8bc1", Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 96))}
    );
  }

  private void onPurchase(Session var1, Packet var2) {
    long var3 = this.resolveAccountId(var1);
    long var5 = (long)var1.characterId();
    byte[] var7 = var2.body();
    log.info(
      "[shop] 0xC30D \u8d2d\u4e70\u8bf7\u6c42 {}B hex={} strings={}",
      new Object[]{var2.bodyLength(), Hex.toHex(var7, 0, Math.min(var2.bodyLength(), 128)), printable(var7)}
    );
    if (this.db.soloEnabled()) {
      try {
        var rd=new org.jfzr.protocol.PacketReader(var7);long oid=rd.u32();String target=org.jfzr.protocol.QuestCodec.readString(rd);int type=(int)rd.u32();long coupon=rd.u64();long desired=rd.u32();
        var product=this.db.productByOid(oid);var role=this.ctx.characters().findById(var5);
        if((rd.remaining()!=0 && rd.remaining()!=3)||product==null||role==null||!target.isEmpty()&&!target.equals(role.name())||coupon!=0||type!=product.productType()||desired!=product.price()){
          this.sendPurchaseResult(var1,1,type,false);return;
        }
        var result=this.service.purchase(var3,var5,product.productId());
        this.sendPurchaseResult(var1,result.ok()?0:1,type,false);if(result.ok())this.onRequestCashInfo(var1);return;
      } catch(IndexOutOfBoundsException|IllegalArgumentException ex){this.sendPurchaseResult(var1,1,0,false);return;}
    }
    FeatureDb.Product var8 = null;
    if (var7.length >= 4) {
      long var9 = (long)var7[0] & 255L | ((long)var7[1] & 255L) << 8 | ((long)var7[2] & 255L) << 16 | ((long)var7[3] & 255L) << 24;
      var8 = this.db.productByOid(var9);
      log.info("[shop] 0xC30D OidProduct={} \u21d2 \u5546\u54c1={}", var9, var8 == null ? "(\u672a\u547d\u4e2d)" : var8.productId());
    }

    String var12 = var8 != null ? var8.productId() : findProductId(var7, this.db.productIds());
    if (var12 == null) {
      var12 = this.matchMembership(var7);
    }

    if (var12 == null) {
      log.warn("[shop] 0xC30D \u672a\u5339\u914d\u5230\u5546\u54c1/\u4f1a\u5458\u6807\u8bc6\uff08{}B\uff09", var2.bodyLength());
      this.sendPurchaseResult(var1, 1, 0, false);
    } else {
      FeatureService.Result var10 = this.service.purchase(var3, var5, var12);
      log.info(
        "[shop] 0xC30D \u8d2d\u4e70 product={} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09", new Object[]{var12, var10.ok(), var10.message(), var10.cashAfter()}
      );
      this.sendPurchaseResult(var1, var10.ok() ? 0 : 1, 0, false);
      if (var10.ok()) {
        this.onRequestCashInfo(var1);
        FeatureDb.Product var11 = this.db.product(var12);
        if (var11 != null && "MEMBERSHIP".equalsIgnoreCase(var11.category())) {
          this.pushMembership(var1);
        }
      }
    }
  }

  private void onExpandInventory(Session var1, Packet var2) {
    if (var1.characterId() > 0 && var2.bodyLength() == 3) {
      InventoryCapacityDao.Purchase var3;
      try {
        var3 = new InventoryCapacityDao(this.ctx.database()).purchase((long)var1.characterId(), this.resolveAccountId(var1), UUID.randomUUID().toString());
      } catch (RuntimeException var7) {
        log.warn("[inventory-expand] purchase failed char={}: {}", var1.characterId(), var7.getMessage());
        this.sendPurchaseResult(var1, 9, 0, false);
        return;
      }

      String var5 = var3.code();

      byte var4 = switch (var5) {
        case "OK" -> 0;
        case "MAXIMUM" -> 5;
        case "NO_CASH" -> 7;
        default -> 9;
      };
      if (var3.ok()) {
        InventoryCapacitySync.publish(this.ctx, var1);
        this.onRequestCashInfo(var1);
      }

      this.sendPurchaseResult(var1, var4, var3.productType(), false);
      log.info("[inventory-expand] char={} code={} slots={} cash={}", new Object[]{var1.characterId(), var3.code(), var3.state().slots(), var3.cash()});
    } else {
      this.sendPurchaseResult(var1, 9, 0, false);
    }
  }

  private void sendPurchaseResult(Session var1, int var2, int var3, boolean var4) {
    try {
      byte[] var5 = FeaturePackets.purchaseResult(var2, var3, var4, 0L);
      this.ctx.sendPacket(var1, new Packet(1425, var5));
      log.info(
        "[shop] \u26050x0591 \u8d2d\u4e70\u7ed3\u679c\u5df2\u56de\uff1aResult={} ProductType={} IsPresent={}\uff08{}B\uff09",
        new Object[]{var2, var3, var4, var5.length}
      );
    } catch (RuntimeException var6) {
      log.warn("[shop] 0x0591 \u56de\u5305\u5931\u8d25: {}", var6.getMessage());
    }
  }

  private String matchMembership(byte[] var1) {
    String var2 = new String(var1, StandardCharsets.ISO_8859_1);
    String var3 = new String(var1, StandardCharsets.UTF_16LE);
    boolean var4 = false;

    for (String var8 : new String[]{"MemberShip", "Membership", "MEMBERSHIP", "Cash_Contract_Membership"}) {
      if (var2.contains(var8) || var3.contains(var8)) {
        var4 = true;
        break;
      }
    }

    if (!var4) {
      return null;
    } else {
      String var9 = "JFZR_Membership_30D";
      if (var2.contains("180") || var3.contains("180")) {
        var9 = "JFZR_Membership_180D";
      }

      if (var2.contains("365") || var3.contains("365")) {
        var9 = "JFZR_Membership_365D";
      }

      return var9;
    }
  }

  static String printable(byte[] var0) {
    StringBuilder var1 = new StringBuilder();
    StringBuilder var2 = new StringBuilder();

    for (byte var6 : var0) {
      int var7 = var6 & 255;
      if (var7 >= 32 && var7 < 127) {
        var2.append((char)var7);
      } else {
        if (var2.length() >= 4) {
          var1.append((CharSequence)var2).append('|');
        }

        var2.setLength(0);
      }
    }

    if (var2.length() >= 4) {
      var1.append((CharSequence)var2);
    }

    String var10 = new String(var0, StandardCharsets.UTF_16LE);
    StringBuilder var11 = new StringBuilder();

    for (int var12 = 0; var12 < var10.length(); var12++) {
      char var14 = var10.charAt(var12);
      if (var14 >= ' ' && var14 < 127) {
        var11.append(var14);
      } else {
        var11.append(' ');
      }
    }

    String[] var13 = var11.toString().split(" +");

    for (String var9 : var13) {
      if (var9.length() >= 5) {
        var1.append("U16:").append(var9).append('|');
      }
    }

    return var1.toString();
  }

  private void onMembershipPurchase(Session var1, Packet var2) {
    byte[] var3 = var2.body();
    int var4 = var3.length > 0 ? (var3[0] & 255) - 87 : 0;
    String[] var5 = new String[]{"JFZR_Membership_30D", "JFZR_Membership_180D", "JFZR_Membership_365D"};
    if (var4 < 0 || var4 > 2) {
      var4 = 0;
    }

    String var6 = var5[var4];
    log.info(
      "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70\u8bf7\u6c42 tier={} pid={} body={}", new Object[]{var4, var6, Hex.toHex(var3, 0, Math.min(var3.length, 32))}
    );
    long var7 = this.resolveAccountId(var1);
    FeatureService.Result var9 = this.service.purchase(var7, (long)var1.characterId(), var6);
    log.info(
      "[shop] 0x16C3 \u4f1a\u5458\u8d2d\u4e70 {} \u21d2 {} {}\uff08\u4f59\u989d {}\uff09", new Object[]{var6, var9.ok(), var9.message(), var9.cashAfter()}
    );
    if (var9.ok()) {
      this.onRequestCashInfo(var1);
      if (var1.playerSerial() != 0) {
        this.pushMembership(var1);
      } else {
        this.pushMembershipAccount(var1);
      }
    }
  }

  private void onClaim(Session var1, Packet var2) {
    long var3 = (long)var1.characterId();
    byte[] var5 = var2.body();
    long var6 = -1L;
    int var8 = -1;
    if (var5 != null && var5.length >= 12) {
      var6 = (long)i32(var5, 0) & 4294967295L | ((long)i32(var5, 4) & 4294967295L) << 32;
      var8 = i32(var5, 8);
    }

    log.info(
      "[storage] 0xB9DC \u9886\u53d6\u8bf7\u6c42 orderNumber={} category={}({}) len={}", new Object[]{var6, var8, storageTabName(var8), var2.bodyLength()}
    );
    if (var6 < 0L) {
      log.warn(
        "[storage] 0xB9DC \u672a\u89e3\u6790\u51fa orderNumber\uff08{}B\uff09\uff1a{}",
        var2.bodyLength(),
        Hex.toHex(var5, 0, Math.min(var5 == null ? 0 : var5.length, 96))
      );
      this.ctx.sendPacket(var1, new Packet(35415, FeaturePackets.moveToInventoryResult(2, 0L)));
    } else {
      FeatureService.ClaimResult var9 = this.service.claimWithChanges(this.resolveAccountId(var1), var3, var6, var8);
      FeatureService.Result var10 = var9.result();
      log.info("[storage] 0xB9DC \u9886\u53d6 storage={} \u21d2 {} {}", new Object[]{var6, var10.ok(), var10.message()});

      for (FeatureDb.InventoryChange var12 : var9.changes()) {
        this.ctx.sendPacket(var1, new Packet(60812, BackpackSender.buildAcquired(var12)));
        log.info(
          "[storage] acquired order={} row={} tab={} slot={} stack={} added={}",
          new Object[]{var6, var12.item().id(), var12.item().tab(), var12.item().slot(), var12.item().count(), var12.added()}
        );
      }

      int var15 = var10.ok() ? CLAIM_RESULT_SUCCESS : claimFailureCode(var10.message());
      long var16 = 0L;
      byte[] var14 = FeaturePackets.moveToInventoryResult(var15, var16);
      this.ctx.sendPacket(var1, new Packet(35415, var14));
      log.info(
        "[storage] \u26050x8A57 \u9886\u53d6\u7ed3\u679c\u4e0b\u53d1\uff08{}B\uff09\uff1aresultType={} storage={}", new Object[]{var14.length, var15, var6}
      );
    }
  }

  private static int claimFailureCode(String var0) {
    String var1 = var0 == null ? "" : var0;
    if (var1.contains("\u80cc\u5305")) {
      return 1;
    } else if (var1.contains("\u65e0\u6b64") || var1.contains("NO_ITEM")) {
      return 2;
    } else {
      return var1.contains("\u5df2\u9886\u53d6") ? 4 : 2;
    }
  }

  private static int parseOr(String var0, int var1) {
    try {
      return Integer.parseInt(System.getProperty(var0, String.valueOf(var1)).trim());
    } catch (RuntimeException var3) {
      return var1;
    }
  }

  private void onRequestStorageList(Session var1, Packet var2) {
    try {
      int var3 = 1;
      int var4 = 50;
      int var5 = 1;
      byte[] var6 = var2.body();
      if (var6 != null && var6.length >= 12) {
        var5 = Math.max(1, i32(var6, 0));
        var4 = i32(var6, 4);
        var3 = i32(var6, 8);
      }

      if (var4 <= 0 || var4 > 200) {
        var4 = 50;
      }

      long var7 = (long)var1.characterId();
      LocalDateTime var9 = LocalDateTime.now();
      long var10 = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, var9);
      String var12 = storageTabName(var3);
      if (!"1".equals(System.getProperty("jfzr.storage.entries", "1"))) {
        byte[] var28 = FeaturePackets.storageList(var5, var9);
        this.ctx.sendPacket(var1, new Packet(14931, var28));
        log.info(
          "[storage] \u26050x3A53 \u7a7a\u5217\u8868\uff08{}B\uff09\uff1acat={}({}) page={}\uff08entries \u672a\u542f\u7528\uff0c-Djfzr.storage.entries=1 \u5f00\u542f\uff09",
          new Object[]{var28.length, var3, var12, var5}
        );
        return;
      }

      List var13 = this.db.storage(var7, true);
      ArrayList var14 = new ArrayList();
      long var15 = ((long)var5 - 1L) * (long)var4;
      long var17 = var15 + (long)var4;
      int var19 = 0;

      for (FeatureDb.StorageRow var21 : (java.lang.Iterable<FeatureDb.StorageRow>)(java.lang.Iterable<?>)(var13)) {
        if (tabMatches(var21.tab(), var12)) {
          if ((long)var19 >= var15 && (long)var19 < var17) {
            var19++;
            FeaturePackets.PurchaseEntry var22 = new FeaturePackets.PurchaseEntry();
            var22.orderNumber = var21.id();
            var22.count = Math.max(1, var21.stackCount());
            var22.isPresent = false;
            var22.purchaseMicros = var10;

            try {
              var22.purchaseMicros = ChronoUnit.MICROS
                .between(FeatureConfig.MEMBERSHIP_EPOCH, LocalDateTime.parse(var21.at(), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            } catch (Exception var26) {
            }

            FeatureDb.Product var23 = this.db.product(var21.itemId());
            if (var23 == null) {
              var23 = this.db.productByItemRow(var21.itemRowId());
            }

            String var24 = var23 != null && var23.productId() != null && !var23.productId().isEmpty() ? var23.productId() : var21.itemId();
            String var25 = var23 != null && var23.productName() != null && !var23.productName().isEmpty() ? var23.productName() : var24;
            var22.productId = var24;
            var22.productName = var25;
            var22.pkgProductId = var24;
            var22.pkgProductName = var25;
            var22.pkgCount = var22.count;
            if (var23 != null) {
              var22.oidProduct = var23.oidProduct();
              var22.pkgOidProduct = var23.oidProduct();
              var22.price = var23.price();
              var22.usedCash = var23.price();
              var22.expireProduct = var23.expireProduct();
              var22.pkgExpireProduct = var23.expireProduct();
            }

            var14.add(var22);
          } else {
            var19++;
          }
        }
      }

      byte[] var29 = FeaturePackets.storageListFull(0, false, var19, var14.isEmpty() ? 0 : 1, var3, var14, var10);
      this.ctx.sendPacket(var1, new Packet(14931, var29));
      log.info(
        "[storage] \u26050x3A53 \u4e0b\u53d1\uff08{}B\uff09\uff1acat={}({}) page={} \u5206\u9875[{}) \u672c\u9875 {} \u9879",
        new Object[]{var29.length, var3, var12, var5, var17, var14.size()}
      );
    } catch (RuntimeException var27) {
      log.warn("[storage] 0x3A53 \u4e0b\u53d1\u5931\u8d25: {}", var27.getMessage());
    }
  }

  private static String storageTabName(int var0) {
    switch (var0) {
      case 2:
        return "PLAYER";
      case 3:
        return "EVENT";
      default:
        return "ACCOUNT";
    }
  }

  private static boolean tabMatches(String var0, String var1) {
    String var2 = var0 != null && !var0.isEmpty() && !"PURCHASE".equalsIgnoreCase(var0) ? var0 : "ACCOUNT";
    return var2.equalsIgnoreCase(var1);
  }

  private static int i32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
  }

  private boolean storageProbe(Session var1, Packet var2) {
    String var3 = FeatureConfig.STORAGE_PROBE;
    if (var3 != null && !var3.isBlank() && !"off".equalsIgnoreCase(var3)) {
      try {
        byte[] var4;
        if ("short".equalsIgnoreCase(var3)) {
          var4 = new byte[]{1};
        } else if (var3.startsWith("zeros:")) {
          int var5 = Integer.parseInt(var3.substring(6).trim());
          var4 = new byte[Math.max(0, Math.min(var5, 4096))];
        } else {
          if (!var3.startsWith("hex:")) {
            log.warn("[storage] \u672a\u77e5\u63a2\u9488\u6a21\u5f0f {}", var3);
            return false;
          }

          String var8 = var3.substring(4).replace(" ", "");
          var4 = new byte[var8.length() / 2];

          for (byte var6 = 0; var6 + 1 < var8.length(); var6 += 2) {
            var4[var6 / 2] = (byte)Integer.parseInt(var8.substring(var6, var6 + 2), 16);
          }
        }

        this.ctx.sendPacket(var1, new Packet(14931, var4));
        log.info(
          "[storage] \u2605\u63a2\u9488\u5df2\u56de 0x3A53 mode={} len={} body={}",
          new Object[]{var3, var4.length, Hex.toHex(var4, 0, Math.min(var4.length, 64))}
        );
        return true;
      } catch (RuntimeException var7) {
        log.warn("[storage] \u63a2\u9488\u56de\u5305\u5931\u8d25: {}", var7.getMessage());
        return false;
      }
    } else {
      return false;
    }
  }

  static String findProductId(byte[] var0, List<String> var1) {
    if (var0 != null && var0.length != 0) {
      String var2 = new String(var0, StandardCharsets.ISO_8859_1);
      String var3 = new String(var0, StandardCharsets.UTF_16LE);
      String var4 = null;

      for (String var6 : var1) {
        if (var6 != null && var6.length() >= 4 && (var2.contains(var6) || var3.contains(var6)) && (var4 == null || var6.length() > var4.length())) {
          var4 = var6;
        }
      }

      return var4;
    } else {
      return null;
    }
  }

  public void pushInventory(Session var1) {
    if (FeatureConfig.INVENTORY_DYNAMIC) {
      if (var1 != null && var1.characterId() > 0) {
        String var2 = null;

        try {
          for (CharacterDao.Character var4 : this.ctx.characters().listByLogin(var1.account())) {
            if (var4.id() == (long)var1.characterId()) {
              var2 = var4.name();
              break;
            }
          }
        } catch (RuntimeException var10) {
          log.warn("[inventory] \u89e3\u6790\u89d2\u8272\u540d\u5931\u8d25: {}", var10.getMessage());
        }

        if (var2 == null) {
          log.info("[inventory] \u52a8\u6001\u80cc\u5305\u8df3\u8fc7\uff1a\u672a\u89e3\u6790\u5230\u89d2\u8272\uff08id={}\uff09", var1.characterId());
        } else {
          TreeMap<Integer, List<InventoryDao.Item>> var11 = new TreeMap<>();
          int var12 = 0;

          for (FeatureDb.InvRow var6 : this.db.inventory((long)var1.characterId())) {
            if (!var6.equipped() && var6.slot() >= 0) {
              int var7 = var6.tab();
              long var8 = var6.id();
              var11.computeIfAbsent(var7, var0 -> new ArrayList<>())
                .add(
                  new InventoryDao.Item(
                    var6.id(),
                    (long)var1.characterId(),
                    SlotKey.of(var6.slot()),
                    var6.slot(),
                    var8,
                    0L,
                    var6.itemId(),
                    var6.itemRowId(),
                    "LOW",
                    100.0,
                    var6.count(),
                    var6.equipped()
                  )
                );
              var12++;
            }
          }

          int var13 = 0;

          for (int var14 = 0; var14 < 13; var14++) {
            List var15 = var11.getOrDefault(var14, List.of());
            int var16 = new InventoryCapacityDao(this.db.database()).capacity((long)var1.characterId(), var14);
            byte[] var9 = InventoryBuilder.build(var1.account(), var2, var14, var15, var16);
            if (var9 == null) {
              log.warn("[inventory] \u9875 {} \u6784\u9020\u5931\u8d25", var14);
            } else {
              this.ctx.sendPacket(var1, new Packet(63012, var9));
              var13++;
              if (!var15.isEmpty()) {
                log.info("[inventory]   \u2605\u9875 {} \u4e0b\u53d1 {} \u4ef6 ({}B)", new Object[]{var14, var15.size(), var9.length});
              }
            }
          }

          log.info(
            "[inventory] \u2605\u52a8\u6001\u80cc\u5305\u5df2\u4e0b\u53d1\uff1a\u89d2\u8272={} \u7269\u54c1={} \u4ef6\uff0c\u5171 {} \u9875",
            new Object[]{var2, var12, var13}
          );
        }
      }
    }
  }

  public void scheduleMembership(Session var1) {
    if (FeatureConfig.VIP_MEMBERSHIP_FRAME && var1 != null) {
      try {
        var1.channel().eventLoop().schedule(() -> {
          if (var1.channel().isActive()) {
            this.pushMembership(var1);
          }
        }, FeatureConfig.VIP_MEMBERSHIP_DELAY_MS, TimeUnit.MILLISECONDS);
        log.info("[vip] \u5df2\u5b89\u6392 {}ms \u540e\u4e0b\u53d1 0x4637 \u4f1a\u5458\u5e27", FeatureConfig.VIP_MEMBERSHIP_DELAY_MS);
      } catch (RuntimeException var3) {
        log.warn("[vip] \u5b89\u6392 0x4637 \u5931\u8d25: {}", var3.getMessage());
      }
    }
  }

  public void onUseItem(Session var1, Packet var2) {
    ConsumableUseService.use(this.ctx, var1, var2);
  }

  private void sendMoveResult(Session var1, int var2) {
    try {
      ByteArrayOutputStream var3 = new ByteArrayOutputStream(8);

      for (int var4 = 0; var4 < 4; var4++) {
        var3.write(var2 >>> 8 * var4 & 0xFF);
      }

      byte[] var6 = var3.toByteArray();
      this.ctx.sendPacket(var1, new Packet(1645, var6));
      log.info("[move] 0x066D Result={} ({}B)", var2, var6.length);
    } catch (RuntimeException var5) {
      log.warn("[move] \u7ed3\u679c\u5e27\u5931\u8d25: {}", var5.getMessage());
    }
  }

  private void sendSwapResult(Session var1, int var2) {
    try {
      ByteArrayOutputStream var3 = new ByteArrayOutputStream(8);

      for (int var4 = 0; var4 < 4; var4++) {
        var3.write(var2 >>> 8 * var4 & 0xFF);
      }

      byte[] var6 = var3.toByteArray();
      this.ctx.sendPacket(var1, new Packet(63630, var6));
      log.info("[move] 0xF88E Result={} ({}B)", var2, var6.length);
    } catch (RuntimeException var5) {
      log.warn("[move] \u4ea4\u6362\u7ed3\u679c\u5e27\u5931\u8d25: {}", var5.getMessage());
    }
  }

  private void sendRearrange(Session var1, int var2, int var3, int var4, int var5) {
    try {
      ByteArrayOutputStream var6 = new ByteArrayOutputStream(32);
      var6.write(var2 & 0xFF);
      var6.write(var2 >>> 8 & 0xFF);
      var6.write(var2 >>> 16 & 0xFF);
      var6.write(var2 >>> 24 & 0xFF);
      var6.write(119);
      var6.write(200);
      var6.write(60);
      var6.write(57);
      if (FeatureConfig.REARRANGE_FLAT) {
        var6.write(1);
        var6.write(0);
        var6.write(0);
        var6.write(0);
        var6.write(98);
        var6.write(83);
      } else {
        var6.write(211);
        var6.write(203);
      }

      var6.write(154);
      var6.write(179);
      var6.write(var3 & 0xFF);
      var6.write(var3 >>> 8 & 0xFF);
      var6.write(var4 & 0xFF);
      var6.write(var4 >>> 8 & 0xFF);
      var6.write(var5 & 0xFF);
      var6.write(0);
      var6.write(0);
      var6.write(0);
      byte[] var7 = var6.toByteArray();
      this.ctx.sendPacket(var1, new Packet(17233, var7));
      log.info(
        "[move] 0x4351 RearrangeItem tab={} pair=({},{}) Result={} flat={} ({}B)",
        new Object[]{var2, var3, var4, var5, FeatureConfig.REARRANGE_FLAT, var7.length}
      );
    } catch (RuntimeException var8) {
      log.warn("[move] 0x4351 \u5931\u8d25: {}", var8.getMessage());
    }
  }

  private static int h16(String var0) {
    int var1 = 0;

    for (int var2 = 0; var2 < var0.length(); var2++) {
      var1 = (var0.charAt(var2) % 31 + var1 * 31) % 64000000;
    }

    return var1 & 65535;
  }

  public void onMoveItem(Session var1, Packet var2) {
    try {
      byte[] var3 = var2.body();
      if (var3 == null || var3.length < 10) {
        log.warn("[move] short frame");
        return;
      }

      int var4 = var3[4] & 255 | (var3[5] & 255) << 8;
      int var5 = var3[8] & 255 | (var3[9] & 255) << 8;
      int var6 = 1;

      try {
        byte[] var7 = var2.body();
        if (var7 != null && var7.length >= 4) {
          var6 = var7[0] & 255 | (var7[1] & 255) << 8 | (var7[2] & 255) << 16 | (var7[3] & 255) << 24;
        }
      } catch (RuntimeException var24) {
      }

      FeatureDb.SlotMove var26 = this.db.swapSlots((long)var1.characterId(), var6, var4, var5);
      FeatureDb.InvRow var8 = var26.beforeSource();
      FeatureDb.InvRow var9 = var26.beforeTarget();
      boolean var10 = var8 != null && var9 != null;
      if (FeatureConfig.REARRANGE_SEND) {
        this.sendRearrange(var1, var6, var4, var5, FeatureConfig.MOVE_RESULT);
      } else {
        for (int var14 : new int[]{var4, var5}) {
          if (var14 != var4 || FeatureConfig.MOVE_SRC_FRAME) {
            FeatureDb.InvRow var15 = var14 == var4 ? var26.source() : var26.target();
            FeatureDb.InvRow var16 = var14 == var4 ? var8 : var9;
            byte[] var17 = var15 == null
              ? (var16 != null ? BackpackSender.buildDelete(var16, Math.max(1, var16.count())) : BackpackSender.buildEmpty(var6, var14))
              : BackpackSender.buildDefinition(var15, Math.max(1, var15.count()), false);
            if (var17 != null) {
              this.ctx.sendPacket(var1, new Packet(60812, var17));
              log.info("[move] 0xED8C slot={} {}", var14, var15 == null ? "(\u7a7a\u5b9a\u4e49)" : var15.itemId());
              StringBuilder var18 = new StringBuilder();

              for (byte var22 : var17) {
                var18.append(String.format("%02x", var22 & 255));
              }

              log.info("[move] 0xED8C hex slot={} len={} data={}", new Object[]{var14, var17.length, var18});
            }
          }
        }

        try {
          if (FeatureConfig.MOVE_PUSH_TABLE) {
            this.pushInventory(var1);
          }
        } catch (RuntimeException var23) {
          log.warn("[move] \u80cc\u5305\u8868\u91cd\u53d1\u5931\u8d25: {}", var23.getMessage());
        }

        if (FeatureConfig.MOVE_SEND_RESULT) {
          this.sendMoveResult(var1, FeatureConfig.MOVE_RESULT);
        }

        if (var10) {
          for (FeatureDb.InvRow var28 : this.db.inventory((long)var1.characterId())) {
            if (!var28.equipped() && var28.tab() == var6 && (var28.slot() == var4 || var28.slot() == var5) && FeatureConfig.MOVE_SEND_RESULT) {
              this.sendSwapResult(var1, FeatureConfig.MOVE_RESULT);
            }
          }
        }
      }

      log.info("[move] tab={} src={} dst={} stored+refreshed", new Object[]{var6, var4, var5});
    } catch (RuntimeException var25) {
      log.warn("[move] failed: {}", var25.getMessage());
    }
  }

  public void pushMembershipAccount(Session var1) {
    try {
      long var2 = this.resolveAccountId(var1);
      FeatureDb.Vip var4 = this.db.vip(var2);
      LocalDateTime var5 = FeaturePackets.parseExpire(this.db.displayMembership(var4));
      boolean var6 = var5 != null && var5.isAfter(LocalDateTime.now());
      byte[] var7 = FeaturePackets.membership(0, var6, var5);
      this.ctx.sendPacket(var1, new Packet(17975, var7));
      log.info("[vip] \u26050x4637 \u5df2\u4e0b\u53d1(\u8d26\u53f7\u7ea7) active={} \u5230\u671f={} ({}B)", new Object[]{var6, var5, var7.length});
    } catch (RuntimeException var8) {
      log.warn("[vip] 0x4637 \u8d26\u53f7\u7ea7\u4e0b\u53d1\u5931\u8d25: {}", var8.getMessage());
    }
  }

  public void pushMembership(Session var1) {
    if (var1 != null && var1.playerSerial() != 0) {
      try {
        long var2 = this.resolveAccountId(var1);
        FeatureDb.Vip var4 = this.db.vip(var2);
        LocalDateTime var5 = null;
        boolean var6 = false;
        String shown=this.db.displayMembership(var4);
        if (shown != null && shown.length() >= 10) {
          var5 = LocalDate.parse(shown.substring(0, 10)).atStartOfDay();
          var6 = var5.isAfter(LocalDateTime.now());
        }

        byte[] var7 = FeaturePackets.membership(var1.playerSerial(), var6, var5);
        this.ctx.sendPacket(var1, new Packet(17975, var7));
        log.info("[vip] \u26050x4637 \u5df2\u4e0b\u53d1 serial={} active={} \u5230\u671f={} ({}B)", new Object[]{var1.playerSerial(), var6, var5, var7.length});
      } catch (RuntimeException var8) {
        log.warn("[vip] 0x4637 \u5931\u8d25: {}", var8.getMessage());
      }
    }
  }

  public void onCharacterReady(Session var1) {
    if (var1 != null) {
      long var2 = this.resolveAccountId(var1);
      if (var2 > 0L) {
        boolean var4 = this.service.dailyVip(var2);
        FeatureDb.Vip var5 = this.db.vip(var2);
        ArrayList var6 = new ArrayList();

        try {
          for (CharacterDao.Character var8 : this.ctx.characters().listByLogin(var1.account())) {
            var6.add(var8.id());
          }
        } catch (RuntimeException var9) {
          log.warn("[vip] \u8bfb\u53d6\u8d26\u53f7\u89d2\u8272\u5931\u8d25: {}", var9.getMessage());
        }

        if (var4 && !var6.isEmpty()) {
          this.service.grantStepRewards(var2, var5.step(), var6);
        }
      }
    }
  }
}
