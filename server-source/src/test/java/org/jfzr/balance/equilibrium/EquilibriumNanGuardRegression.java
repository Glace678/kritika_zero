package org.jfzr.balance.equilibrium;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.util.List;

/**
 * 离线经济均衡求解器与验收门禁的 NaN / Infinity fail-closed 定向回归测试。
 */
public final class EquilibriumNanGuardRegression {
    private static int assertions;

    private EquilibriumNanGuardRegression() {
    }

    public static void main(String[] arguments) {
        testDenseLuNonFiniteGuards();
        testRevisedSimplexIllConditionedRejection();
        testEconomyPlanBandAndDecodeGates();
        testEconomyPlanCertificateAndTailGates();
        testEconomyWorkbenchFailClosedGates();
        System.out.printf("PASS EquilibriumNanGuardRegression assertions=%d%n", assertions);
    }

    private static void testDenseLuNonFiniteGuards() {
        DenseLu identity = new DenseLu(new double[][]{{1.0}});
        fails(IllegalArgumentException.class, () -> identity.solve(new double[]{Double.NaN}),
            "DenseLu.solve 必须拒绝 NaN RHS");
        fails(IllegalArgumentException.class, () -> identity.solve(new double[]{Double.POSITIVE_INFINITY}),
            "DenseLu.solve 必须拒绝 +Infinity RHS");
        fails(IllegalArgumentException.class, () -> identity.solve(new double[]{Double.NEGATIVE_INFINITY}),
            "DenseLu.solve 必须拒绝 -Infinity RHS");

        DenseLu tinyPivot = new DenseLu(new double[][]{{1e-10}});
        fails(ArithmeticException.class, () -> tinyPivot.solve(new double[]{1e308}),
            "DenseLu.solve 回代溢出为 Infinity 时必须抛出 ArithmeticException");

        double[][] overflowElimination = {{1e308, 1e308}, {-1e308, 1e308}};
        fails(ArithmeticException.class, () -> new DenseLu(overflowElimination),
            "DenseLu 消元阶段溢出为 Infinity 时必须抛出 ArithmeticException");
    }

    private static void testRevisedSimplexIllConditionedRejection() {
        double[][] matrix = {{1e-10, 0.0}, {0.0, 1.0}};
        double[] rhs = {1.0, 1.0};
        double[] objective = {1e308, 100.0};
        fails(ArithmeticException.class, () -> RevisedSimplex.maximize(matrix, rhs, objective),
            "RevisedSimplex 遇到极端尺度溢出 LP 必须抛出 ArithmeticException 而非返回伪 OPTIMAL");

        RevisedSimplex.Solution wellConditioned = RevisedSimplex.maximize(
            new double[][]{{1.0, 0.0}, {0.0, 1.0}},
            new double[]{1.0, 1.0},
            new double[]{2.0, 3.0});
        check(wellConditioned.status() == RevisedSimplex.Status.OPTIMAL, "良态 LP 应返回 OPTIMAL");
        check(Double.isFinite(wellConditioned.kkt()) && wellConditioned.kkt() < 1e-10,
            "良态 LP 证书必须有限且满足 KKT 阈值");
    }

