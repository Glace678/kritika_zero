// 【模块职责】静态商品换汇价格图、套利检查与物品守恒。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】不创建额外线程或连接；沿用进场状态、消费校验与回滚策略。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService.PriceEdge;
import org.jfzr.feature.P12EconomyService.ArbitrageAuditResult;

final class P12MarketAudit {
  private P12MarketAudit() {}

  private record CachedAudit(ArbitrageAuditResult result, String fingerprint, long expiresAtNanos) {}

  private static final long DEFAULT_CACHE_TTL_MS = 5_000L;
  private static final String CACHE_TTL_PROP = "jfzr.arbitrage.cache.ttl.ms";

  private static final Map<Database, CachedAudit> ARBITRAGE_CACHE =
      Collections.synchronizedMap(new WeakHashMap<>());

  static void clearArbitrageCache(Database database) {
    if (database != null) {
      ARBITRAGE_CACHE.remove(database);
    }
  }

  private static long resolveCacheTtlNanos() {
    String raw = System.getProperty(CACHE_TTL_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_CACHE_TTL_MS * 1_000_000L;
    }
    try {
      long ms = Math.max(0L, Long.parseLong(raw.trim()));
      return Math.multiplyExact(ms, 1_000_000L);
    } catch (NumberFormatException | ArithmeticException ignored) {
      return DEFAULT_CACHE_TTL_MS * 1_000_000L;
    }
  }

