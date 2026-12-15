// 【模块职责】对生涯方案运行镜像随机样本并估计费用、尝试次数和方差。
// 【上游入口与下游输出】EconomyWorkbench 传入 CareerInputs、EconomyPlan 与种子；输出各阶段统计。
// 【线程模型与不变量】镜像对共享同一随机流，不同对相互独立；控制变量使用已知矩。
// 【安全修改指南（供人类与轻量 AI 阅读）】更换转移规则须更新解析矩和控制变量，比较重复种子的误差及方差报告。

package org.jfzr.balance.equilibrium;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Replays complete modeled Lv1→70 careers in antithetic pairs. Counts are stones/attempts
 * and gold; each pair uses one independent random stream, shared across its mirror careers.
 * Clipped upgrade costs are controls with exactly computable first and second moments.
 * A fixed coefficient of one avoids estimating a coefficient from the reported samples.
 */
public final class CareerMonteCarlo {
    private static final int CONTROL_ATTEMPT_CAP = 6;
    private static final int CONTROL_SUCCESS_BONUS = 5;
    private static final double RELATIVE_ERROR_LIMIT = 0.0015;
    private static final double REDUCTION_LIMIT = 4.0;
    private static final double EPSILON = 1e-7;

    public record Metric(double reference, double raw, double adjusted, double relativeError, double rawStdError,
                         double adjustedStdError, double combinedVarianceReduction, double antitheticReduction) {
        public boolean passes() {
            return relativeError < RELATIVE_ERROR_LIMIT && combinedVarianceReduction >= REDUCTION_LIMIT;
        }
    }

    public record Quantile(String units, double probability, int reference, int raw, int adjusted,
                           double adjustedCdfAtReference, double relativeQuantileError) {
    }

    public record BandMetrics(Metric attempts, Metric gold, Metric attemptVariance, Metric goldVariance,
                              double averageLootWait, double meanLootWait, int longestLootWait,
                              double averageInflow, double averageSink, double netShare,
                              double lastBalanceMean, double averageElectiveShopShortfall,
                              double averageStonesRemaining, double meanStonesRemaining,
                              List<Quantile> quantiles) {
    }

    public record Report(int careers, long seed, int completed, int insolvencies, int independentCompleted,
                         List<BandMetrics> bands, double meanInflow, double meanSink, double netShare,
                         double averageRemainingStones) {
    }

    private static final class Running {
        private long count;
        private double mean;
        private double squared;

        void add(double value) {
            count++;
            double difference = value - mean;
            mean += difference / count;
            squared += difference * (value - mean);
        }

        double variance() {
            if (count < 2) {
                return 0.0;
            }
            return Math.max(0.0, squared / (count - 1));
        }

        double varianceOfMean() {
            return variance() / count;
        }
    }

    private static final class CrossMoment {
        private final Running x = new Running();
        private final Running y = new Running();
        private double crossProduct;

        void add(double xValue, double yValue) {
            double delta = xValue - x.mean;
            x.add(xValue);
            y.add(yValue);
            crossProduct += delta * (yValue - y.mean);
        }

        double influenceVariance(double center) {
            double slope = -2.0 * (x.mean - center);
            double covariance = crossProduct / (x.count - 1);
            double influence = y.variance() + slope * slope * x.variance() + 2.0 * slope * covariance;
            return Math.max(0.0, influence) / x.count;
        }
    }

    private record Control(double clippedMean, double clippedVariance) {
    }

    private static final class Estimator {
        private final Control control;
        private final Running raw = new Running();
        private final Running rawPair = new Running();
        private final Running adjustedPair = new Running();
        private final CrossMoment rawCenteredSquare = new CrossMoment();
        private final CrossMoment rawPairCenteredSquare = new CrossMoment();
        private final CrossMoment adjustedPairCenteredSquare = new CrossMoment();

        Estimator(Control control) {
            this.control = control;
        }

