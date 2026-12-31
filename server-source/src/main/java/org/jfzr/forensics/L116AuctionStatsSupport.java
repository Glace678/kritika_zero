// 【模块职责】为 L116AuctionMadScorer 提供零装箱价格桶与开放寻址定向交易对计数器。
// 【上游入口与下游输出】仅由同包 L116AuctionMadScorer 调用，输出排序后的原生 long[] 与买卖定向频次。
// 【线程模型与不变量】每次全服评分独占实例，不跨线程共享；数组扩容保持确定性与无溢出。
// 【安全修改指南】修改扩容或哈希探测逻辑后，必须运行 L116AuctionMadScorerTest 验证 50,000 笔基准与全量断言。

package org.jfzr.forensics;

import java.util.Arrays;

final class L116AuctionStatsSupport {
  private L116AuctionStatsSupport() {}

  static final class PriceBucket {
    long[] values = new long[16];
    int size;
    String lastRawGrade;
    String lastRawCategory;
    PriceBucket lastFallbackBucket;
    boolean fallbackCached;

    void add(long price) {
      if (size == values.length) {
        values = Arrays.copyOf(values, values.length << 1);
      }
      values[size++] = price;
    }

    long[] sortedCopy() {
      long[] copy = Arrays.copyOf(values, size);
      Arrays.sort(copy);
      return copy;
    }
  }

  static final class DirectionalCounter {
    private long[] sellers;
    private long[] buyers;
    private int[] counts;
    private int mask;
    private int size;
    private int resizeThreshold;

    DirectionalCounter(int expectedEntries) {
      int cap = 16;
      while (cap < expectedEntries * 2) {
        cap <<= 1;
      }
      init(cap);
    }

    private void init(int capacity) {
      sellers = new long[capacity];
      buyers = new long[capacity];
      counts = new int[capacity];
      mask = capacity - 1;
      size = 0;
      resizeThreshold = (capacity * 3) >>> 2;
    }

    void increment(long sellerId, long buyerId) {
      if (size >= resizeThreshold) {
        rehash(sellers.length << 1);
      }
      int slot = mix(sellerId, buyerId) & mask;
      while (counts[slot] != 0) {
        if (sellers[slot] == sellerId && buyers[slot] == buyerId) {
          counts[slot]++;
          return;
        }
        slot = (slot + 1) & mask;
      }
      sellers[slot] = sellerId;
      buyers[slot] = buyerId;
      counts[slot] = 1;
      size++;
    }

    int get(long sellerId, long buyerId) {
      if (sellerId <= 0L || buyerId <= 0L) {
        return 0;
      }
      int slot = mix(sellerId, buyerId) & mask;
      while (counts[slot] != 0) {
        if (sellers[slot] == sellerId && buyers[slot] == buyerId) {
          return counts[slot];
        }
        slot = (slot + 1) & mask;
      }
      return 0;
    }

    private void rehash(int newCapacity) {
      long[] oldS = sellers;
      long[] oldB = buyers;
      int[] oldC = counts;
      init(newCapacity);
      for (int i = 0; i < oldC.length; i++) {
        if (oldC[i] == 0) {
          continue;
        }
        int slot = mix(oldS[i], oldB[i]) & mask;
        while (counts[slot] != 0) {
          slot = (slot + 1) & mask;
        }
        sellers[slot] = oldS[i];
        buyers[slot] = oldB[i];
        counts[slot] = oldC[i];
        size++;
      }
    }

    private static int mix(long a, long b) {
      long h = a * 0x9E3779B97F4A7C15L ^ Long.rotateLeft(b * 0xBF58476D1CE4E5B9L, 27);
      h ^= h >>> 33;
      h *= 0xFF51AFD7ED558CCDL;
      return (int) (h ^ (h >>> 33));
    }
  }
}