    private static void testEconomyPlanBandAndDecodeGates() {
        EconomyPlan.Anchor anchor = sampleAnchor();
        EconomyPlan.Band healthyBand = new EconomyPlan.Band(anchor, 1000.0, 300.0, 500.0, 160.0, 0.20, 6);
        EconomyPlan.checkBand(healthyBand);

        EconomyPlan.Band nanInflow = new EconomyPlan.Band(anchor, Double.NaN, 300.0, 500.0, 160.0, 0.20, 6);
        EconomyPlan.Band zeroInflow = new EconomyPlan.Band(anchor, 0.0, 300.0, 500.0, 160.0, 0.20, 6);
        EconomyPlan.Band nanDrop = new EconomyPlan.Band(anchor, 1000.0, 300.0, 500.0, 160.0, Double.NaN, 6);
        EconomyPlan.Band nanShop = new EconomyPlan.Band(anchor, 1000.0, Double.NaN, 500.0, 160.0, 0.20, 6);
        EconomyPlan.Band infEnhance = new EconomyPlan.Band(
            anchor, 1000.0, 300.0, Double.POSITIVE_INFINITY, 160.0, 0.20, 6);
        fails(ArithmeticException.class, () -> EconomyPlan.checkBand(nanInflow), "checkBand 拒绝 NaN inflow");
        fails(ArithmeticException.class, () -> EconomyPlan.checkBand(zeroInflow), "checkBand 拒绝 0 inflow");
        fails(ArithmeticException.class, () -> EconomyPlan.checkBand(nanDrop), "checkBand 拒绝 NaN dropRate");
        fails(ArithmeticException.class, () -> EconomyPlan.checkBand(nanShop), "checkBand 拒绝 NaN shop");
        fails(ArithmeticException.class, () -> EconomyPlan.checkBand(infEnhance), "checkBand 拒绝 Infinity enhance");

        EconomyPlan.Band decoded = EconomyPlan.decode(anchor, validDecisionVector());
        EconomyPlan.checkBand(decoded);

        double[] nanPityValues = validDecisionVector();
        nanPityValues[5] = Double.NaN;
        fails(ArithmeticException.class, () -> EconomyPlan.decode(anchor, nanPityValues),
            "decode 拒绝 NaN lootPity");

        double[] infPityValues = validDecisionVector();
        infPityValues[5] = Double.POSITIVE_INFINITY;
        fails(ArithmeticException.class, () -> EconomyPlan.decode(anchor, infPityValues),
            "decode 拒绝 Infinity lootPity");

        double[] nanInflowValues = validDecisionVector();
        nanInflowValues[0] = Double.NaN;
        fails(ArithmeticException.class, () -> EconomyPlan.decode(anchor, nanInflowValues),
            "decode 拒绝 NaN inflow");

        double[] infDropValues = validDecisionVector();
        infDropValues[4] = Double.POSITIVE_INFINITY;
        fails(ArithmeticException.class, () -> EconomyPlan.decode(anchor, infDropValues),
            "decode 拒绝 Infinity dropRate");
    }

    private static void testEconomyPlanCertificateAndTailGates() {
        EconomyPlan.Anchor anchor = sampleAnchor();
        check(!EconomyPlan.requiresTailCut(0.03), "良态尾部净流入占比应通过门禁");

        RevisedSimplex.Solution nanKktSolution = new RevisedSimplex.Solution(
            RevisedSimplex.Status.OPTIMAL, new double[]{1.0}, new double[]{1.0}, 1.0,
            Double.NaN, 0.0, 0.0, 0.0, 0, 1);
        RevisedSimplex.Solution infKktSolution = new RevisedSimplex.Solution(
            RevisedSimplex.Status.OPTIMAL, new double[]{1.0}, new double[]{1.0}, 1.0,
            0.0, Double.POSITIVE_INFINITY, 0.0, 0.0, 0, 1);
        fails(ArithmeticException.class, () -> EconomyPlan.verifyCertifiedSolution(nanKktSolution),
            "certifiedSolution 拒绝 kkt=NaN 的伪 OPTIMAL");
        fails(ArithmeticException.class, () -> EconomyPlan.verifyCertifiedSolution(infKktSolution),
            "certifiedSolution 拒绝 kkt=Infinity 的伪 OPTIMAL");

        EconomyPlan.Band nanInflow = new EconomyPlan.Band(anchor, Double.NaN, 300.0, 500.0, 160.0, 0.20, 6);
        double propagatedTail = EconomyPlan.upperExpectedNetShare(nanInflow, new double[]{1.0});
        fails(ArithmeticException.class, () -> EconomyPlan.requiresTailCut(propagatedTail),
            "optimizeWithTailCuts 尾部检查拒绝传播的 NaN");
        fails(ArithmeticException.class, () -> EconomyPlan.requiresTailCut(Double.POSITIVE_INFINITY),
            "optimizeWithTailCuts 尾部检查拒绝 Infinity");
    }

