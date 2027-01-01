package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.equilibrium.CareerInputs;
import org.jfzr.balance.equilibrium.CareerMonteCarlo;
import org.jfzr.balance.equilibrium.EconomyPlan;
import org.jfzr.balance.equilibrium.EnhancementChain;

/**
 * L128 红队压测与端到端回归测试：覆盖 CareerEstimators 零样本/单样本/NaN 注入/零参考值/零方差溢出、
 * CareerMonteCarlo.Metric 有限性门禁、MAX_CAREERS 样本上限、正流入分母守卫以及合法 target=1 职业生涯。
 */
public final class L128EquilibriumRedTeamTest_PR1461 {
    private static int assertions;

    private L128EquilibriumRedTeamTest_PR1461() {
    }

    public static void main(String[] arguments) throws Exception {
        testC14RunningZeroAndSingleSample();
        testC15CrossMomentZeroAndSingleSample();
        testC16HistogramZeroObservationsAndBounds();
        testC17NonFiniteInputRejection();
        testC18MetricZeroReferenceAndZeroVariance();
        testMetricRecordAndPassesGate();
        testCareerCapAndInputGuards();
        testZeroInflowDenominatorGuard();
        testTargetOneEndToEndCareerAllFinite();
        testStochasticCareerRegression();
        System.out.printf("PASS L128EquilibriumRedTeamTest assertions=%d%n", assertions);
    }

    private static void testC14RunningZeroAndSingleSample() throws Exception {
        Class<?> runningClass = Class.forName("org.jfzr.balance.equilibrium.CareerEstimators$Running");
        Constructor<?> ctor = runningClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Method add = runningClass.getDeclaredMethod("add", double.class);
        Method varianceOfMean = runningClass.getDeclaredMethod("varianceOfMean");
        add.setAccessible(true);
        varianceOfMean.setAccessible(true);

        Object empty = ctor.newInstance();
        failsReflective(IllegalStateException.class, () -> varianceOfMean.invoke(empty),
            "C14: Running.varianceOfMean 在 0 样本时必须抛出 IllegalStateException");

        add.invoke(empty, 10.0);
        failsReflective(IllegalStateException.class, () -> varianceOfMean.invoke(empty),
            "C14: Running.varianceOfMean 在单样本时必须抛出 IllegalStateException");

        add.invoke(empty, 14.0);
        double varMean = (double) varianceOfMean.invoke(empty);
        check(Double.isFinite(varMean) && Math.abs(varMean - 4.0) < 1e-12,
            "C14: Running.varianceOfMean 双样本应返回准确有限值 4.0，实际: " + varMean);
    }

    private static void testC15CrossMomentZeroAndSingleSample() throws Exception {
        Class<?> crossClass = Class.forName("org.jfzr.balance.equilibrium.CareerEstimators$CrossMoment");
        Constructor<?> ctor = crossClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Method add = crossClass.getDeclaredMethod("add", double.class, double.class);
        Method influenceVariance = crossClass.getDeclaredMethod("influenceVariance", double.class);
        add.setAccessible(true);
        influenceVariance.setAccessible(true);

        Object empty = ctor.newInstance();
        failsReflective(IllegalStateException.class, () -> influenceVariance.invoke(empty, 0.0),
            "C15: CrossMoment.influenceVariance 在 0 样本时必须抛出 IllegalStateException");

        add.invoke(empty, 2.0, 4.0);
        failsReflective(IllegalStateException.class, () -> influenceVariance.invoke(empty, 2.0),
            "C15: CrossMoment.influenceVariance 在单样本时必须抛出 IllegalStateException");

        add.invoke(empty, 4.0, 16.0);
        failsReflective(IllegalArgumentException.class, () -> influenceVariance.invoke(empty, Double.NaN),
            "C15: CrossMoment.influenceVariance 必须拒绝 NaN center");
        double influence = (double) influenceVariance.invoke(empty, 3.0);
        check(Double.isFinite(influence) && influence >= 0.0,
            "C15: CrossMoment.influenceVariance 双样本必须返回有限非负值，实际: " + influence);
    }

