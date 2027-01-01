package org.jfzr.balance.equilibrium;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.jfzr.balance.WorldTuning;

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
        testRevisedSimplexExtremeScaleNormalization();
        testEconomyPlanBandAndDecodeGates();
        testEconomyPlanCertificateAndTailGates();
        testEconomyWorkbenchFailClosedGates();
        testLootTuningBoundsGuards();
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

    private static void testRevisedSimplexExtremeScaleNormalization() {
        RevisedSimplex.Solution tinyFeasible = RevisedSimplex.maximize(
            new double[][]{{1e-13}, {-1e-13}},
            new double[]{2e-13, -1e-13},
            new double[]{1.0});
        check(tinyFeasible.status() == RevisedSimplex.Status.OPTIMAL, "1e-13 极小系数可行 LP 应返回 OPTIMAL");
        check(Math.abs(tinyFeasible.objective() - 2.0) <= 1e-10,
            "1e-13 极小系数可行 LP 最优目标应为 2.0，实际=" + tinyFeasible.objective());
        check(Double.isFinite(tinyFeasible.kkt()) && tinyFeasible.kkt() < 1e-10,
            "1e-13 极小系数可行 LP 原始单位 KKT 残差应有限且收敛，实际=" + tinyFeasible.kkt());

        RevisedSimplex.Solution tinyInfeasible = RevisedSimplex.maximize(
            new double[][]{{1e-13}, {-1e-13}},
            new double[]{1e-13, -2e-13},
            new double[]{1.0});
        check(tinyInfeasible.status() == RevisedSimplex.Status.INFEASIBLE, "1e-13 极小系数冲突 LP 应返回 INFEASIBLE");

        RevisedSimplex.Solution hugeFeasible = RevisedSimplex.maximize(
            new double[][]{{1e13}, {-1e13}},
            new double[]{2e13, -1e13},
            new double[]{1.0});
        check(hugeFeasible.status() == RevisedSimplex.Status.OPTIMAL, "1e13 极大系数可行 LP 应返回 OPTIMAL");
        check(Math.abs(hugeFeasible.objective() - 2.0) <= 1e-10,
            "1e13 极大系数可行 LP 最优目标应为 2.0，实际=" + hugeFeasible.objective());
        check(Double.isFinite(hugeFeasible.kkt()) && hugeFeasible.kkt() < 1e-10,
            "1e13 极大系数可行 LP 原始单位 KKT 残差应有限且收敛，实际=" + hugeFeasible.kkt());

        RevisedSimplex.Solution hugeInfeasible = RevisedSimplex.maximize(
            new double[][]{{1e13}, {-1e13}},
            new double[]{1e13, -2e13},
            new double[]{1.0});
        check(hugeInfeasible.status() == RevisedSimplex.Status.INFEASIBLE, "1e13 极大系数冲突 LP 应返回 INFEASIBLE");

        RevisedSimplex.Solution mixedFeasible = RevisedSimplex.maximize(
            new double[][]{{1e6, 1e6}, {-1e-7, -1e-7}},
            new double[]{2e6, -1e-7},
            new double[]{1.0, 2.0});
        check(mixedFeasible.status() == RevisedSimplex.Status.OPTIMAL, "1e6/1e-7 混尺度可行 LP 应返回 OPTIMAL");
        check(Math.abs(mixedFeasible.objective() - 4.0) <= 1e-10,
            "1e6/1e-7 混尺度可行 LP 最优目标应为 4.0，实际=" + mixedFeasible.objective());
        check(Double.isFinite(mixedFeasible.kkt()) && mixedFeasible.kkt() < 1e-10,
            "1e6/1e-7 混尺度可行 LP 原始单位 KKT 残差应有限且收敛，实际=" + mixedFeasible.kkt());

        RevisedSimplex.Solution mixedInfeasible = RevisedSimplex.maximize(
            new double[][]{{1e6}, {-1e-7}},
            new double[]{1e6, -2e-7},
            new double[]{1.0});
        check(mixedInfeasible.status() == RevisedSimplex.Status.INFEASIBLE, "1e6/1e-7 混尺度冲突 LP 应返回 INFEASIBLE");

        RevisedSimplex.Solution zeroRowFeasible = RevisedSimplex.maximize(
            new double[][]{{0.0}, {1.0}},
            new double[]{1.0, 2.0},
            new double[]{1.0});
        check(zeroRowFeasible.status() == RevisedSimplex.Status.OPTIMAL
            && Math.abs(zeroRowFeasible.objective() - 2.0) <= 1e-10,
            "全零约束行 0 <= 1 应保持可行并返回最优值 2.0");

        RevisedSimplex.Solution zeroRowInfeasible = RevisedSimplex.maximize(
            new double[][]{{0.0}, {1.0}},
            new double[]{-1.0, 2.0},
            new double[]{1.0});
        check(zeroRowInfeasible.status() == RevisedSimplex.Status.INFEASIBLE,
            "全零约束行 0 <= -1 必须稳定判定为 INFEASIBLE");

        fails(ArithmeticException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1e-300}},
            new double[]{1e300},
            new double[]{1.0}),
            "rhs / rowScale 溢出为 Infinity 时必须抛出 ArithmeticException");
    }

    private static void testEconomyPlanBandAndDecodeGates() {
        EconomyPlan.Anchor anchor = sampleAnchor();
        EconomyPlan.Band healthyBand = new EconomyPlan.Band(anchor, 1000.0, 300.0, 500.0, 160.0, 0.20, 6);
        EconomyPlan.checkBand(healthyBand);

        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(anchor, Double.NaN, 300.0, 500.0, 160.0, 0.20, 6),
            "Band 构造器拒绝 NaN inflow");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(anchor, 0.0, 300.0, 500.0, 160.0, 0.20, 6),
            "Band 构造器拒绝 0 inflow");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(anchor, 1000.0, 300.0, 500.0, 160.0, Double.NaN, 6),
            "Band 构造器拒绝 NaN dropRate");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(anchor, 1000.0, Double.NaN, 500.0, 160.0, 0.20, 6),
            "Band 构造器拒绝 NaN shop");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(anchor, 1000.0, 300.0, Double.POSITIVE_INFINITY, 160.0, 0.20, 6),
            "Band 构造器拒绝 Infinity enhance");

        EconomyPlan.Band lowDropBand = new EconomyPlan.Band(anchor, 1000.0, 300.0, 500.0, 160.0, 0.01, 6);
        fails(ArithmeticException.class, () -> EconomyPlan.checkBand(lowDropBand),
            "checkBand 拒绝低于保底前自然掉落阈值的解");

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

        fails(ArithmeticException.class, () -> EconomyPlan.requiresTailCut(Double.NaN),
            "optimizeWithTailCuts 尾部检查拒绝 NaN");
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

    private static void testLootTuningBoundsGuards() {
        check(WorldTuning.MIN_SMART_PERCENT == 50 && WorldTuning.MAX_SMART_PERCENT == 95,
            "WorldTuning smartPercent 权威边界应为 [50, 95]");
        check(WorldTuning.MIN_PITY_LIMIT == 3 && WorldTuning.MAX_PITY_LIMIT == 100,
            "WorldTuning pityLimit 权威边界应为 [3, 100]");

        int[][] invalidPairs = {
            {-1000, -500},
            {2, 75},
            {101, 75},
            {12, 49},
            {12, 96},
            {Integer.MAX_VALUE, 75},
            {12, Integer.MAX_VALUE},
            {Integer.MAX_VALUE, Integer.MAX_VALUE}
        };
        CareerInputs validInputs = sampleCareerInputs();
        fails(NullPointerException.class, () -> EconomyPlan.solve(null, 12, 75),
            "EconomyPlan.solve 必须拒绝 null CareerInputs");
        for (int[] pair : invalidPairs) {
            int pity = pair[0];
            int bias = pair[1];
            fails(IllegalArgumentException.class, () -> WorldTuning.validateLootTuning(bias, pity),
                "WorldTuning.validateLootTuning 必须拒绝越界配置 pity=" + pity + ", bias=" + bias);
            fails(IllegalArgumentException.class, () -> EconomyPlan.solve(validInputs, pity, bias),
                "EconomyPlan.solve 必须拒绝越界配置 pity=" + pity + ", bias=" + bias);
        }

        int[][] validPairs = {
            {3, 50},
            {12, 75},
            {100, 95}
        };
        for (int[] pair : validPairs) {
            int pity = pair[0];
            int bias = pair[1];
            WorldTuning.validateLootTuning(bias, pity);
            assertions++;
            WorldTuning tuning = new WorldTuning(60, 48, 44, 48, bias, pity, 15, 6);
            check(tuning.smartPercent() == bias && tuning.pityLimit() == pity,
                "WorldTuning 构造器应接受合法边界 pity=" + pity + ", bias=" + bias);
            EconomyPlan.Plan plan = EconomyPlan.solve(validInputs, pity, bias);
            check(plan.bands().size() == CareerInputs.BRACKETS,
                "EconomyPlan.solve 应接受合法边界并求解 pity=" + pity + ", bias=" + bias);
        }

        testEconomyWorkbenchCliRejectsInvalidLootBounds(validInputs);
    }

    private static void testEconomyWorkbenchCliRejectsInvalidLootBounds(CareerInputs inputs) {
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("economy-workbench-bounds-");
            Path catalogDir = Files.createDirectory(tempDir.resolve("catalog"));
            writeCatalogFixture(catalogDir, inputs);
            Path configFile = tempDir.resolve("bad-config.properties");
            Files.writeString(configFile,
                "singleplayer.rebalance.loot.pity-limit=-1000\n"
                    + "singleplayer.rebalance.loot.smart-percent=-500\n");
            Path outputDir = tempDir.resolve("out");
            fails(IllegalArgumentException.class, () -> runWorkbench(catalogDir, configFile, outputDir),
                "EconomyWorkbench.main 必须拒绝负数越界配置");
            check(!Files.exists(outputDir), "越界配置失败时不应创建输出目录");
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static void runWorkbench(Path catalogDir, Path configFile, Path outputDir) {
        try {
            EconomyWorkbench.main(new String[]{
                catalogDir.toString(), configFile.toString(), outputDir.toString(), "10", "1"
            });
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static CareerInputs sampleCareerInputs() {
        List<CareerInputs.Clear> route = new ArrayList<>();
        int[][] segments = {
            {1, 3}, {3, 6}, {6, 9}, {9, 12}, {12, 14}, {14, 16},
            {16, 19}, {19, 22}, {22, 25}, {25, 28}, {28, 32}, {32, 36},
            {36, 39}, {39, 42}, {42, 45}, {45, 48}, {48, 52}, {52, 56},
            {56, 58}, {58, 60}, {60, 62}, {62, 64}, {64, 67}, {67, 70}
        };
        for (int index = 0; index < segments.length; index++) {
            int start = segments[index][0];
            int end = segments[index][1];
            route.add(new CareerInputs.Clear(
                start, end, "STAGE_" + index, start, 1000L, 1000, 1000, 0.5, 2, 1000, 20, 2000));
        }
        List<CareerInputs.Gear> gear = List.of(
            new CareerInputs.Gear(15, 1, "RARE", "GEAR_15", 1, 10, 5, 2),
            new CareerInputs.Gear(35, 1, "RARE", "GEAR_35", 1, 10, 5, 2),
            new CareerInputs.Gear(55, 1, "RARE", "GEAR_55", 1, 10, 5, 2),
            new CareerInputs.Gear(70, 1, "RARE", "GEAR_70", 1, 10, 5, 2));
        return new CareerInputs(route, gear);
    }

    private static void writeCatalogFixture(Path catalogDir, CareerInputs inputs) throws IOException {
        StringBuilder routeTsv = new StringBuilder(
            "level\tachieved\tstage\tstageLevel\txp\tlow\thigh\tprobability\tdraws\tbonus\tstones\tseconds\n");
        for (CareerInputs.Clear clear : inputs.route()) {
            routeTsv.append(clear.start()).append('\t').append(clear.end()).append('\t')
                .append(clear.stage()).append('\t').append(clear.stageLevel()).append('\t')
                .append(clear.xp()).append('\t').append(clear.low()).append('\t')
                .append(clear.high()).append('\t').append(clear.cardChance()).append('\t')
                .append(clear.draws()).append('\t').append(clear.bonus()).append('\t')
                .append(clear.stones()).append('\t').append(clear.seconds()).append('\n');
        }
        Files.writeString(catalogDir.resolve("route.tsv"), routeTsv.toString());

        StringBuilder gearTsv = new StringBuilder(
            "itemLevel\ttarget\tgrade\titem\tsamples\tsalvageGold\trepairFixtureGold\tsalvageStones\n");
        for (CareerInputs.Gear gear : inputs.equipment()) {
            gearTsv.append(gear.level()).append('\t').append(gear.target()).append('\t')
                .append(gear.grade()).append('\t').append(gear.item()).append('\t')
                .append(gear.catalogSamples()).append('\t').append(gear.salvageGold()).append('\t')
                .append(gear.repairFixtureGold()).append('\t').append(gear.salvageStones()).append('\n');
        }
        Files.writeString(catalogDir.resolve("gear.tsv"), gearTsv.toString());
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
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
