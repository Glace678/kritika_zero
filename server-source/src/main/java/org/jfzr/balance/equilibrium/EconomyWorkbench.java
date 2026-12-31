// 【模块职责】运行离线经济模型，输出建议、随机验证报告和线性规划证据。
// 【上游入口与下游输出】CLI 读场景及部署配置并调用 EconomyPlan、CareerMonteCarlo；不注册游戏入口。
// 【线程模型与不变量】输出用 CREATE_NEW，不覆盖旧结果；固定种子仅用于模拟复验。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证配置时用新输出目录；模拟报告不能自动写进生产配置。

package org.jfzr.balance.equilibrium;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.WorldTuning;

/**
 * Offline administrator entry point. An analysis snapshot and deployment profile produce
 * an advisory budget, validation tables and LP evidence. Never registered with the server.
 * Data output is create-new: a run cannot overwrite prior results.
 */
public final class EconomyWorkbench {
    public static final long PRIMARY_SEED = 0x590CCD7L;
    public static final int REQUIRED_CAREERS = 100_000;
    public static final int MAX_CAREERS = 1_000_000;
    private static final double ERROR_LIMIT = 0.0015;

    private EconomyWorkbench() {
    }

    public static void main(String[] arguments) throws IOException {
        if (arguments.length != 3 && arguments.length != 5) {
            throw new IllegalArgumentException(
                "EconomyWorkbench <catalog-directory> <config.properties> <output-directory> [careers seed]");
        }
        Path catalog = Path.of(arguments[0]);
        Path configuration = Path.of(arguments[1]);
        Path output = Path.of(arguments[2]);
        int careers = REQUIRED_CAREERS;
        long seed = PRIMARY_SEED;
        if (arguments.length == 5) {
            careers = validateCareers(Integer.parseInt(arguments[3]));
            seed = Long.decode(arguments[4]);
        }
        CareerInputs inputs = CareerInputs.read(catalog);
        Properties config = new Properties();
        try (var stream = Files.newInputStream(configuration)) {
            config.load(stream);
        }
        int pity = configInt(config, "loot.pity-limit");
        int bias = configInt(config, "loot.smart-percent");
        WorldTuning.validateLootTuning(bias, pity);
        long planningStart = System.nanoTime();
        EconomyPlan.Plan plan = EconomyPlan.solve(inputs, pity, bias);
        long simulationStart = System.nanoTime();
        CareerMonteCarlo.Report report = CareerMonteCarlo.run(inputs, plan, careers, seed);
        long end = System.nanoTime();
        validatePlanFinite(plan);
        validateReportFinite(report);
        if (careers == REQUIRED_CAREERS && seed == PRIMARY_SEED) {
            checkPrimaryRun(report);
        }
        Files.createDirectories(output);
        writeReport(output, plan, report, simulationStart - planningStart, end - simulationStart);
        writeLinearEvidence(output, plan.audit(), plan.certificate());
    }

    public static int validateCareers(int careers) {
        if (careers < 4 || careers % 2 != 0 || careers > MAX_CAREERS) {
            throw new IllegalArgumentException(
                "careers must be an even integer in [4, " + MAX_CAREERS + "], got: " + careers);
        }
        return careers;
    }

    private static int configInt(Properties profile, String name) {
        String field = "singleplayer.rebalance." + name;
        String value = profile.getProperty(field);
        if (value == null) {
            throw new IllegalArgumentException("Missing profile setting " + field);
        }
        return Integer.parseInt(value.trim());
    }

    public static void validateReportFinite(CareerMonteCarlo.Report report) {
        if (report == null || report.bands() == null || report.bands().isEmpty()) {
            throw new IllegalStateException("Economy report or bands must not be null or empty");
        }
        requireFinite(report.meanInflow(), "report.meanInflow");
        requireFinite(report.meanSink(), "report.meanSink");
        requireFinite(report.netShare(), "report.netShare");
        requireFinite(report.averageRemainingStones(), "report.averageRemainingStones");
        List<CareerMonteCarlo.BandMetrics> bands = report.bands();
        for (int index = 0; index < bands.size(); index++) {
            validateBandFinite(bands.get(index), index);
        }
    }