    private static void testC16HistogramZeroObservationsAndBounds() throws Exception {
        Class<?> histClass = Class.forName("org.jfzr.balance.equilibrium.CareerEstimators$HistogramControl");
        Constructor<?> ctor = histClass.getDeclaredConstructor(String.class, double[].class, double[].class);
        ctor.setAccessible(true);
        Method add = histClass.getDeclaredMethod("add", int.class, int.class);
        Method addIndependent = histClass.getDeclaredMethod("addIndependent", int.class);
        Method cumulative = histClass.getDeclaredMethod("cumulative", boolean.class);
        Method quantiles = histClass.getDeclaredMethod("quantiles");
        add.setAccessible(true);
        addIndependent.setAccessible(true);
        cumulative.setAccessible(true);
        quantiles.setAccessible(true);

        double[] pmf = {0.0, 1.0};
        Object histogram = ctor.newInstance("attempts", pmf, pmf);
        failsReflective(IllegalStateException.class, () -> cumulative.invoke(histogram, true),
            "C16: HistogramControl.cumulative(true) 在 0 配对观测时必须抛出 IllegalStateException");
        failsReflective(IllegalStateException.class, () -> cumulative.invoke(histogram, false),
            "C16: HistogramControl.cumulative(false) 在 0 独立观测时必须抛出 IllegalStateException");
        failsReflective(IllegalStateException.class, () -> quantiles.invoke(histogram),
            "C16: HistogramControl.quantiles() 在 0 观测时必须抛出 IllegalStateException");

        failsReflective(IllegalArgumentException.class, () -> add.invoke(histogram, -1, 1),
            "C16: HistogramControl.add 必须拒绝负数索引");
        failsReflective(IllegalArgumentException.class, () -> add.invoke(histogram, 1, 2),
            "C16: HistogramControl.add 必须拒绝越界索引");
        failsReflective(IllegalArgumentException.class, () -> addIndependent.invoke(histogram, 2),
            "C16: HistogramControl.addIndependent 必须拒绝越界索引");
        failsReflective(IllegalArgumentException.class,
            () -> ctor.newInstance("bad", new double[]{Double.NaN, 1.0}, pmf),
            "C16: HistogramControl 构造器必须拒绝含 NaN 的参考分布");

        add.invoke(histogram, 1, 1);
        addIndependent.invoke(histogram, 1);
        double[] correctedCdf = (double[]) cumulative.invoke(histogram, true);
        double[] naiveCdf = (double[]) cumulative.invoke(histogram, false);
        check(Double.isFinite(correctedCdf[1]) && Math.abs(correctedCdf[1] - 1.0) < 1e-12,
            "C16: 有效观测后 corrected CDF 必须有限收敛为 1.0");
        check(Double.isFinite(naiveCdf[1]) && Math.abs(naiveCdf[1] - 1.0) < 1e-12,
            "C16: 有效观测后 empirical CDF 必须有限收敛为 1.0");
    }

    private static void testC17NonFiniteInputRejection() throws Exception {
        Class<?> runningClass = Class.forName("org.jfzr.balance.equilibrium.CareerEstimators$Running");
        Constructor<?> runningCtor = runningClass.getDeclaredConstructor();
        runningCtor.setAccessible(true);
        Method runningAdd = runningClass.getDeclaredMethod("add", double.class);
        Method runningMean = runningClass.getDeclaredMethod("mean");
        runningAdd.setAccessible(true);
        runningMean.setAccessible(true);

        Object running = runningCtor.newInstance();
        runningAdd.invoke(running, 5.0);
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            failsReflective(IllegalArgumentException.class, () -> runningAdd.invoke(running, bad),
                "C17: Running.add 必须拒绝非有限值 " + bad);
        }
        check(Math.abs((double) runningMean.invoke(running) - 5.0) < 1e-12,
            "C17: 非有限输入被拒绝后，Running 既有均值不得被毒化");

        Class<?> crossClass = Class.forName("org.jfzr.balance.equilibrium.CareerEstimators$CrossMoment");
        Constructor<?> crossCtor = crossClass.getDeclaredConstructor();
        crossCtor.setAccessible(true);
        Method crossAdd = crossClass.getDeclaredMethod("add", double.class, double.class);
        crossAdd.setAccessible(true);