    private static void testEconomyWorkbenchFailClosedGates() {
        CareerMonteCarlo.Metric passingMetric = new CareerMonteCarlo.Metric(
            100.0, 100.0, 100.0, 0.0005, 0.1, 0.04, 6.0, 2.0);
        CareerMonteCarlo.Quantile passingQuantile = new CareerMonteCarlo.Quantile(
            "gold", 0.95, 100, 100, 100, 0.95, 0.0005);
        CareerMonteCarlo.BandMetrics healthyBand = new CareerMonteCarlo.BandMetrics(
            passingMetric, passingMetric, passingMetric, passingMetric,
            4.0, 4.0, 6, 1000.0, 970.0, 0.03, 100.0, 0.0, 10.0, 10.0,
            List.of(passingQuantile));
        CareerMonteCarlo.Report healthyReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, 3880.0, 0.03, 10.0);
        EconomyWorkbench.checkPrimaryRun(healthyReport);
        assertions++;

        CareerMonteCarlo.Report nanNetShare = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, 3880.0, Double.NaN, 10.0);
        CareerMonteCarlo.Report infNetShare = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, 3880.0, Double.POSITIVE_INFINITY, 10.0);
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(nanNetShare),
            "checkPrimaryRun 拒绝 netShare=NaN");
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(infNetShare),
            "checkPrimaryRun 拒绝 netShare=Infinity");

        CareerMonteCarlo.Quantile nanQuantile = new CareerMonteCarlo.Quantile(
            "gold", 0.95, 100, 100, 100, 0.95, Double.NaN);
        CareerMonteCarlo.BandMetrics nanQuantileBand = new CareerMonteCarlo.BandMetrics(
            passingMetric, passingMetric, passingMetric, passingMetric,
            4.0, 4.0, 6, 1000.0, 970.0, 0.03, 100.0, 0.0, 10.0, 10.0,
            List.of(nanQuantile));
        CareerMonteCarlo.Report nanQuantileReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(nanQuantileBand), 4000.0, 3880.0, 0.03, 10.0);
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(nanQuantileReport),
            "checkPrimaryRun 拒绝 relativeQuantileError=NaN");

        CareerMonteCarlo.Quantile infQuantile = new CareerMonteCarlo.Quantile(
            "gold", 0.95, 100, 100, 100, 0.95, Double.POSITIVE_INFINITY);
        CareerMonteCarlo.BandMetrics infQuantileBand = new CareerMonteCarlo.BandMetrics(
            passingMetric, passingMetric, passingMetric, passingMetric,
            4.0, 4.0, 6, 1000.0, 970.0, 0.03, 100.0, 0.0, 10.0, 10.0,
            List.of(infQuantile));
        CareerMonteCarlo.Report infQuantileReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(infQuantileBand), 4000.0, 3880.0, 0.03, 10.0);
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(infQuantileReport),
            "checkPrimaryRun 拒绝 relativeQuantileError=Infinity");

        testC24CombinedNonFiniteAndWriteRowGuards(passingMetric, passingQuantile, healthyBand);
    }

    private static void testC24CombinedNonFiniteAndWriteRowGuards(CareerMonteCarlo.Metric passingMetric,
                                                                  CareerMonteCarlo.Quantile passingQuantile,
                                                                  CareerMonteCarlo.BandMetrics healthyBand) {
        CareerMonteCarlo.Metric infReductionMetric = new CareerMonteCarlo.Metric(
            100.0, 100.0, 100.0, 0.0005, 0.1, 0.04, Double.POSITIVE_INFINITY, 2.0);
        CareerMonteCarlo.BandMetrics c24Band = new CareerMonteCarlo.BandMetrics(
            infReductionMetric, passingMetric, passingMetric, passingMetric,
            4.0, 4.0, 6, 1000.0, 970.0, Double.NaN, 100.0, 0.0, 10.0, 10.0,
            List.of(passingQuantile));
        CareerMonteCarlo.Report c24Report = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(c24Band), Double.POSITIVE_INFINITY, Double.NaN, 0.03, Double.NaN);
        fails(IllegalStateException.class, () -> EconomyWorkbench.validateReportFinite(c24Report),
            "C24: validateReportFinite 拒绝含 +Infinity 方差缩减比与 NaN 统计字段的 Report");
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(c24Report),
            "C24: checkPrimaryRun 拒绝含 +Infinity 方差缩减比与 NaN 统计字段的 Report");

        CareerMonteCarlo.BandMetrics infReductionOnlyBand = new CareerMonteCarlo.BandMetrics(
            infReductionMetric, passingMetric, passingMetric, passingMetric,
            4.0, 4.0, 6, 1000.0, 970.0, 0.03, 100.0, 0.0, 10.0, 10.0,
            List.of(passingQuantile));
        CareerMonteCarlo.Report infReductionOnlyReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(infReductionOnlyBand), 4000.0, 3880.0, 0.03, 10.0);
        fails(IllegalStateException.class, () -> EconomyWorkbench.checkPrimaryRun(infReductionOnlyReport),
            "checkPrimaryRun 拒绝 combinedVarianceReduction=+Infinity");

        CareerMonteCarlo.Report nanMeanSinkReport = new CareerMonteCarlo.Report(
            100_000, EconomyWorkbench.PRIMARY_SEED, 100_000, 0, 100_000,
            List.of(healthyBand), 4000.0, Double.NaN, 0.03, 10.0);
        fails(IllegalStateException.class, () -> EconomyWorkbench.validateReportFinite(nanMeanSinkReport),
            "validateReportFinite 拒绝 meanSink=NaN");

        check(EconomyWorkbench.validateCareers(EconomyWorkbench.MAX_CAREERS) == EconomyWorkbench.MAX_CAREERS,
            "validateCareers 允许等于上限的偶数样本量");
        fails(IllegalArgumentException.class,
            () -> EconomyWorkbench.validateCareers(EconomyWorkbench.MAX_CAREERS + 2),
            "validateCareers 拒绝超过上限的样本量");
        fails(IllegalArgumentException.class, () -> EconomyWorkbench.validateCareers(5),
            "validateCareers 拒绝奇数样本量");

        assertWriteRowRejects("SUMMARY", Double.NaN);
        assertWriteRowRejects("SUMMARY", Double.POSITIVE_INFINITY);
        assertWriteRowRejects("SUMMARY", Double.NEGATIVE_INFINITY);
        assertWriteRowRejects("SUMMARY", Float.NaN);
        assertWriteRowRejects("SUMMARY", Float.POSITIVE_INFINITY);
        StringWriter okBuffer = new StringWriter();
        try (BufferedWriter writer = new BufferedWriter(okBuffer)) {
            EconomyWorkbench.writeRow(writer, "SUMMARY", 100, 0.03, 1.5f);
        } catch (IOException error) {
            throw new AssertionError("正常 writeRow 不应抛出 IOException", error);
        }
        check(okBuffer.toString().startsWith("SUMMARY\t100\t0.03\t1.5"),
            "正常 writeRow 应保持 TSV 格式不变");
    }

    private static void assertWriteRowRejects(Object... cells) {
        StringWriter buffer = new StringWriter();
        fails(IllegalStateException.class, () -> {
            try (BufferedWriter writer = new BufferedWriter(buffer)) {
                EconomyWorkbench.writeRow(writer, cells);
            } catch (IOException error) {
                throw new AssertionError("writeRow 有限性拒绝测试不应触发 IOException", error);
            }
        }, "writeRow 必须拒绝非有限浮点单元格");
        check(buffer.toString().isEmpty(), "writeRow 拒绝非有限行时不得写出半行脏数据");
    }

    private static EconomyPlan.Anchor sampleAnchor() {
        CareerInputs.Gear gear = new CareerInputs.Gear(15, 1, "RARE", "TEST_WEAPON", 1, 10, 10, 1);
        EnhancementChain chain = new EnhancementChain(15, 1, 1);
        EnhancementChain.Moments moments = new EnhancementChain.Moments(1.0, 0.0, 500.0, 0.0, 0.0, 1.0, 0.0);
        return new EconomyPlan.Anchor(
            0, gear, chain, moments, 1000.0, 0.95, 0.95, 10, 20, 3600, 1, 500, 160.0, 300.0);
    }

    private static double[] validDecisionVector() {
        double[] values = new double[48];
        values[0] = 1.0;
        values[1] = 0.30;
        values[2] = 0.50;
        values[3] = 0.16;
        values[4] = 0.20;
        values[5] = 6.0;
        return values;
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