    private static void validatePlanFinite(EconomyPlan.Plan plan) {
        if (plan == null || plan.certificate() == null) {
            throw new IllegalStateException("Economy plan or LP certificate must not be null");
        }
        RevisedSimplex.Solution solution = plan.certificate();
        requireFinite(solution.objective(), "certificate.objective");
        requireFinite(solution.primalResidual(), "certificate.primalResidual");
        requireFinite(solution.dualResidual(), "certificate.dualResidual");
        requireFinite(solution.complementarity(), "certificate.complementarity");
        requireFinite(solution.dualityGap(), "certificate.dualityGap");
        requireFinite(solution.kkt(), "certificate.kkt");
        requireFiniteArray(solution.primal(), "certificate.primal");
        requireFiniteArray(solution.dual(), "certificate.dual");
    }

    private static void validateBandFinite(CareerMonteCarlo.BandMetrics band, int index) {
        String prefix = "band[" + index + "].";
        if (band == null || band.quantiles() == null) {
            throw new IllegalStateException(prefix + "metrics or quantiles must not be null");
        }
        validateMetricFinite(band.attempts(), prefix + "attempts");
        validateMetricFinite(band.gold(), prefix + "gold");
        validateMetricFinite(band.attemptVariance(), prefix + "attemptVariance");
        validateMetricFinite(band.goldVariance(), prefix + "goldVariance");
        requireFinite(band.averageLootWait(), prefix + "averageLootWait");
        requireFinite(band.meanLootWait(), prefix + "meanLootWait");
        requireFinite(band.averageInflow(), prefix + "averageInflow");
        requireFinite(band.averageSink(), prefix + "averageSink");
        requireFinite(band.netShare(), prefix + "netShare");
        requireFinite(band.lastBalanceMean(), prefix + "lastBalanceMean");
        requireFinite(band.averageElectiveShopShortfall(), prefix + "averageElectiveShopShortfall");
        requireFinite(band.averageStonesRemaining(), prefix + "averageStonesRemaining");
        requireFinite(band.meanStonesRemaining(), prefix + "meanStonesRemaining");
        List<CareerMonteCarlo.Quantile> quantiles = band.quantiles();
        for (int qIndex = 0; qIndex < quantiles.size(); qIndex++) {
            validateQuantileFinite(quantiles.get(qIndex), prefix + "quantiles[" + qIndex + "]");
        }
    }

    private static void validateMetricFinite(CareerMonteCarlo.Metric metric, String prefix) {
        if (metric == null) {
            throw new IllegalStateException(prefix + " must not be null");
        }
        requireFinite(metric.reference(), prefix + ".reference");
        requireFinite(metric.raw(), prefix + ".raw");
        requireFinite(metric.adjusted(), prefix + ".adjusted");
        requireFinite(metric.relativeError(), prefix + ".relativeError");
        requireFinite(metric.rawStdError(), prefix + ".rawStdError");
        requireFinite(metric.adjustedStdError(), prefix + ".adjustedStdError");
        requireFinite(metric.combinedVarianceReduction(), prefix + ".combinedVarianceReduction");
        requireFinite(metric.antitheticReduction(), prefix + ".antitheticReduction");
    }

    private static void validateQuantileFinite(CareerMonteCarlo.Quantile quantile, String prefix) {
        if (quantile == null) {
            throw new IllegalStateException(prefix + " must not be null");
        }
        requireFinite(quantile.probability(), prefix + ".probability");
        requireFinite(quantile.adjustedCdfAtReference(), prefix + ".adjustedCdfAtReference");
        requireFinite(quantile.relativeQuantileError(), prefix + ".relativeQuantileError");
    }

    private static void requireFiniteArray(double[] values, String field) {
        if (values == null) {
            throw new IllegalStateException(field + " must not be null");
        }
        for (int index = 0; index < values.length; index++) {
            requireFinite(values[index], field + "[" + index + "]");
        }
    }

