package org.jfzr.protocol;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.DirectPurchaseDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;

public final class ShopBusinessFrames {
  private final GameContext context;

  public ShopBusinessFrames(GameContext var1) {
    this.context = Objects.requireNonNull(var1);
  }

  public Packet directProducts() {
    return new Packet(46965, new DirectPurchaseDao(this.context.database()).encodedCatalog());
  }

  public Packet specialOffer() {
    try {
      Path var1 = Path.of(this.context.config().resourceRoot(), "Common/Database/SpecialOfferCashShopInfo.xml");
      QuestRulesDao.Value var2 = QuestRulesDao.read(QuestRulesDao.document(var1).getDocumentElement()).child("SpecialOfferCashShopInfo");
      return new Packet(
        16849,
        MiscProtocolCodec.encode(
          16849,
          Map.of(
            "Info",
            Map.of("Enable", Boolean.parseBoolean(var2.value("Enable")) ? 1L : 0L, "StartTime", var2.value("StartTime"), "EndTime", var2.value("EndTime"))
          )
        )
      );
    } catch (Exception var3) {
      throw new IllegalStateException("Read special-offer business configuration failed", var3);
    }
  }
}