        void addPair(double first, double second, double firstClip, double secondClip) {
            double center = control.clippedMean();
            double firstCentered = square(first - center);
            double secondCentered = square(second - center);
            double clippedSquare = 0.5 * (square(firstClip - center) + square(secondClip - center));
            double pair = 0.5 * (first + second);
            double midpointClip = 0.5 * (firstClip + secondClip);
            rawPair.add(pair);
            adjustedPair.add(pair - midpointClip + center);
            double secondMoment = 0.5 * (firstCentered + secondCentered);
            rawPairCenteredSquare.add(pair, secondMoment);
            adjustedPairCenteredSquare.add(pair - midpointClip + center,
                secondMoment - clippedSquare + control.clippedVariance());
        }

        void addIndependent(double value) {
            raw.add(value);
            rawCenteredSquare.add(value, square(value - control.clippedMean()));
        }

        Metric meanResult(double reference) {
            return metric(reference, raw.mean, adjustedPair.mean, raw.varianceOfMean(),
                adjustedPair.varianceOfMean(), rawPair.varianceOfMean());
        }

        Metric varianceResult(double reference) {
            // Correct the plug-in variance for Monte Carlo error in its estimated first moment.
            double center = control.clippedMean();
            double rawVariance = rawCenteredSquare.y.mean - square(raw.mean - center) + raw.varianceOfMean();
            double adjustedVariance = adjustedPairCenteredSquare.y.mean - square(adjustedPair.mean - center)
                + adjustedPair.varianceOfMean();
            double rawError = rawCenteredSquare.influenceVariance(center);
            double pairError = rawPairCenteredSquare.influenceVariance(center);
            double adjustedError = adjustedPairCenteredSquare.influenceVariance(center);
            return metric(reference, rawVariance, adjustedVariance, rawError, adjustedError, pairError);
        }
    }

    private static final class HistogramControl {
        private static final double[] RANKS = {0.95, 0.99, 0.999};
        private final String units;
        private final int[] actual;
        private final int[] surrogate;
        private final int[] independent;
        private final double[] reference;
        private final double[] surrogateCdf;
        private int observations;
        private int independentObservations;

        HistogramControl(String units, double[] reference, double[] surrogatePmf) {
            this.units = units;
            this.reference = reference;
            actual = new int[reference.length];
            surrogate = new int[reference.length];
            independent = new int[reference.length];
            surrogateCdf = EnhancementChain.cdf(surrogatePmf);
        }

        void add(int observed, int approximation) {
            actual[observed]++;
            surrogate[approximation]++;
            observations++;
        }

        void addIndependent(int observed) {
            independent[observed]++;
            independentObservations++;
        }

        List<Quantile> quantiles() {
            double[] estimate = cumulative(true);
            double[] naive = cumulative(false);
            List<Quantile> quantiles = new ArrayList<>();
            for (double rank : RANKS) {
                int truth = EnhancementChain.quantile(reference, rank);
                int estimated = invert(estimate, rank);
                int empirical = invert(naive, rank);
                double error = Math.abs(estimated - truth) / (double) truth;
                quantiles.add(new Quantile(units, rank, truth, empirical, estimated, estimate[truth], error));
            }
            return quantiles;
        }

        private double[] cumulative(boolean corrected) {
            double[] cdf = new double[actual.length];
            int empiricalCount = 0;
            int proxyCount = 0;
            int independentCount = 0;
            for (int cost = 0; cost < actual.length; cost++) {
                empiricalCount += actual[cost];
                proxyCount += surrogate[cost];
                independentCount += independent[cost];
                if (corrected) {
                    int proxyIndex = Math.min(cost, surrogateCdf.length - 1);
                    cdf[cost] = surrogateCdf[proxyIndex] + (empiricalCount - proxyCount) / (double) observations;
                } else {
                    cdf[cost] = independentCount / (double) independentObservations;
                }
            }
            return cdf;
        }

        private int invert(double[] cdf, double rank) {
            // Shape correction only at inversion: take the first supported value crossing the threshold.
            for (int cost = 0; cost < cdf.length; cost++) {
                if (reference[cost] > 0 && cdf[cost] >= rank) {
                    return cost;
                }
            }
            throw new ArithmeticException("Estimated CDF is missing terminal mass");
        }
    }