    private static void requireFinite(double value, String field) {
        if (!Double.isFinite(value)) {
            throw new IllegalStateException("Non-finite economy report field " + field + ": " + value);
        }
    }

    public static void checkPrimaryRun(CareerMonteCarlo.Report report) {
        validateReportFinite(report);
        if (report.completed() != report.careers() || report.independentCompleted() != report.careers()
            || report.insolvencies() != 0
            || !(Math.abs(report.netShare()) <= EconomyPlan.INFLATION_LIMIT)) {
            throw new ArithmeticException("Primary career benchmark did not pass solvency or completion");
        }
        for (CareerMonteCarlo.BandMetrics band : report.bands()) {
            if (!band.attempts().passes() || !band.gold().passes()
                || !band.attemptVariance().passes() || !band.goldVariance().passes()) {
                throw new ArithmeticException("Primary Markov moment comparison missed the 0.15% / 4x gate");
            }
            for (CareerMonteCarlo.Quantile quantile : band.quantiles()) {
                if (!(quantile.relativeQuantileError() < ERROR_LIMIT)) {
                    throw new ArithmeticException("Primary discrete quantile comparison missed the 0.15% gate");
                }
            }
        }
    }

    private static void writeReport(Path output, EconomyPlan.Plan plan, CareerMonteCarlo.Report report,
                                    long planningNs, long simulationNs) throws IOException {
        RevisedSimplex.Solution solution = plan.certificate();
        try (var writer = newWriter(output.resolve("results.tsv"))) {
            writeRow(writer, "SUMMARY", report.careers(), report.seed(), report.completed(), report.insolvencies(),
                report.independentCompleted(), report.meanInflow(), report.meanSink(), report.netShare(),
                report.averageRemainingStones(), plan.seconds(), planningNs, simulationNs);
            writeRow(writer, "KKT", solution.status(), solution.objective(), solution.primalResidual(),
                solution.dualResidual(), solution.complementarity(), solution.dualityGap(), solution.kkt(),
                solution.phaseOnePivots(), solution.phaseTwoPivots(), plan.tailRiskCuts());
            for (EconomyPlan.Band band : plan.bands()) {
                int index = band.anchor().band();
                CareerMonteCarlo.BandMetrics estimate = report.bands().get(index);
                writeBand(output, writer, band, estimate);
            }
        }
    }

    private static void writeBand(Path output, BufferedWriter writer, EconomyPlan.Band band,
                                  CareerMonteCarlo.BandMetrics estimate) throws IOException {
        EconomyPlan.Anchor anchor = band.anchor();
        EnhancementChain.Moments moments = anchor.moments();
        EnhancementChain.Distribution distribution = anchor.chain().distributions();
        int index = anchor.band();
        writeRow(writer, "BAND", index, anchor.gear().level(), anchor.gear().target(), anchor.clears(),
            anchor.stones(), anchor.seconds(), anchor.sourceGold(), band.inflow(), band.shop(),
            band.enhance(), band.repair(),
            band.anchor().gear().salvageGold(), band.dropRate(), band.lootPity(), band.plannedSink(),
            band.guaranteedNetMandatory(), EconomyPlan.upperExpectedNetShare(band, distribution.gold()),
            band.payoutMultiplier(), band.feeMultiplier(),
            anchor.minimumPayoutRatio(), anchor.lowerTotalPayoutRatio());
        writeRow(writer, "CHAIN", index, moments.attempts(), moments.attemptVariance(), moments.gold(),
            moments.goldVariance(), moments.inverseResidual(), moments.condition(), moments.absorptionResidual(),
            anchor.worstAttempts(), anchor.worstEnhancementGold());
        writeRow(writer, "ACTUAL", index, estimate.averageLootWait(), estimate.meanLootWait(),
            estimate.longestLootWait(), estimate.averageInflow(), estimate.averageSink(), estimate.netShare(),
            estimate.lastBalanceMean(), estimate.averageElectiveShopShortfall(),
            estimate.averageStonesRemaining(), estimate.meanStonesRemaining());
        writeMetric(writer, index, "attempts_stones", estimate.attempts());
        writeMetric(writer, index, "gold", estimate.gold());
        writeMetric(writer, index, "attempt_variance", estimate.attemptVariance());
        writeMetric(writer, index, "gold_variance", estimate.goldVariance());
        for (CareerMonteCarlo.Quantile percentile : estimate.quantiles()) {
            writeRow(writer, "TAIL", index, percentile.units(), percentile.probability(), percentile.reference(),
                percentile.raw(), percentile.adjusted(), percentile.adjustedCdfAtReference(),
                percentile.relativeQuantileError());
        }
        writePmf(output.resolve("attempts_" + index + ".tsv"), distribution.attempts());
        writePmf(output.resolve("gold_" + index + ".tsv"), distribution.gold());
        writeStates(output.resolve("states_" + index + ".tsv"), anchor.chain());
    }