        Object cross = crossCtor.newInstance();
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            failsReflective(IllegalArgumentException.class, () -> crossAdd.invoke(cross, bad, 1.0),
                "C17: CrossMoment.add 必须拒绝非有限 x=" + bad);
            failsReflective(IllegalArgumentException.class, () -> crossAdd.invoke(cross, 1.0, bad),
                "C17: CrossMoment.add 必须拒绝非有限 y=" + bad);
        }
    }

    private static void testC18MetricZeroReferenceAndZeroVariance() throws Exception {
        Class<?> estimatorsClass = Class.forName("org.jfzr.balance.equilibrium.CareerEstimators");
        Method metricMethod = estimatorsClass.getDeclaredMethod(
            "metric", double.class, double.class, double.class, double.class, double.class, double.class);
        metricMethod.setAccessible(true);

        // 零参考值且估计值为 0（合法确定性退化）
        CareerMonteCarlo.Metric deterministicZero = (CareerMonteCarlo.Metric) metricMethod.invoke(
            null, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertMetricFinite(deterministicZero, "C18 零参考零方差");
        check(deterministicZero.relativeError() == 0.0,
            "C18: reference=0 且 adjusted=0 时 relativeError 必须为 0.0");
        check(deterministicZero.combinedVarianceReduction() == 1.0,
            "C18: rawVariance=0 且 adjustedVariance=0 时 combinedVarianceReduction 必须为 1.0");
        check(deterministicZero.antitheticReduction() == 1.0,
            "C18: rawVariance=0 且 pairVariance=0 时 antitheticReduction 必须为 1.0");

        // 零参考值且估计值偏离零：必须有限且不通过门禁
        CareerMonteCarlo.Metric zeroRefDiverged = (CareerMonteCarlo.Metric) metricMethod.invoke(
            null, 0.0, 1.0, 1.0, 4.0, 1.0, 2.0);
        assertMetricFinite(zeroRefDiverged, "C18 零参考偏离值");
        check(zeroRefDiverged.relativeError() > 0.0015 && !zeroRefDiverged.passes(),
            "C18: reference=0 且 adjusted=1.0 时必须产出有限大误差且 passes()=false");

        // adjustedVariance=0 且 rawVariance=25：严禁除以 Double.MIN_NORMAL 溢出为 +Infinity
        CareerMonteCarlo.Metric zeroAdjustedVar = (CareerMonteCarlo.Metric) metricMethod.invoke(
            null, 100.0, 100.0, 100.0, 25.0, 0.0, 0.0);
        assertMetricFinite(zeroAdjustedVar, "C18 adjustedVariance=0 封顶");
        check(zeroAdjustedVar.combinedVarianceReduction() > 0.0
                && Double.isFinite(zeroAdjustedVar.combinedVarianceReduction()),
            "C18: rawVariance=25, adjustedVariance=0 时 combinedVarianceReduction 必须为有限封顶值");

        // 负数方差与非有限输入拒绝
        failsReflective(IllegalArgumentException.class,
            () -> metricMethod.invoke(null, Double.NaN, 1.0, 1.0, 1.0, 1.0, 1.0),
            "C18: metric 必须拒绝 NaN reference");
        failsReflective(IllegalArgumentException.class,
            () -> metricMethod.invoke(null, 10.0, 10.0, 10.0, -1.0, 1.0, 1.0),
            "C18: metric 必须拒绝负数方差");
    }

    private static void testMetricRecordAndPassesGate() {
        CareerMonteCarlo.Metric healthy = new CareerMonteCarlo.Metric(
            100.0, 100.0, 100.0, 0.0005, 0.2, 0.05, 16.0, 4.0);
        check(healthy.passes(), "良态 Metric 必须通过 passes()");

        CareerMonteCarlo.Metric lowReduction = new CareerMonteCarlo.Metric(
            100.0, 100.0, 100.0, 0.0005, 0.2, 0.15, 2.0, 1.5);
        check(!lowReduction.passes(), "方差缩减比低于 4.0 时 passes() 必须返回 false");

        CareerMonteCarlo.Metric negativeError = new CareerMonteCarlo.Metric(
            100.0, 100.0, 100.0, -0.0001, 0.2, 0.05, 16.0, 4.0);
        check(!negativeError.passes(), "负 relativeError 时 passes() 必须返回 false");

        double[] nonFiniteValues = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
        for (int field = 0; field < 8; field++) {
            for (double bad : nonFiniteValues) {
                double[] args = {100.0, 100.0, 100.0, 0.0005, 0.2, 0.05, 16.0, 4.0};
                args[field] = bad;
                int index = field;
                fails(IllegalArgumentException.class,
                    () -> new CareerMonteCarlo.Metric(
                        args[0], args[1], args[2], args[3], args[4], args[5], args[6], args[7]),
                    "Metric 紧凑构造器必须拒绝第 " + index + " 个字段为 " + bad);
            }
        }
    }

    private static void testCareerCapAndInputGuards() {
        CareerInputs inputs = buildValidCareerInputs(1);
        fails(IllegalArgumentException.class,
            () -> EconomyPlan.solve(inputs, 8, 100),
            "EconomyPlan.solve 必须拒绝越界 configuredOwnBias=100");
        EconomyPlan.Plan plan = EconomyPlan.solve(inputs, 8, 80);

        fails(IllegalArgumentException.class,
            () -> CareerMonteCarlo.run(inputs, plan, CareerMonteCarlo.MAX_CAREERS + 2, 1L),
            "CareerMonteCarlo.run 必须拒绝超过 MAX_CAREERS 的样本量");
        fails(IllegalArgumentException.class,
            () -> CareerMonteCarlo.run(inputs, plan, Integer.MAX_VALUE - 1, 1L),
            "CareerMonteCarlo.run 必须拒绝超大样本量防止 OOM/CPU 耗尽");
        fails(IllegalArgumentException.class,
            () -> CareerMonteCarlo.run(inputs, plan, 2, 1L),
            "CareerMonteCarlo.run 必须拒绝小于 4 的样本量");
        fails(IllegalArgumentException.class,
            () -> CareerMonteCarlo.run(inputs, plan, 5, 1L),
            "CareerMonteCarlo.run 必须拒绝奇数样本量");
        fails(IllegalArgumentException.class,
            () -> CareerMonteCarlo.run(null, plan, 4, 1L),
            "CareerMonteCarlo.run 必须拒绝 null inputs");
        fails(IllegalArgumentException.class,
            () -> CareerMonteCarlo.run(inputs, null, 4, 1L),
            "CareerMonteCarlo.run 必须拒绝 null plan");
    }

    private static void testZeroInflowDenominatorGuard() throws Exception {
        CareerInputs inputs = buildValidCareerInputs(1);
        EconomyPlan.Plan validPlan = EconomyPlan.solve(inputs, 8, 80);
        EconomyPlan.Band first = validPlan.bands().get(0);
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(
                first.anchor(), 0.0, first.shop(), first.enhance(), first.repair(), first.dropRate(), first.lootPity()),
            "EconomyPlan.Band 紧凑构造器必须拒绝 0 inflow");

        Class<?> samplesClass = Class.forName("org.jfzr.balance.equilibrium.CareerMonteCarlo$BandSamples");
        Constructor<?> samplesCtor = samplesClass.getDeclaredConstructor(EconomyPlan.Band.class);
        samplesCtor.setAccessible(true);
        Object samples = samplesCtor.newInstance(first);

        Class<?> outcomeClass = Class.forName("org.jfzr.balance.equilibrium.CareerMonteCarlo$GearOutcome");
        Constructor<?> outcomeCtor = outcomeClass.getDeclaredConstructor(int.class, int.class, int.class, int.class);
        outcomeCtor.setAccessible(true);
        Object outcome = outcomeCtor.newInstance(1, 1, 1, 1);

        Class<?> ledgerClass = Class.forName("org.jfzr.balance.equilibrium.CareerMonteCarlo$Ledger");
        Constructor<?> ledgerCtor = ledgerClass.getDeclaredConstructor();
        ledgerCtor.setAccessible(true);
        Object zeroLedger = ledgerCtor.newInstance();

        Method addMethod = samplesClass.getDeclaredMethod("add", outcomeClass, outcomeClass, ledgerClass, ledgerClass);
        addMethod.setAccessible(true);
        addMethod.invoke(samples, outcome, outcome, zeroLedger, zeroLedger);

        Method resultMethod = samplesClass.getDeclaredMethod("result", double.class);
        resultMethod.setAccessible(true);
        failsReflective(IllegalStateException.class,
            () -> resultMethod.invoke(samples, 0.0),
            "BandSamples.result 遇到 0 流入分母时必须抛出 IllegalStateException 防止 NaN/Infinity");
    }

    private static void testTargetOneEndToEndCareerAllFinite() {
        CareerInputs inputs = buildValidCareerInputs(1);
        EconomyPlan.Plan plan = EconomyPlan.solve(inputs, 8, 80);
        CareerMonteCarlo.Report report = CareerMonteCarlo.run(inputs, plan, 200, 0x590CCD7L);

        check(report.bands().size() == CareerInputs.BRACKETS, "端到端报告必须包含全部 4 个等级段");
        check(report.completed() == 200 && report.insolvencies() == 0,
            "合法 target=1 生涯应全部完赛且零破产");
        assertReportAllFinite(report, "合法 target=1 端到端生涯");

        for (int bandIndex = 0; bandIndex < CareerInputs.BRACKETS; bandIndex++) {
            EconomyPlan.Band bandPolicy = plan.bands().get(bandIndex);
            EnhancementChain.Moments moments = bandPolicy.anchor().moments();
            check(moments.attemptVariance() == 0.0 && moments.goldVariance() == 0.0,
                "target=1 段位 " + bandIndex + " 理论方差应为 0.0");

            CareerMonteCarlo.BandMetrics metrics = report.bands().get(bandIndex);
            check(metrics.attemptVariance().relativeError() == 0.0,
                "target=1 段位 " + bandIndex + " attemptVariance.relativeError 必须收敛为 0.0");
            check(metrics.goldVariance().relativeError() == 0.0,
                "target=1 段位 " + bandIndex + " goldVariance.relativeError 必须收敛为 0.0");
            check(metrics.attemptVariance().combinedVarianceReduction() == 1.0,
                "target=1 段位 " + bandIndex + " attemptVariance 缩减比应为 1.0");
            check(metrics.goldVariance().combinedVarianceReduction() == 1.0,
                "target=1 段位 " + bandIndex + " goldVariance 缩减比应为 1.0");
        }
    }

    private static void testStochasticCareerRegression() {
        CareerInputs inputs = buildValidCareerInputs(10);
        EconomyPlan.Plan plan = EconomyPlan.solve(inputs, 8, 80);
        CareerMonteCarlo.Report report = CareerMonteCarlo.run(inputs, plan, 2_000, 0x590CCD7L);

        check(report.completed() == 2_000 && report.insolvencies() == 0,
            "正常 target=10 随机生涯应全部完赛且零破产");
        assertReportAllFinite(report, "正常 target=10 随机生涯");
        for (int bandIndex = 0; bandIndex < CareerInputs.BRACKETS; bandIndex++) {
            CareerMonteCarlo.BandMetrics metrics = report.bands().get(bandIndex);
            check(metrics.attempts().combinedVarianceReduction() > 1.0,
                "正常随机段位 " + bandIndex + " 控制变量与对偶变量应维持有效方差缩减");
        }
    }

    private static CareerInputs buildValidCareerInputs(int target) {
        int[] milestones = {15, 35, 55, 70};
        List<CareerInputs.Clear> route = new ArrayList<>();
        int level = 1;
        for (int band = 0; band < CareerInputs.BRACKETS; band++) {
            int endLevel = milestones[band];
            int clearsInBand = 10;
            for (int step = 0; step < clearsInBand; step++) {
                int nextLevel = step == clearsInBand - 1 ? endLevel : Math.min(endLevel, level + 1);
                long xp = nextLevel > level ? 1000L : 0L;
                int baseGold = 4_000 * (band + 1);
                route.add(new CareerInputs.Clear(
                    level, nextLevel, "TEST_B" + band + "_S" + step, Math.max(1, level),
                    xp, baseGold, baseGold + 200, 1.0, 1, baseGold, 25, 1_200));
                level = nextLevel;
            }
        }
        List<CareerInputs.Gear> gear = List.of(
            new CareerInputs.Gear(15, target, "RARE", "TEST_W15", 1, 200, 50, 5),
            new CareerInputs.Gear(35, target, "RARE", "TEST_W35", 1, 400, 80, 5),
            new CareerInputs.Gear(55, target, "RARE", "TEST_W55", 1, 600, 120, 5),
            new CareerInputs.Gear(70, target, "RARE", "TEST_W70", 1, 800, 150, 5)
        );
        return new CareerInputs(route, gear);
    }

    private static void assertReportAllFinite(CareerMonteCarlo.Report report, String context) {
        check(Double.isFinite(report.meanInflow()), context + ": meanInflow 必须有限");
        check(Double.isFinite(report.meanSink()), context + ": meanSink 必须有限");
        check(Double.isFinite(report.netShare()), context + ": netShare 必须有限");
        check(Double.isFinite(report.averageRemainingStones()), context + ": averageRemainingStones 必须有限");
        for (int index = 0; index < report.bands().size(); index++) {
            CareerMonteCarlo.BandMetrics band = report.bands().get(index);
            String label = context + " band=" + index;
            assertMetricFinite(band.attempts(), label + " attempts");
            assertMetricFinite(band.gold(), label + " gold");
            assertMetricFinite(band.attemptVariance(), label + " attemptVariance");
            assertMetricFinite(band.goldVariance(), label + " goldVariance");
            check(Double.isFinite(band.averageLootWait()), label + ": averageLootWait 必须有限");
            check(Double.isFinite(band.meanLootWait()), label + ": meanLootWait 必须有限");
            check(Double.isFinite(band.averageInflow()), label + ": averageInflow 必须有限");
            check(Double.isFinite(band.averageSink()), label + ": averageSink 必须有限");
            check(Double.isFinite(band.netShare()), label + ": netShare 必须有限");
            check(Double.isFinite(band.lastBalanceMean()), label + ": lastBalanceMean 必须有限");
            check(Double.isFinite(band.averageElectiveShopShortfall()), label + ": electiveShortfall 必须有限");
            check(Double.isFinite(band.averageStonesRemaining()), label + ": averageStonesRemaining 必须有限");
            check(Double.isFinite(band.meanStonesRemaining()), label + ": meanStonesRemaining 必须有限");
            for (CareerMonteCarlo.Quantile quantile : band.quantiles()) {
                check(Double.isFinite(quantile.probability()), label + ": quantile probability 必须有限");
                check(Double.isFinite(quantile.adjustedCdfAtReference()), label + ": quantile cdf 必须有限");
                check(Double.isFinite(quantile.relativeQuantileError()), label + ": quantile error 必须有限");
            }
        }
    }

    private static void assertMetricFinite(CareerMonteCarlo.Metric metric, String label) {
        check(Double.isFinite(metric.reference()), label + ": reference 必须有限");
        check(Double.isFinite(metric.raw()), label + ": raw 必须有限");
        check(Double.isFinite(metric.adjusted()), label + ": adjusted 必须有限");
        check(Double.isFinite(metric.relativeError()), label + ": relativeError 必须有限");
        check(Double.isFinite(metric.rawStdError()), label + ": rawStdError 必须有限");
        check(Double.isFinite(metric.adjustedStdError()), label + ": adjustedStdError 必须有限");
        check(Double.isFinite(metric.combinedVarianceReduction()), label + ": combinedVarianceReduction 必须有限");
        check(Double.isFinite(metric.antitheticReduction()), label + ": antitheticReduction 必须有限");
    }

    @FunctionalInterface
    private interface ReflectiveAction {
        void run() throws Exception;
    }

    private static void failsReflective(Class<? extends Throwable> kind, ReflectiveAction action, String message) {
        try {
            action.run();
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            check(kind.isInstance(cause), message + "，实际异常: " + cause);
            return;
        } catch (Throwable failure) {
            check(kind.isInstance(failure), message + "，实际异常: " + failure);
            return;
        }
        throw new AssertionError(message + "（未抛出 " + kind.getSimpleName() + "）");
    }

    private static void fails(Class<? extends RuntimeException> kind, Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            check(kind.isInstance(failure), message + "，实际异常: " + failure);
            return;
        }
        throw new AssertionError(message + "（未抛出 " + kind.getSimpleName() + "）");
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