    private static final class BandSamples {
        private final EconomyPlan.Band policy;
        private final int[][] chances;
        private final Estimator attempts;
        private final Estimator gold;
        private final HistogramControl attemptHistogram;
        private final HistogramControl goldHistogram;
        private final Running loot = new Running();
        private final Running inflow = new Running();
        private final Running sink = new Running();
        private final Running balance = new Running();
        private final Running electiveGap = new Running();
        private final Running stoneBalance = new Running();
        private int longestLootWait;

        BandSamples(EconomyPlan.Band policy) {
            this.policy = policy;
            EnhancementChain chain = policy.anchor().chain();
            chances = chances(chain);
            EnhancementChain.Distribution reference = chain.distributions();
            EnhancementChain.Distribution alternate = proxyDistribution(chain, chances);
            attempts = new Estimator(control(alternate.attempts()));
            gold = new Estimator(control(alternate.gold()));
            attemptHistogram = new HistogramControl(
                "attempts_or_stones", reference.attempts(), alternate.attempts());
            goldHistogram = new HistogramControl("gold", reference.gold(), alternate.gold());
        }

        void add(GearOutcome first, GearOutcome second, Ledger firstLedger, Ledger secondLedger) {
            attempts.addPair(first.attempts(), second.attempts(),
                first.clippedAttempts(), second.clippedAttempts());
            gold.addPair(first.gold(), second.gold(), first.clippedGold(), second.clippedGold());
            observe(first, firstLedger);
            observe(second, secondLedger);
        }

        void addIndependent(GearOutcome outcome) {
            attempts.addIndependent(outcome.attempts());
            gold.addIndependent(outcome.gold());
            attemptHistogram.addIndependent(outcome.attempts());
            goldHistogram.addIndependent(outcome.gold());
        }

        private void observe(GearOutcome outcome, Ledger ledger) {
            attemptHistogram.add(outcome.attempts(), outcome.clippedAttempts());
            goldHistogram.add(outcome.gold(), outcome.clippedGold());
            loot.add(ledger.lootWait);
            longestLootWait = Math.max(longestLootWait, ledger.lootWait);
            inflow.add(ledger.inflow);
            sink.add(ledger.sink);
            balance.add(ledger.balance);
            electiveGap.add(ledger.electiveGap);
            stoneBalance.add(ledger.stones);
        }

        BandMetrics result(double expectedStones) {
            EnhancementChain.Moments moments = policy.anchor().moments();
            return new BandMetrics(attempts.meanResult(moments.attempts()), gold.meanResult(moments.gold()),
                attempts.varianceResult(moments.attemptVariance()), gold.varianceResult(moments.goldVariance()),
                loot.mean, expectedLootWait(policy), longestLootWait, inflow.mean, sink.mean,
                (inflow.mean - sink.mean) / inflow.mean, balance.mean, electiveGap.mean, stoneBalance.mean,
                expectedStones, quantileReport());
        }

        private List<Quantile> quantileReport() {
            List<Quantile> report = new ArrayList<>(attemptHistogram.quantiles());
            report.addAll(goldHistogram.quantiles());
            return List.copyOf(report);
        }
    }

    private record GearOutcome(int attempts, int clippedAttempts, int gold, int clippedGold) {
    }

    private static final class Ledger {
        private double balance;
        private double inflow;
        private double sink;
        private double electiveGap;
        private int stones;
        private int lootWait;
        private boolean hasLoot;
        private boolean solvent;
        private int level;

        void reset() {
            balance = 0.0;
            stones = 0;
            solvent = true;
            level = 1;
        }

        void resetBand() {
            inflow = 0.0;
            sink = 0.0;
            electiveGap = 0.0;
            lootWait = 0;
            hasLoot = false;
        }

        void earn(double gold, int earnedStones) {
            balance += gold;
            inflow += gold;
            stones += earnedStones;
        }

        void debit(double gold) {
            balance -= gold;
            sink += gold;
            if (balance < -EPSILON) {
                solvent = false;
            }
        }

        void loot(int draw, int cutoff, int pity) {
            if (!hasLoot) {
                lootWait++;
                hasLoot = draw < cutoff || lootWait == pity;
            }
        }
    }

