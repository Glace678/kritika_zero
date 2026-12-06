package org.jfzr.feature;

import java.util.List;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.PackageUseCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PackageUseService {
  private static final Logger log = LoggerFactory.getLogger(PackageUseService.class);

  private PackageUseService() {
  }

  public static void open(GameContext var0, Session var1, Packet var2) {
    PackageUseCodec.Request var3 = null;

    ConsumableUseDao.Outcome var4;
    try {
      var3 = PackageUseCodec.request(var2.body());
      if (var1.characterId() <= 0 || var3.cash() || !var3.require().isBlank()) {
        throw new IllegalArgumentException("Unverified cash/key package request");
      }

      int var5 = var3.tab();
      int var6 = var3.slot();
      if (var5 < 0 || var6 == 65535) {
        List var7 = var0.features()
          .db()
          .inventory((long)var1.characterId())
          .stream()
          .filter(var1x -> !var1x.equipped() && var1x.itemId().equals(requestItem(var2)))
          .toList();
        if (var7.size() != 1) {
          throw new IllegalArgumentException("Package source is not unique");
        }

        var5 = ((FeatureDb.InvRow)var7.getFirst()).tab();
        var6 = ((FeatureDb.InvRow)var7.getFirst()).slot();
      }

      var4 = new ConsumableUseDao(var0.database())
        .open((long)var1.characterId(), var5, var6, var1.villageEntry(), var1.combatPlayerHp() == 0.0, var3.item(), var3.count(), var3.selected());
      log.info(
        "[package-use] char={} item={} tab={} slot={} count={} selected={} code={} detail={}",
        new Object[]{var1.characterId(), var3.item(), var5, var6, var3.count(), var3.selected(), var4.code(), var4.detail()}
      );
    } catch (RuntimeException var9) {
      log.warn("[package-use] rejected: {}", var9.getMessage());
      var4 = new ConsumableUseDao.Outcome("INVALID_DATA", "", null, 0, List.of(), "");
    }

    if (var4.ok()) {
      byte[] var10 = ConsumableUseCodec.used(var4.before(), var4.remaining());
      int var12 = var4.before().count() - var4.remaining();

      for (int var14 = 0; var14 < 4; var14++) {
        var10[var10.length - 12 + var14] = (byte)(-var12 >>> 8 * var14);
      }

      var0.sendPacket(var1, new Packet(60812, var10));

      for (FeatureDb.InventoryChange var8 : var4.rewards()) {
        var0.sendPacket(var1, new Packet(60812, BackpackSender.buildAcquired(var8)));
      }
    }

    var0.sendPacket(var1, new Packet(59175, PackageUseCodec.reply(var0, var1, var3, var4)));
    var0.sendPacket(var1, new Packet(58770, new PacketWriter().u8(var4.ok() ? 1 : 0).toByteArray()));
    if (!var4.ok()) {
      boolean var11 = var4.code().equals("UNSUPPORTED_PACKAGE") && !var4.detail().startsWith("Selected ");
      String var13 = var4.code().equals("INVENTORY_FULL")
        ? "\u80cc\u5305\u7a7a\u95f4\u4e0d\u8db3\uff0c\u793c\u5305\u5df2\u4fdd\u7559\u3002"
        : (
          var11
            ? "\u8be5\u793c\u5305\u6682\u4e0d\u652f\u6301\uff0c\u7269\u54c1\u5df2\u4fdd\u7559\u3002"
            : "\u793c\u5305\u6761\u4ef6\u6216\u9009\u62e9\u4e0d\u5339\u914d\uff0c\u7269\u54c1\u5df2\u4fdd\u7559\u3002"
        );
      var0.sendPacket(var1, new Packet(3695, RoleListBuilder.wstr(var13)));
    }
  }

  private static String requestItem(Packet var0) {
    return QuestCodec.readString(new PacketReader(var0.body()));
  }
}
