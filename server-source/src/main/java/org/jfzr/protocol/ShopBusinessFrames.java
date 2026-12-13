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