    private CareerMonteCarlo() {
    }

    public static Report run(CareerInputs inputs, EconomyPlan.Plan plan, int careers, long seed) {
        if (careers < 4 || careers % 2 != 0) {
            throw new IllegalArgumentException("An even number of at least four careers is required");
        }
        SplittableRandom random = new SplittableRandom(seed);
        List<BandSamples> samples = plan.bands().stream().map(BandSamples::new).toList();
        List<List<CareerInputs.Clear>> route = new ArrayList<>();
        for (int band = 0; band < CareerInputs.BRACKETS; band++) {
            route.add(inputs.clearsInBand(band));
        }
        int completed = 0;
        int insolvent = 0;
        Ledger first = new Ledger();
        Ledger second = new Ledger();
        for (int pair = 0; pair < careers / 2; pair++) {
            first.reset();
            second.reset();
            for (int band = 0; band < CareerInputs.BRACKETS; band++) {
                replayBand(route.get(band), samples.get(band), first, second, random);
            }
            completed += completed(first);
            completed += completed(second);
            insolvent += 2 - completed(first) - completed(second);
        }
        int naiveCompleted = runIndependent(samples, route, careers, seed ^ 0x6e624eb7c7afc82bL);
        return summarize(samples, careers, seed, completed, insolvent, naiveCompleted);
    }

    private static int runIndependent(List<BandSamples> samples, List<List<CareerInputs.Clear>> route,
                                      int careers, long seed) {
        SplittableRandom independent = new SplittableRandom(seed);
        Ledger ledger = new Ledger();
        int completed = 0;
        for (int career = 0; career < careers; career++) {
            ledger.reset();
            for (int band = 0; band < CareerInputs.BRACKETS; band++) {
                replayIndependentBand(route.get(band), samples.get(band), ledger, independent);
            }
            completed += completed(ledger);
        }
        return completed;
    }

    private static void replayIndependentBand(List<CareerInputs.Clear> clears, BandSamples samples, Ledger ledger,
                                              SplittableRandom random) {
        ledger.resetBand();
        for (CareerInputs.Clear clear : clears) {
            replayClear(ledger, clear, samples.policy, random.nextInt(clear.low(), clear.high() + 1));
            int lootDraw = random.nextInt(EnhancementChain.BASIS_POINTS);
            ledger.loot(lootDraw, lootCutoff(samples.policy), samples.policy.lootPity());
        }
        GearOutcome outcome = simulateIndependentGear(samples, random);
        settleBand(ledger, outcome, samples.policy);
        samples.addIndependent(outcome);
    }

    private static GearOutcome simulateIndependentGear(BandSamples samples, SplittableRandom random) {
        int totalAttempts = 0;
        int totalGold = 0;
        for (int level = 0; level < samples.chances.length; level++) {
            int attempts = independentAttempts(samples.chances[level], random);
            totalAttempts += attempts;
            totalGold += attempts * samples.policy.anchor().chain().fee(level);
        }
        return new GearOutcome(totalAttempts, 0, totalGold, 0);
    }

    private static int independentAttempts(int[] rates, SplittableRandom random) {
        for (int attempt = 0; attempt < rates.length; attempt++) {
            if (random.nextInt(EnhancementChain.BASIS_POINTS) < rates[attempt]) {
                return attempt + 1;
            }
        }
        throw new IllegalStateException("Independent upgrade path did not absorb");
    }

    private static int completed(Ledger ledger) {
        if (ledger.solvent && ledger.level == CareerInputs.TERMINAL_LEVEL) {
            return 1;
        }
        return 0;
    }

