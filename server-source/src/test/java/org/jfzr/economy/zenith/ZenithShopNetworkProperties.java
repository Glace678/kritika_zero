/*
 * 【模块职责】从双表隔离投影走正式商品 DAO 和经济守卫，复查每条可回售边及跨商店最大回收价。
 * 【上游入口与下游输出】zenith_shop_network.py 提供临时只读投影；逐种子输出真实商品数、边数及对照结果。
 * 【线程模型与不变量】进程独占新库，不改生产表。每次打乱全量报价，用整数除法独立核验所有可回售组合。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留单金差、同价与跨店对照。真实表有利差必须显式报错，严禁过滤。
 */
package org.jfzr.economy.zenith;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12ContentCatalogDao.ShopOfferPrice;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EconomyService.PriceEdge;

public final class ZenithShopNetworkProperties {
  private record Market(List<ShopOfferPrice> prices, Map<String, Long> resale, String digest) {}
  private record Checks(int integer, int graph) {}
  private record Observation(int edges, long lowMargin, int positive) {}

  private ZenithShopNetworkProperties() {}

  private static void require(boolean condition, String failure) {
    if (!condition) {
      throw new AssertionError(failure);
    }
  }

  private static List<ShopOfferPrice> readMarket() throws Exception {
    var input = Path.of("projection.db").toAbsolutePath();
    require(Files.isRegularFile(input) && !Files.isSymbolicLink(input), "projection");
    Path path = Files.createDirectory(Path.of("local")).resolve("catalogue.db");
    try (var database = new Database(path.toString())) {
      importProjection(database, input);
      var catalogue = new P12ContentCatalogDao(database);
      var prices = catalogue.loadRuntimeNpcShopOffers();
      var result = P12EconomyService.auditRuntimeShopArbitrage(catalogue);
      require(!prices.isEmpty() && result.offersAudited() == prices.size(), "discarded offers");
      require(!result.arbitrageDetected(), "positive cycle in real resale catalogue");
      return prices;
    }
  }

  private static void importProjection(Database database, Path input) throws Exception {
    try (var link = database.open();
        var attach = link.prepareStatement("ATTACH DATABASE ? AS source");
        var statement = link.createStatement()) {
      attach.setString(1, input.toUri().toASCIIString() + "?mode=ro&immutable=1");
      attach.execute();
      statement.execute("CREATE TABLE SellItem AS SELECT * FROM source.SellItem");
      statement.execute("CREATE TABLE ItemInfo AS SELECT * FROM source.ItemInfo");
      statement.execute("DETACH DATABASE source");
    }
  }

  private static Market describe(List<ShopOfferPrice> prices) throws Exception {
    var resale = new HashMap<String, Long>();
    var rows = new ArrayList<String>();
    var digester = MessageDigest.getInstance("SHA-256");
    for (var offer : prices) {
      String item = offer.itemId();
      require(item != null && !item.isBlank(), "item key");
      require(offer.buyGold() > 0 && offer.stackCount() > 0, "stock amount");
      require(offer.unitSellPrice() > 0 && offer.canSell(), "resale eligibility");
      resale.merge(item, offer.unitSellPrice(), Math::max);
      String row = item + "\t" + offer.buyGold() + "\t" + offer.stackCount() + "\t" + offer.unitSellPrice();
      rows.add(HexFormat.of().formatHex(digester.digest(row.getBytes(StandardCharsets.UTF_8))));
    }
    Collections.sort(rows);
    String text = String.join("\n", rows);
    String digest = HexFormat.of().formatHex(digester.digest(text.getBytes(StandardCharsets.US_ASCII)));
    return new Market(prices, Map.copyOf(resale), digest);
  }

  private static int edgeCount(List<ShopOfferPrice> prices) {
    var edges = P12EconomyService.buildRuntimeShopPriceEdges(prices);
    require(edges.size() == prices.size() * 2, "missing bid or ask");
    for (PriceEdge edge : edges) {
      require(Double.isFinite(edge.rate()) && edge.rate() > 0, "non-finite rate");
    }
    require(!P12EconomyService.hasNegativeWeightArbitrageCycle(edges), "Bellman-Ford: real positive cycle");
    return edges.size();
  }

  private static Observation inspect(List<ShopOfferPrice> prices, Map<String, Long> resale) {
    long low = Long.MAX_VALUE;
    int positive = 0;
    for (var offer : prices) {
      long value = resale.get(offer.itemId());
      if (value > offer.buyGold() / offer.stackCount()) {
        positive++;
        continue;
      }
      long margin = Math.subtractExact(offer.buyGold(), Math.multiplyExact(value, offer.stackCount()));
      low = Math.min(low, margin);
    }
    require(positive == 0, "integer cross-shop resale profit");
    var result = P12EconomyService.auditShopSnapshot(prices);
    require(result.offersAudited() == prices.size() && !result.arbitrageDetected(), "snapshot");
    return new Observation(edgeCount(prices), low, positive);
  }

  private static Checks controls(SplittableRandom draw) {
    int exact = 0;
    int count = draw.nextInt(1, Integer.MAX_VALUE);
    long unit = draw.nextLong(2, 2_100_000_000L);
    long equal = Math.multiplyExact(unit, count);
    var second = new ShopOfferPrice("B", "control", unit + 7, 1, unit, true);
    for (int offset = -1; offset <= 1; offset++) {
      var first = new ShopOfferPrice("A", "control", equal + offset, count, unit - 1, true);
      var result = P12EconomyService.auditShopSnapshot(List.of(first, second));
      require(result.offersAudited() == 2, "cross-shop control");
      require(result.arbitrageDetected() == (offset < 0), "one-gold cross-shop control");
      exact++;
    }
    double ratio = draw.nextDouble(0.25, 2.0);
    var bid = new PriceEdge("gold", "asset", ratio);
    var ask = new PriceEdge("asset", "gold", 1.5 / ratio);
    boolean detected = P12EconomyService.hasNegativeWeightArbitrageCycle(List.of(bid, ask));
    require(detected, "positive control");
    return new Checks(exact, Boolean.compare(detected, false));
  }

  private static void trial(Market market, long seed, BufferedWriter writer) throws Exception {
    var draw = new SplittableRandom(seed);
    var prices = new ArrayList<>(market.prices());
    for (int end = prices.size() - 1; end > 0; end--) {
      Collections.swap(prices, end, draw.nextInt(end + 1));
    }
    var observed = inspect(prices, market.resale());
    var checked = controls(draw);
    writer.write(seed + "," + observed.edges() + "," + observed.lowMargin() + "," + observed.positive());
    writer.write("," + checked.integer() + "," + checked.graph() + "\n");
  }

  public static void main(String[] args) throws Exception {
    long start = Long.parseLong(args[0]);
    int count = Integer.parseInt(args[1]);
    require(count >= 10000, "insufficient samples");
    var market = describe(readMarket());
    require(market.digest().equals(args[2]), "independent projection mismatch");
    var file = Path.of("trials.csv");
    try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
      writer.write("seed,edges,minimum_margin,positive_cycles,integer_controls,graph_controls\n");
      for (int index = 0; index < count; index++) {
        trial(market, Math.addExact(start, index), writer);
      }
    }
    System.out.printf("{\"offers\":%d,\"items\":%d,\"runs\":%d,\"pid\":%d}%n",
        market.prices().size(), market.resale().size(), count, ProcessHandle.current().pid());
  }
}