  static boolean enforceRuntimeArbitrageGuard(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return true;
    }
    Database database = stateDao.database();
    P12ContentCatalogDao catalogDao = new P12ContentCatalogDao(database);
    String fingerprint = catalogDao.computeShopCatalogFingerprint();
    long now = System.nanoTime();
    CachedAudit cached = ARBITRAGE_CACHE.get(database);
    if (cached == null
        || !cached.fingerprint().equals(fingerprint)
        || now >= cached.expiresAtNanos()) {
      ArbitrageAuditResult fresh = auditRuntimeShopArbitrage(catalogDao);
      ARBITRAGE_CACHE.put(database, new CachedAudit(fresh, fingerprint, now + resolveCacheTtlNanos()));
      return !fresh.arbitrageDetected();
    }
    return !cached.result().arbitrageDetected();
  }

  static List<PriceEdge> buildRuntimeShopPriceEdges(P12ContentCatalogDao catalogDao) {
    return buildRuntimeShopPriceEdges(catalogDao.loadRuntimeNpcShopOffers());
  }

  static List<PriceEdge> buildRuntimeShopPriceEdges(
      List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    if (offers == null || offers.isEmpty()) {
      return List.of();
    }
    List<PriceEdge> edges = new ArrayList<>(offers.size() * 2);
    for (P12ContentCatalogDao.ShopOfferPrice offer : offers) {
      if (!offer.canSell() || offer.buyGold() <= 0L || offer.unitSellPrice() <= 0L) {
        continue;
      }
      String assetNode = "ITEM:" + offer.itemId();
      double buyRate = (double) Math.max(1, offer.stackCount()) / (double) offer.buyGold();
      double sellRate = (double) offer.unitSellPrice();
      edges.add(new PriceEdge("GOLD", assetNode, buyRate));
      edges.add(new PriceEdge(assetNode, "GOLD", sellRate));
    }
    return List.copyOf(edges);
  }

  static ArbitrageAuditResult auditRuntimeShopArbitrage(P12ContentCatalogDao catalogDao) {
    List<P12ContentCatalogDao.ShopOfferPrice> offers = catalogDao.loadRuntimeNpcShopOffers();
    return auditShopSnapshot(offers);
  }

  static ArbitrageAuditResult auditShopSnapshot(List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    if (offers == null || offers.isEmpty()) {
      return new ArbitrageAuditResult(0, false);
    }
    List<PriceEdge> edges = buildRuntimeShopPriceEdges(offers);
    boolean hasCycle = !edges.isEmpty() && hasNegativeWeightArbitrageCycle(edges);
    Map<String, Long> highestSell = new HashMap<>();
    Map<String, Long> lowestUnitBuy = new HashMap<>();
    for (var offer : offers) {
      if (offer.canSell() && offer.unitSellPrice() > 0L) {
        highestSell.merge(offer.itemId(), offer.unitSellPrice(), Math::max);
      }
      if (offer.buyGold() > 0L && offer.stackCount() > 0) {
        lowestUnitBuy.merge(offer.itemId(), offer.buyGold() / offer.stackCount(), Math::min);
      }
    }
    for (var entry : highestSell.entrySet()) {
      Long minBuy = lowestUnitBuy.get(entry.getKey());
      if (minBuy != null && entry.getValue() > minBuy) {
        hasCycle = true;
        break;
      }
    }
    return new ArbitrageAuditResult(offers.size(), hasCycle);
  }

  static boolean verifyUidConservation(
      Set<Long> beforePartyA,
      Set<Long> beforePartyB,
      Set<Long> afterPartyA,
      Set<Long> afterPartyB) {
    if (beforePartyA == null || beforePartyB == null || afterPartyA == null || afterPartyB == null) {
      return false;
    }
    for (Long uid : beforePartyA) {
      if (beforePartyB.contains(uid)) {
        return false;
      }
    }
    for (Long uid : afterPartyA) {
      if (afterPartyB.contains(uid)) {
        return false;
      }
    }
    Set<Long> unionBefore = new HashSet<>(beforePartyA);
    unionBefore.addAll(beforePartyB);
    Set<Long> unionAfter = new HashSet<>(afterPartyA);
    unionAfter.addAll(afterPartyB);
    return unionBefore.equals(unionAfter);
  }

  static boolean verifyCashExchangeConservation(
      long sellerGoldBefore,
      long sellerDiaBefore,
      long buyerGoldBefore,
      long buyerDiaBefore,
      long sellerGoldAfter,
      long sellerDiaAfter,
      long buyerGoldAfter,
      long buyerDiaAfter,
      long escrowedGoldDelta,
      long feeDia) {
    if (sellerGoldBefore < 0L || sellerDiaBefore < 0L || buyerGoldBefore < 0L || buyerDiaBefore < 0L
        || sellerGoldAfter < 0L || sellerDiaAfter < 0L || buyerGoldAfter < 0L || buyerDiaAfter < 0L
        || feeDia < 0L) {
      return false;
    }
    try {
      long goldBefore = Math.addExact(sellerGoldBefore, buyerGoldBefore);
      long goldAfter = Math.addExact(Math.addExact(sellerGoldAfter, buyerGoldAfter), escrowedGoldDelta);
      long diaBefore = Math.addExact(sellerDiaBefore, buyerDiaBefore);
      long diaAfter = Math.addExact(Math.addExact(sellerDiaAfter, buyerDiaAfter), feeDia);
      return goldBefore == goldAfter && diaBefore == diaAfter;
    } catch (ArithmeticException overflow) {
      return false;
    }
  }

  static boolean verifyBettingPoolConservation(
      long totalPoolStake, long totalPayout, long feeCollected) {
    if (totalPoolStake < 0L || totalPayout < 0L || feeCollected < 0L) {
      return false;
    }
    try {
      return Math.addExact(totalPayout, feeCollected) <= totalPoolStake;
    } catch (ArithmeticException overflow) {
      return false;
    }
  }

  static boolean hasNegativeWeightArbitrageCycle(List<PriceEdge> edges) {
    if (edges == null || edges.isEmpty()) {
      return false;
    }
    Set<String> assets = new HashSet<>();
    for (PriceEdge edge : edges) {
      if (edge.rate() <= 0.0 || !Double.isFinite(edge.rate())) {
        throw new IllegalArgumentException("Exchange/shop rate must be strictly positive");
      }
      assets.add(edge.fromAsset());
      assets.add(edge.toAsset());
    }
    Map<String, Double> distance = new HashMap<>();
    for (String asset : assets) {
      distance.put(asset, 0.0);
    }
    int vertexCount = assets.size();
    for (int step = 0; step < vertexCount - 1; step++) {
      if (!relaxAllEdges(edges, distance)) {
        return false;
      }
    }
    return relaxAllEdges(edges, distance);
  }

  private static boolean relaxAllEdges(List<PriceEdge> edges, Map<String, Double> distance) {
    boolean improved = false;
    for (PriceEdge edge : edges) {
      double weight = -Math.log(edge.rate());
      double candidate = distance.get(edge.fromAsset()) + weight;
      if (candidate < distance.get(edge.toAsset()) - 1e-9) {
        distance.put(edge.toAsset(), candidate);
        improved = true;
      }
    }
    return improved;
  }
}