    private static void replayBand(List<CareerInputs.Clear> clears, BandSamples samples, Ledger first,
                                   Ledger second, SplittableRandom random) {
        first.resetBand();
        second.resetBand();
        for (CareerInputs.Clear clear : clears) {
            int draw = random.nextInt(clear.low(), clear.high() + 1);
            int mirror = clear.high() - (draw - clear.low());
            replayClear(first, clear, samples.policy, draw);
            replayClear(second, clear, samples.policy, mirror);
            int lootDraw = random.nextInt(EnhancementChain.BASIS_POINTS);
            first.loot(lootDraw, lootCutoff(samples.policy), samples.policy.lootPity());
            second.loot(mirrorBasisPoint(lootDraw), lootCutoff(samples.policy), samples.policy.lootPity());
        }
        GearOutcome[] gear = pairedGear(samples, random);
        settleBand(first, gear[0], samples.policy);
        settleBand(second, gear[1], samples.policy);
        samples.add(gear[0], gear[1], first, second);
    }

    private static void replayClear(Ledger ledger, CareerInputs.Clear clear, EconomyPlan.Band policy,
                                    int nativeGoldDraw) {
        if (ledger.level != clear.start()) {
            throw new IllegalStateException("Divergent progress ledger");
        }
        double weight = clear.expectedGold() / policy.anchor().sourceGold();
        double essential = EconomyPlan.ESSENTIAL_SHOP_SHARE * policy.shop();
        ledger.earn(clear.goldAt(nativeGoldDraw) * policy.payoutMultiplier(), clear.stones());
        ledger.debit(weight * (essential + policy.repair()));
        ledger.level = clear.end();
    }

    private static int lootCutoff(EconomyPlan.Band policy) {
        // Round up, never weakening the optimizer's minimum natural drop chance.
        return (int) Math.ceil(EnhancementChain.BASIS_POINTS * policy.dropRate());
    }

    private static double expectedLootWait(EconomyPlan.Band policy) {
        double failure = 1.0 - lootCutoff(policy) / (double) EnhancementChain.BASIS_POINTS;
        double expected = 0;
        double survival = 1.0;
        for (int attempt = 0; attempt < policy.lootPity(); attempt++) {
            expected += survival;
            survival *= failure;
        }
        return expected;
    }

    private static void settleBand(Ledger ledger, GearOutcome outcome, EconomyPlan.Band policy) {
        ledger.debit(policy.anchor().gear().salvageGold());
        ledger.stones += policy.anchor().gear().salvageStones();
        ledger.debit(outcome.gold() * policy.feeMultiplier());
        ledger.stones -= outcome.attempts();
        if (ledger.stones < 0 || !ledger.hasLoot) {
            ledger.solvent = false;
        }
        double desiredElective = (1.0 - EconomyPlan.ESSENTIAL_SHOP_SHARE) * policy.shop();
        double payable = Math.min(desiredElective, Math.max(0.0, ledger.balance));
        ledger.debit(payable);
        ledger.electiveGap = desiredElective - payable;
    }

    private static GearOutcome[] pairedGear(BandSamples samples, SplittableRandom random) {
        int[][] accumulated = new int[2][4];
        for (int level = 0; level < samples.chances.length; level++) {
            int[] attempts = simulateLevel(samples.chances[level], random);
            int fee = samples.policy.anchor().chain().fee(level);
            for (int career = 0; career < 2; career++) {
                int actual = attempts[career];
                int proxy = attempts[career + 2];
                accumulated[career][0] += actual;
                accumulated[career][1] += proxy;
                accumulated[career][2] += fee * actual;
                accumulated[career][3] += fee * proxy;
            }
        }
        return new GearOutcome[]{outcome(accumulated[0]), outcome(accumulated[1])};
    }

    private static GearOutcome outcome(int[] metrics) {
        return new GearOutcome(metrics[0], metrics[1], metrics[2], metrics[3]);
    }

    static int[] simulateLevel(int[] basisPointRates, SplittableRandom random) {
        int[] outcome = new int[4];
        for (int index = 0; index < basisPointRates.length; index++) {
            int draw = random.nextInt(EnhancementChain.BASIS_POINTS);
            int rate = basisPointRates[index];
            int mirrored = mirrorBasisPoint(draw);
            succeed(outcome, 0, draw, rate, index + 1);
            succeed(outcome, 1, mirrored, rate, index + 1);
            int proxyRate = approximateRate(rate, index + 1);
            succeed(outcome, 2, draw, proxyRate, index + 1);
            succeed(outcome, 3, mirrored, proxyRate, index + 1);
            if (outcome[0] != 0 && outcome[1] != 0 && outcome[2] != 0 && outcome[3] != 0) {
                return outcome;
            }
        }
        throw new IllegalStateException("Simulator reached an upgrade stage without guaranteed absorption");
    }

