// 【模块职责】协调本地商店、会员、仓储、扩容等原生功能请求。
// 【上游入口与下游输出】GameHandler 调用，校验当前会话后调用 FeatureService 与 FeatureDb。
// 【线程模型与不变量】会话网络发布与后台定时诊断分开管理，关闭时停止后台任务。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩功能前核对对应 opcode、购买限制和到账失败分支。

package org.jfzr.feature;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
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
  private final FeatureCatalogRequests catalog;
  private final FeatureShopPurchases purchases;
  private final FeatureStorageRequests storage;
  private final FeatureInventoryMoves inventory;
  private final Runnable stopAdmin;
  private final Runnable stopDaily;

  public FeatureHandler(GameContext inputCtx) {
    this.ctx = inputCtx;
    this.db = new FeatureDb(inputCtx.database());
    this.service = new FeatureService(this.db);
    this.catalog = new FeatureCatalogRequests(inputCtx, this.db, this);
    this.purchases = new FeatureShopPurchases(inputCtx, this.db, this.service, this, this.catalog);
    this.storage = new FeatureStorageRequests(inputCtx, this.db, this.service, this);
    this.inventory = new FeatureInventoryMoves(inputCtx, this.db);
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
        purchases.onMembershipPurchase(clientSession, packet);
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
        return FeatureConfig.SHOP_SMART && catalog.onSmartShopRequest(clientSession, packet, opcode);
      case 23526:
        catalog.onRequestNewList(clientSession, packet);
        return true;
      case 25353:
        purchases.onExpandInventory(clientSession, packet);
        return true;
      case 32119:
        catalog.onRequestCashInfo(clientSession);
        return true;
      case 39909:
        catalog.onProductList(clientSession, packet);
        return true;
      case 47580:
        storage.onClaim(clientSession, packet);
        return true;
      case 49569:
        log.info(
            "[storage] 0xC1A1 \u8bf7\u6c42 {}B body={}",
            packet.bodyLength(),
            Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 48)));
        if (storage.storageProbe(clientSession, packet)) {
          return true;
        }

        if (FeatureConfig.STORAGE_LIST_REPLY) {
          storage.onRequestStorageList(clientSession, packet);
        } else {
          this.logUnhandled(
              clientSession,
              packet,
              "\u4fdd\u5b58\u7bb1\u5217\u8868\uff08\u5f00\u5173\u5173\u95ed\uff09");
        }

        return true;
      case 49933:
        purchases.onPurchase(clientSession, packet);
        return true;
      default:
        return false;
    }
  }

  public boolean onSmartShopRequest(
      Session clientSession, Packet packet, int onSmartShopRequestIndex) {
    return catalog.onSmartShopRequest(clientSession, packet, onSmartShopRequestIndex);
  }

  static int catalogOffset(int page, int limit) {
    return FeatureCatalogRequests.catalogOffset(page, limit);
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

  static String printable(byte[] payload) {
    return FeatureShopPurchases.printable(payload);
  }

  static String findProductId(byte[] payload, List<String> entries) {
    return FeatureShopPurchases.findProductId(payload, entries);
  }

  public void pushInventory(Session clientSession) {
    inventory.pushInventory(clientSession);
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

  public void onMoveItem(Session clientSession, Packet packet) {
    inventory.onMoveItem(clientSession, packet);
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
