package org.jfzr.hardening;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.util.List;
import org.jfzr.balance.equilibrium.CareerMonteCarlo;
import org.jfzr.balance.equilibrium.EconomyWorkbench;

/**
 * L128 离线经济工作台红队回归测试：覆盖 C24 非有限报表门禁、writeRow 写盘防线与 CLI 样本上限。
 */
public final class L128EquilibriumRedTeamTest_PR1457 {
    private static int assertions;

    private L128EquilibriumRedTeamTest_PR1457() {
    }

    public static void main(String[] arguments) {
        testC24NonFiniteReportRejectedByGates();
        testSingleFieldNonFiniteCoverage();
        testWriteRowRejectsNonFiniteCellsWithoutPartialOutput();
        testCareersLimitGuard();
        testHealthyAndThresholdFailurePaths();
        System.out.printf("PASS L128EquilibriumRedTeamTest assertions=%d%n", assertions);
    }

    private static void testC24NonFiniteReportRejectedByGates() {
        for (double nonFinite : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            fails(IllegalArgumentException.class, () -> new CareerMonteCarlo.Metric(
                100.0, 100.0, 100.0, 0.0005, 0.1, 0.04, nonFinite, 2.0),
                "C24: Metric 紧凑构造器必须拒绝非有限 combinedVarianceReduction=" + nonFinite);
        }
        CareerMonteCarlo.Metric healthy = healthyMetric();
        CareerMonteCarlo.BandMetrics c24Band = new CareerMonteCarlo.BandMetrics(
            healthy, healthy, healthy, healthy,
            4.0, 4.0, 6, 1000.0, 970.0, Double.NaN, 100.0, 0.0, 10.0, 10.0,
            List.of(healthyQuantile()));
        CareerMonteCarlo.Report c24Report = new CareerMonteCarlo.Report(
            EconomyWorkbench.REQUIRED_CAREERS, EconomyWorkbench.PRIMARY_SEED,
            EconomyWorkbench.REQUIRED_CAREERS, 0, EconomyWorkbench.REQUIRED_CAREERS,
            List.of(c24Band), Double.POSITIVE_INFINITY, Double.NaN, 0.03, Double.NaN);

        fails(IllegalStateException.class, () -> EconomyWorkbench.validateReportFinite(c24Report),
            "C24: validateReportFinite 必须拒绝含 +Infinity 与 NaN 的报表");
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(c24Report),
            "C24: checkPrimaryRun 必须拒绝含 +Infinity 与 NaN 的报表");
    }

    private static void testSingleFieldNonFiniteCoverage() {
        CareerMonteCarlo.Metric healthy = healthyMetric();
        CareerMonteCarlo.Quantile quantile = healthyQuantile();
        CareerMonteCarlo.BandMetrics healthyBand = healthyBand(healthy, quantile);

        CareerMonteCarlo.Report infInflow = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), Double.POSITIVE_INFINITY, 3880.0, 0.03, 10.0);
        CareerMonteCarlo.Report nanSink = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, Double.NaN, 0.03, 10.0);
        CareerMonteCarlo.Report nanStones = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, 3880.0, 0.03, Double.NaN);
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(infInflow),
            "拒绝顶层 meanInflow=+Infinity");
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(nanSink),
            "拒绝顶层 meanSink=NaN");
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(nanStones),
            "拒绝顶层 averageRemainingStones=NaN");

        CareerMonteCarlo.BandMetrics nanBandNetShare = new CareerMonteCarlo.BandMetrics(
            healthy, healthy, healthy, healthy,
            4.0, 4.0, 6, 1000.0, 970.0, Double.NaN, 100.0, 0.0, 10.0, 10.0,
            List.of(quantile));
        CareerMonteCarlo.Report bandReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(nanBandNetShare), 4000.0, 3880.0, 0.03, 10.0);
        fails(IllegalStateException.class, () -> EconomyWorkbench.validateReportFinite(bandReport),
            "validateReportFinite 拒绝 band.netShare=NaN");
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(bandReport),
            "拒绝 band.netShare=NaN");

        for (double nonFinite : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            fails(IllegalArgumentException.class, () -> new CareerMonteCarlo.Metric(
                100.0, 100.0, 100.0, 0.0005, 0.1, 0.04, 6.0, nonFinite),
                "Metric 紧凑构造器必须拒绝非有限 antitheticReduction=" + nonFinite);
        }

        CareerMonteCarlo.Quantile nanCdf = new CareerMonteCarlo.Quantile(
            "gold", 0.95, 100, 100, 100, Double.NaN, 0.0005);
        CareerMonteCarlo.Report quantileReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand(healthy, nanCdf)), 4000.0, 3880.0, 0.03, 10.0);
        fails(IllegalStateException.class, () -> EconomyWorkbench.validateReportFinite(quantileReport),
            "validateReportFinite 拒绝 Quantile.adjustedCdfAtReference=NaN");
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(quantileReport),
            "拒绝 Quantile.adjustedCdfAtReference=NaN");
    }

    private static void testWriteRowRejectsNonFiniteCellsWithoutPartialOutput() {
        assertWriteRowRejected("SUMMARY", 100_000, Double.NaN);
        assertWriteRowRejected("MC", 0, "attempts_stones", Double.POSITIVE_INFINITY);
        assertWriteRowRejected("MC", 0, "gold", Double.NEGATIVE_INFINITY);
        assertWriteRowRejected("TAIL", 0, Float.NaN);
        assertWriteRowRejected("TAIL", 0, Float.NEGATIVE_INFINITY);
    }

    private static void assertWriteRowRejected(Object... cells) {
        StringWriter buffer = new StringWriter();
        fails(IllegalStateException.class, () -> {
            try (BufferedWriter writer = new BufferedWriter(buffer)) {
                EconomyWorkbench.writeRow(writer, cells);
            } catch (IOException error) {
                throw new AssertionError("writeRow 测试不应抛出 IOException", error);
            }
        }, "writeRow 必须阻断非有限浮点值写入");
        check(buffer.toString().isEmpty(), "writeRow 拒绝非有限行后缓冲必须为空");
    }

    private static void testCareersLimitGuard() {
        check(EconomyWorkbench.validateCareers(4) == 4, "允许最小合法偶数 careers=4");
        check(EconomyWorkbench.validateCareers(EconomyWorkbench.MAX_CAREERS) == EconomyWorkbench.MAX_CAREERS,
            "允许上限 careers=MAX_CAREERS");
        fails(IllegalArgumentException.class,
            () -> EconomyWorkbench.validateCareers(EconomyWorkbench.MAX_CAREERS + 2),
            "拒绝超过 MAX_CAREERS 的样本量");
        fails(IllegalArgumentException.class, () -> EconomyWorkbench.validateCareers(Integer.MAX_VALUE - 1),
            "拒绝超大偶数样本量");
        fails(IllegalArgumentException.class, () -> EconomyWorkbench.validateCareers(2),
            "拒绝小于 4 的样本量");
        fails(IllegalArgumentException.class, () -> EconomyWorkbench.validateCareers(101),
            "拒绝奇数样本量");
    }

    private static void testHealthyAndThresholdFailurePaths() {
        CareerMonteCarlo.BandMetrics healthyBand = healthyBand(healthyMetric(), healthyQuantile());
        CareerMonteCarlo.Report healthyReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, 3880.0, 0.03, 10.0);
        EconomyWorkbench.validateReportFinite(healthyReport);
        EconomyWorkbench.checkPrimaryRun(healthyReport);
        assertions++;

        CareerMonteCarlo.Report highInflation = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, 3200.0, 0.20, 10.0);
        EconomyWorkbench.validateReportFinite(highInflation);
        assertions++;
        fails(ArithmeticException.class, () -> EconomyWorkbench.checkPrimaryRun(highInflation),
            "有限但超过通胀阈值的报表仍应由 checkPrimaryRun 抛出 ArithmeticException");
    }

    private static CareerMonteCarlo.Metric healthyMetric() {
        return new CareerMonteCarlo.Metric(100.0, 100.0, 100.0, 0.0005, 0.1, 0.04, 6.0, 2.0);
    }

    private static CareerMonteCarlo.Quantile healthyQuantile() {
        return new CareerMonteCarlo.Quantile("gold", 0.95, 100, 100, 100, 0.95, 0.0005);
    }

    private static CareerMonteCarlo.BandMetrics healthyBand(CareerMonteCarlo.Metric attempts,
                                                            CareerMonteCarlo.Quantile quantile) {
        CareerMonteCarlo.Metric healthy = healthyMetric();
        return new CareerMonteCarlo.BandMetrics(
            attempts, healthy, healthy, healthy,
            4.0, 4.0, 6, 1000.0, 970.0, 0.03, 100.0, 0.0, 10.0, 10.0,
            List.of(quantile));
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