    private static int approximateRate(int rate, int attempt) {
        if (attempt >= CONTROL_ATTEMPT_CAP) {
            return EnhancementChain.BASIS_POINTS;
        }
        return Math.min(EnhancementChain.BASIS_POINTS, rate + CONTROL_SUCCESS_BONUS);
    }

    private static void succeed(int[] outcomes, int metric, int uniform, int rate, int attempt) {
        if (outcomes[metric] == 0 && uniform < rate) {
            outcomes[metric] = attempt;
        }
    }

    private static int mirrorBasisPoint(int draw) {
        return EnhancementChain.BASIS_POINTS - 1 - draw;
    }

    private static int[][] chances(EnhancementChain chain) {
        int[][] levels = new int[chain.target()][];
        List<EnhancementChain.State> all = chain.states();
        for (int level = 0; level < levels.length; level++) {
            final int current = level;
            levels[level] = all.stream().filter(state -> state.level() == current)
                .mapToInt(EnhancementChain.State::chance).toArray();
        }
        return levels;
    }

    private static EnhancementChain.Distribution proxyDistribution(EnhancementChain chain, int[][] trials) {
        double[] attempts = {1.0};
        double[] gold = {1.0};
        for (int level = 0; level < chain.target(); level++) {
            double[] law = proxyLevelPmf(trials[level]);
            attempts = EnhancementChain.convolve(attempts, law, 1);
            gold = EnhancementChain.convolve(gold, law, chain.fee(level));
        }
        return new EnhancementChain.Distribution(attempts, gold);
    }

    private static double[] proxyLevelPmf(int[] hazards) {
        double[] pmf = new double[Math.min(hazards.length, CONTROL_ATTEMPT_CAP) + 1];
        double survival = 1;
        for (int attempt = 1; attempt < pmf.length; attempt++) {
            double chance = approximateRate(hazards[attempt - 1], attempt)
                / (double) EnhancementChain.BASIS_POINTS;
            pmf[attempt] = chance * survival;
            survival *= 1.0 - chance;
        }
        return pmf;
    }

    private static Control control(double[] pmf) {
        double mean = 0;
        double second = 0;
        for (int cost = 0; cost < pmf.length; cost++) {
            mean += cost * pmf[cost];
            second += square(cost) * pmf[cost];
        }
        return new Control(mean, second - square(mean));
    }

    private static Metric metric(double reference, double raw, double adjusted, double rawVariance,
                                 double adjustedVariance, double pairVariance) {
        double combinedReduction = rawVariance / Math.max(Double.MIN_NORMAL, adjustedVariance);
        double pairedReduction = rawVariance / Math.max(Double.MIN_NORMAL, pairVariance);
        return new Metric(reference, raw, adjusted, Math.abs(adjusted - reference) / reference,
            Math.sqrt(rawVariance), Math.sqrt(adjustedVariance), combinedReduction, pairedReduction);
    }

    private static double square(double value) {
        return value * value;
    }

    private static Report summarize(List<BandSamples> samples, int careers, long seed,
                                    int complete, int insolvent, int naiveComplete) {
        List<BandMetrics> results = new ArrayList<>();
        double expectedStones = 0;
        double totalInflow = 0;
        double totalSink = 0;
        for (BandSamples sample : samples) {
            EconomyPlan.Anchor anchor = sample.policy.anchor();
            expectedStones += anchor.stones() + anchor.gear().salvageStones() - anchor.moments().attempts();
            BandMetrics result = sample.result(expectedStones);
            results.add(result);
            totalInflow += result.averageInflow();
            totalSink += result.averageSink();
        }
        double net = (totalInflow - totalSink) / totalInflow;
        return new Report(careers, seed, complete, insolvent, naiveComplete, List.copyOf(results),
            totalInflow, totalSink, net, results.getLast().averageStonesRemaining());
    }
}
