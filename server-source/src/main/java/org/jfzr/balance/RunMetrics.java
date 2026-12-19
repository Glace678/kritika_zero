/*
 * 【模块职责】根据本局真实击杀、连击、受击和死亡累计独立计数，计算服务端评分与任务证据。
 * 【上游入口与下游输出】Session 与 StageCombatState 记录事件；复活、波次、塔和普通关卡使用对应读口。
 * 【线程模型与不变量】写操作及复合快照保持同一把锁；死亡单值单独发布，不能拼装成复合快照。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整计数需重跑 StageFailureRegression 并核对重置与并发快照。
 */
package org.jfzr.balance;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** Room-owned counters. Timings come from the server, never from a client-supplied grade. */
public final class RunMetrics {
  public record Weights(double chain, double simultaneous) {
    private static final Pattern EXPRESSION =
        Pattern.compile(
            "(?s)function\\s+CalculateScore\\s*\\(\\s*avgChainkill\\s*,\\s*avgMultikill\\s*\\)\\s*"
                + "return\\s+avgChainkill\\s*\\*\\s*([0-9]+(?:\\.[0-9]+)?)\\s*\\+\\s*"
                + "avgMultikill\\s*\\*\\s*([0-9]+(?:\\.[0-9]+)?)\\s*;?\\s*end");

    public Weights {
      if (!Double.isFinite(chain)
          || !Double.isFinite(simultaneous)
          || chain < 0
          || simultaneous < 0
          || chain + simultaneous <= 0) {
        throw new IllegalArgumentException("Invalid score weights");
      }
    }

    public static Weights load(Path root) {
      try {
        var text =
            Files.readString(
                root.resolve("Common/Script/Formula/ScoreFomula.lua"), StandardCharsets.ISO_8859_1);
        var matcher = EXPRESSION.matcher(text);
        if (!matcher.find()) {
          throw new IllegalArgumentException(
              "Unsupported CalculateScore expression; refusing to invent weights");
        }

        return new Weights(
            Double.parseDouble(matcher.group(1)), Double.parseDouble(matcher.group(2)));
      } catch (java.io.IOException ioException) {
        throw new IllegalStateException("Cannot load local score formula", ioException);
      }
    }
  }

  public record Snapshot(
      long kills, long hitsTaken, long deaths, long score, String tier, String nativeRank) {}

  private long kills, hits, chainGroups, multiGroups, lastKill;
  private volatile long deaths;
  private long currentMulti, currentChain;
  private final java.util.Map<Long, Long> endedChains = new java.util.HashMap<>();
  private final java.util.Map<Long, Long> endedMultis = new java.util.HashMap<>();

  public synchronized void reset() {
    kills = hits = chainGroups = multiGroups = lastKill = currentMulti = currentChain = 0;
    endedMultis.clear();
    endedChains.clear();
    deaths = 0;
  }

  public record QuestEvidence(
      long hits, java.util.Map<Long, Long> groupSizes, java.util.Map<Long, Long> chainSizes) {
    public long groupsAtLeast(long n) {
      return groupsAtLeast(groupSizes, n);
    }

    public long chainsAtLeast(long n) {
      return groupsAtLeast(chainSizes, n);
    }

    private static long groupsAtLeast(java.util.Map<Long, Long> groups, long n) {
      return groups.entrySet().stream()
          .filter(entry -> entry.getKey() >= n)
          .mapToLong(java.util.Map.Entry::getValue)
          .sum();
    }
  }

  public synchronized QuestEvidence questEvidence() {
    return new QuestEvidence(
        hits, includingCurrent(endedMultis, currentMulti), includingCurrent(endedChains, currentChain));
  }

  private static java.util.Map<Long, Long> includingCurrent(
      java.util.Map<Long, Long> ended, long current) {
    var all = new java.util.HashMap<>(ended);
    if (current > 0) {
      all.merge(current, 1L, Long::sum);
    }
    return java.util.Map.copyOf(all);
  }

  public synchronized void kill(long now) {
    if (kills == 0 || now - lastKill > 3_000_000_000L) {
      chainGroups++;
      if (currentChain > 0) {
        endedChains.merge(currentChain, 1L, Long::sum);
      }
      currentChain = 0;
    }

    if (kills == 0 || now - lastKill > 350_000_000L) {
      multiGroups++;
      if (currentMulti > 0) {
        endedMultis.merge(currentMulti, 1L, Long::sum);
      }
      currentMulti = 0;
    }
    currentMulti++;
    currentChain++;
    kills++;
    lastKill = now;
  }

  /** 单值供波次与复活校验读取；结算、评分与任务仍在原锁内取复合快照。 */
  public long deathCount() {
    return deaths;
  }

  public synchronized void hitTaken(boolean died) {
    hits++;
    if (died) {
      deaths++;
    }
  }

  public synchronized Snapshot snapshot(Weights inputWeights) {
    return snapshot(inputWeights, -1L, 0);
  }

  public synchronized Snapshot snapshot(Weights inputWeights, long elapsedMillis, int difficulty) {
    double chain = kills == 0 ? 0 : (double) kills / chainGroups,
        simultaneous = kills == 0 ? 0 : (double) kills / multiGroups;
    long score =
        Math.max(
            0,
            Math.round(chain * inputWeights.chain() + simultaneous * inputWeights.simultaneous()));
    // Local single-player grade, not a claim about unavailable native F_* thresholds.
    // Slower than 15s/kill, hits and deaths reduce grade; difficulty never awards free kills.
    if (kills > 0 && elapsedMillis >= 0) {
      long pace = Math.min(30, Math.max(0, elapsedMillis / 1000 / Math.max(1, kills) - 15));
      score =
          Math.max(
              0,
              score
                  + 4L * Math.clamp(difficulty, 0, 3)
                  - Math.min(25L, hits * 2)
                  - Math.min(60L, deaths * 15)
                  - pace);
    }
    // The dated native table tops out at SS. SSS is an economy tier only, not an unsupported wire
    // string.
    String tier;
    if (score >= 180) {
      tier = "SSS";
    } else {
      if (score >= 110) {
        tier = "SS";
      } else {
        if (score >= 80) {
          tier = "S";
        } else {
          if (score >= 62) {
            tier = "A";
          } else {
            tier = "B";
          }
        }
      }
    }

    return new Snapshot(kills, hits, deaths, score, tier, "SSS".equals(tier) ? "SS" : tier);
  }
}
