// 【模块职责】处理仓库清单、购买日期和物品领取。
// 【上游入口与下游输出】仓库业务从 FeatureHandler 进入并返回当前真实存储视图。
// 【线程模型与不变量】沿用所属会话及数据库的事务边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证空仓库、有效领取与重复操作的结果。
// Storage lists, purchase dates and claims. Owned by the same FeatureHandler session lifecycle.
package org.jfzr.feature;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class FeatureStorageRequests {
  private static final Logger log = LoggerFactory.getLogger(FeatureHandler.class);
  private final GameContext ctx;
  private final FeatureDb db;
  private final FeatureService service;
  private final FeatureHandler handler;

  FeatureStorageRequests(GameContext ctx, FeatureDb db, FeatureService service, FeatureHandler handler) {
    this.ctx = ctx;
    this.db = db;
    this.service = service;
    this.handler = handler;
  }

  private static final int CLAIM_RESULT_SUCCESS = parseOr("jfzr.storage.claimResult", 0);

  private static final DateTimeFormatter STORAGE_DATE =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  void onClaim(Session clientSession, Packet packet) {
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
        new Object[] {identifier, number, StorageTab.forList(number), packet.bodyLength()});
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
              handler.resolveAccountId(clientSession), characterId, identifier, number);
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

  void onRequestStorageList(Session session, Packet packet) {
    var request = StorageRequest.from(packet.body());
    long now = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, LocalDateTime.now());
    StorageTab tab = StorageTab.forList(request.category());
    long first = ((long) request.page() - 1) * request.limit();
    var page = InventoryStorageStore.page(db, session.characterId(), tab, first, request.limit());
    var entries = new ArrayList<FeaturePackets.PurchaseEntry>();
    for (var row : page.entries()) {
      entries.add(storagePurchaseEntry(row, now));
    }
    byte[] body = FeaturePackets.storageListFull(
        0, false, page.total(), entries.isEmpty() ? 0 : 1, request.category(), entries, now);
    ctx.sendPacket(session, new Packet(14931, body));
    log.info("[storage] list tab={} page={} rows={}/{}", tab, request.page(), entries.size(), page.total());
  }

  private record StorageRequest(int page, int limit, int category) {
    static StorageRequest from(byte[] payload) {
      if (payload == null || payload.length < 12) {
        return new StorageRequest(1, 50, 1);
      }
      int limit = i32(payload, 4);
      return new StorageRequest(Math.max(1, i32(payload, 0)), limit > 0 && limit <= 200 ? limit : 50,
          i32(payload, 8));
    }
  }

  private static int i32(byte[] payload, int i32Index) {
    return payload[i32Index] & 0xFF
        | (payload[i32Index + 1] & 0xFF) << 8
        | (payload[i32Index + 2] & 0xFF) << 16
        | (payload[i32Index + 3] & 0xFF) << 24;
  }

}