    private static void writeMetric(BufferedWriter writer, int band, String name, CareerMonteCarlo.Metric metric)
        throws IOException {
        writeRow(writer, "MC", band, name, metric.reference(), metric.raw(), metric.adjusted(),
            metric.relativeError(), metric.rawStdError(), metric.adjustedStdError(),
            metric.combinedVarianceReduction(), metric.antitheticReduction());
    }

    private static void writeStates(Path file, EnhancementChain chain) throws IOException {
        try (var writer = newWriter(file)) {
            writeRow(writer, "level", "misses", "bps", "gold");
            for (EnhancementChain.State state : chain.states()) {
                writeRow(writer, state.level(), state.misses(), state.chance(), chain.fee(state.level()));
            }
        }
    }

    private static void writePmf(Path file, double[] pmf) throws IOException {
        double[] cdf = EnhancementChain.cdf(pmf);
        try (var writer = newWriter(file)) {
            writeRow(writer, "cost", "pmf", "cdf");
            for (int cost = 0; cost < pmf.length; cost++) {
                if (pmf[cost] != 0) {
                    writeRow(writer, cost, pmf[cost], cdf[cost]);
                }
            }
        }
    }

    private static void writeLinearEvidence(Path output, EconomyPlan.LinearAudit audit,
                                            RevisedSimplex.Solution solution) throws IOException {
        try (var writer = newWriter(output.resolve("linear.tsv"))) {
            writeVector(writer, "objective", audit.objective());
            writeVector(writer, "primal", solution.primal());
            writeVector(writer, "dual", solution.dual());
            writeVector(writer, "bounds", audit.bounds());
            for (double[] constraint : audit.matrix()) {
                writeVector(writer, "constraint", constraint);
            }
        }
    }

    private static void writeVector(BufferedWriter writer, String title, double[] values) throws IOException {
        List<Object> cells = new ArrayList<>();
        cells.add(title);
        for (double value : values) {
            cells.add(value);
        }
        writeRow(writer, cells.toArray());
    }

    private static BufferedWriter newWriter(Path path) throws IOException {
        return Files.newBufferedWriter(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    public static void writeRow(BufferedWriter writer, Object... cells) throws IOException {
        for (int index = 0; index < cells.length; index++) {
            requireFiniteCell(cells[index], index);
        }
        for (int index = 0; index < cells.length; index++) {
            if (index > 0) {
                writer.write('\t');
            }
            writer.write(cells[index].toString());
        }
        writer.newLine();
    }

    private static void requireFiniteCell(Object cell, int index) {
        if (cell == null) {
            throw new IllegalStateException("Null cell at column " + index);
        }
        if (cell instanceof Double value && !Double.isFinite(value)) {
            throw new IllegalStateException("Non-finite double cell at column " + index + ": " + value);
        }
        if (cell instanceof Float value && !Float.isFinite(value)) {
            throw new IllegalStateException("Non-finite float cell at column " + index + ": " + value);
        }
    }
}
