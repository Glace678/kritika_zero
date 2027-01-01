// 【模块职责】给离线单机生涯各区间分配入账、强化、维修与必需开销。
// 【上游入口与下游输出】EconomyWorkbench 传入 CareerInputs；调用 EnhancementChain 和 RevisedSimplex 后供模拟消费。
// 【线程模型与不变量】不发布到服务端；比率以各区间原生预期流入为分母，必需花费先于可选开销。
// 【安全修改指南（供人类与轻量 AI 阅读）】改变上限或预算时需重算 LP 证书及最坏情况可用余额。

package org.jfzr.balance.equilibrium;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.balance.WorldTuning;

/**
 * Advises on one fixed, 12–15 hour solo career scenario; does not mutate the server.
 * Rates are currency budgets divided by each band’s native expected inflow (gold).
 * Momentum at the deterministic worst case is reserved for necessities and gear; elective
 * spending is deferred until all mandatory costs for the band have been paid.
 */
public final class EconomyPlan {
    public static final double INFLATION_LIMIT = 0.05;
    public static final double ESSENTIAL_SHOP_SHARE = 0.15;
    private static final double TARGET_NET_SHARE = 0.0325;
    private static final double PRIMAL_CERTIFICATE_LIMIT = 1e-10;
    private static final double PMF_SUM_TOLERANCE = 1e-6;
    private static final int[] LOOT_PITY_CEILINGS = {8, 9, 10, 10};
    private static final int LOWEST_LOOT_PITY = 5;
    private static final double NATURAL_HIT_QUOTA = 0.40;
    private static final double MINIMUM_DROP =
        1.0 - Math.pow(1.0 - NATURAL_HIT_QUOTA, 1.0 / (LOWEST_LOOT_PITY - 1));
    private static final double MAXIMUM_DROP = 0.24;
    private static final double MAXIMUM_PAYOUT_MULTIPLIER = 2.5;
    private static final int VARIABLES_PER_BAND = Decision.values().length * 2;
    private static final int VARIABLES = CareerInputs.BRACKETS * VARIABLES_PER_BAND;
    private static final int CUT_LIMIT = 32;

    private enum Decision {
        INFLOW, SHOP, ENHANCE, REPAIR, DROP_RATE, LOOT_PITY
    }

    public record Anchor(int band, CareerInputs.Gear gear, EnhancementChain chain,
                         EnhancementChain.Moments moments,
                         double sourceGold, double minimumPayoutRatio, double lowerTotalPayoutRatio,
                         int clears, int stones, int seconds,
                         int worstAttempts, int worstEnhancementGold, double preferredRepair,
                         double preferredShop) {
        public Anchor {
            if (band < 0 || band >= CareerInputs.BRACKETS || gear == null || chain == null || moments == null) {
                throw new IllegalArgumentException("Anchor band and collaborators must be valid and non-null");
            }
            if (!isFinitePositive(sourceGold) || !isFinitePositive(moments.gold())
                || !isFiniteRatio(minimumPayoutRatio) || !isFiniteRatio(lowerTotalPayoutRatio)
                || !isFiniteNonNegative(preferredRepair) || !isFiniteNonNegative(preferredShop)
                || clears < 1 || stones < 0 || seconds < 1 || worstAttempts < 1 || worstEnhancementGold < 0) {
                throw new IllegalArgumentException("Anchor numeric fields violate finite domain bounds");
            }
        }
    }

    public record Band(Anchor anchor, double inflow, double shop, double enhance, double repair,
                       double dropRate, int lootPity) {
        public Band {
            if (anchor == null || !isFinitePositive(inflow) || !isFiniteNonNegative(shop)
                || !isFiniteNonNegative(enhance) || !isFiniteNonNegative(repair)
                || !isFiniteRatio(dropRate) || lootPity < 1) {
                throw new IllegalArgumentException("Band fields violate finite domain bounds");
            }
        }

        public double payoutMultiplier() {
            return checkedRatio(inflow, anchor.sourceGold(), "payoutMultiplier");
        }

        public double feeMultiplier() {
            return checkedRatio(enhance, anchor.moments().gold(), "feeMultiplier");
        }

        public double plannedSink() {
            double sink = shop + repair + enhance + anchor.gear().salvageGold();
            if (!Double.isFinite(sink)) {
                throw new ArithmeticException("Planned sink must be finite");
            }
            return sink;
        }

        public double guaranteedNetMandatory() {
            double net = anchor.minimumPayoutRatio() * inflow - repair - ESSENTIAL_SHOP_SHARE * shop
                - feeMultiplier() * anchor.worstEnhancementGold() - anchor.gear().salvageGold();
            if (!Double.isFinite(net)) {
                throw new ArithmeticException("Guaranteed net mandatory must be finite");
            }
            return net;
        }
    }

    public record LinearAudit(double[][] matrix, double[] bounds, double[] objective) {
    }

    public record Plan(List<Band> bands, RevisedSimplex.Solution certificate, LinearAudit audit, int seconds,
                       int tailRiskCuts) {
    }

    private static final class Program {
        private final List<double[]> matrix = new ArrayList<>();
        private final List<Double> bounds = new ArrayList<>();
        private final double[] objective = new double[VARIABLES];

        void add(double maximum, double[] coefficients) {
            if (coefficients.length != VARIABLES) {
                throw new IllegalArgumentException("Wrong decision vector size");
            }
            matrix.add(coefficients);
            bounds.add(maximum);
        }

        void between(int index, double lower, double upper) {
            add(upper, unit(index, 1));
            add(-lower, unit(index, -1));
        }

        void absoluteDeviation(int index, int deviation, double target, double weight) {
            double[] positive = unit(index, 1);
            positive[deviation] = -1;
            add(target, positive);
            double[] negative = unit(index, -1);
            negative[deviation] = -1;
            add(-target, negative);
            objective[deviation] = -weight;
        }

        LinearAudit audit() {
            double[][] rows = matrix.stream().map(double[]::clone).toArray(double[][]::new);
            double[] rightHandSide = bounds.stream().mapToDouble(Double::doubleValue).toArray();
            return new LinearAudit(rows, rightHandSide, objective.clone());
        }

        RevisedSimplex.Solution optimize() {
            LinearAudit inputs = audit();
            return RevisedSimplex.maximize(inputs.matrix(), inputs.bounds(), inputs.objective());
        }

        private static double[] unit(int index, double coefficient) {
            double[] row = new double[VARIABLES];
            row[index] = coefficient;
            return row;
        }
    }

    private EconomyPlan() {
    }

    public static Plan solve(CareerInputs inputs, int configuredLootPity, int configuredOwnBias) {
        Objects.requireNonNull(inputs, "inputs");
        WorldTuning.validateLootTuning(configuredOwnBias, configuredLootPity);
        Program program = new Program();
        List<Anchor> anchors = new ArrayList<>();
        int seconds = 0;
        int stoneLiquidity = 0;
        for (int band = 0; band < CareerInputs.BRACKETS; band++) {
            Anchor anchor = buildAnchor(inputs, band);
            anchors.add(anchor);
            seconds = Math.addExact(seconds, anchor.seconds());
            int guaranteedStones = anchor.stones() + anchor.gear().salvageStones();
            stoneLiquidity = Math.addExact(stoneLiquidity, guaranteedStones);
            stoneLiquidity -= anchor.worstAttempts();
            if (stoneLiquidity < 0) {
                throw new IllegalArgumentException("Guaranteed stone reserve runs out before a milestone");
            }
            addBand(program, anchor, configuredLootPity, configuredOwnBias);
        }
        if (seconds < 12 * 3600 || seconds > 15 * 3600) {
            throw new IllegalArgumentException("Fixed route is outside the 12–15 hour solo target");
        }
        addGlobalInflation(program, anchors);
        return optimizeWithTailCuts(program, anchors, seconds);
    }

    private static Plan optimizeWithTailCuts(Program program, List<Anchor> anchors, int seconds) {
        List<double[]> goldLaws = anchors.stream().map(anchor -> anchor.chain().distributions().gold()).toList();
        int cuts = 0;
        for (int iteration = 0; iteration < CUT_LIMIT; iteration++) {
            RevisedSimplex.Solution solution = certifiedSolution(program);
            List<Band> bands = new ArrayList<>();
            int activeCuts = 0;
            for (Anchor anchor : anchors) {
                Band band = decode(anchor, solution.primal());
                checkBand(band);
                bands.add(band);
                Tail tail = evaluateTail(band, goldLaws.get(anchor.band()));
                if (requiresTailCut(tail.expectedNetShare())) {
                    addTailCut(program, band, tail);
                    activeCuts++;
                }
            }
            if (activeCuts == 0) {
                return new Plan(List.copyOf(bands), solution, program.audit(), seconds, cuts);
            }
            cuts += activeCuts;
        }
        throw new ArithmeticException("Economy risk cut guard reached");
    }

    static boolean requiresTailCut(double expectedNetShare) {
        if (!Double.isFinite(expectedNetShare)) {
            throw new ArithmeticException("Non-finite tail net share");
        }
        return expectedNetShare > INFLATION_LIMIT + 2e-12;
    }

    private static RevisedSimplex.Solution certifiedSolution(Program program) {
        return verifyCertifiedSolution(program.optimize());
    }

    static RevisedSimplex.Solution verifyCertifiedSolution(RevisedSimplex.Solution solution) {
        if (solution.status() != RevisedSimplex.Status.OPTIMAL
            || !Double.isFinite(solution.kkt())
            || !(solution.kkt() < PRIMAL_CERTIFICATE_LIMIT)) {
            String diagnostic = "Economy optimization failed: " + solution.status() + ", KKT=" + solution.kkt();
            throw new ArithmeticException(diagnostic);
        }
        return solution;
    }

    private record Tail(double activeMass, double activeGold, double expectedNetShare) {
    }

    public static double upperExpectedNetShare(Band band, double[] enhancementGoldPmf) {
        return evaluateTail(band, enhancementGoldPmf).expectedNetShare();
    }

    private static Tail evaluateTail(Band band, double[] enhancementGoldPmf) {
        validateTailInputs(band, enhancementGoldPmf);
        double lowerPayout = band.anchor().lowerTotalPayoutRatio() * band.inflow();
        double fixedSpending = band.shop() + band.repair() + band.anchor().gear().salvageGold();
        double minimumFixedShortfall = fixedSpending - lowerPayout;
        double feeMultiplier = band.feeMultiplier();
        double activeMass = 0;
        double activeGold = 0;
        for (int gold = 0; gold < enhancementGoldPmf.length; gold++) {
            if (minimumFixedShortfall + feeMultiplier * gold > 0.0) {
                activeMass += enhancementGoldPmf[gold];
                activeGold += enhancementGoldPmf[gold] * gold;
            }
        }
        double upperElectiveShortfall = minimumFixedShortfall * activeMass + feeMultiplier * activeGold;
        double expectedNet = band.inflow() - band.plannedSink() + upperElectiveShortfall;
        double expectedNetShare = expectedNet / band.inflow();
        if (!Double.isFinite(expectedNetShare)) {
            throw new IllegalArgumentException("Upper expected net share must be finite");
        }
        return new Tail(activeMass, activeGold, expectedNetShare);
    }

    private static void validateTailInputs(Band band, double[] enhancementGoldPmf) {
        if (band == null || !isFinitePositive(band.inflow())) {
            throw new IllegalArgumentException("Band must be non-null with finite positive inflow");
        }
        if (enhancementGoldPmf == null || enhancementGoldPmf.length == 0) {
            throw new IllegalArgumentException("Enhancement gold PMF must be non-null and non-empty");
        }
        double totalMass = 0.0;
        for (double probability : enhancementGoldPmf) {
            if (!isFiniteNonNegative(probability)) {
                throw new IllegalArgumentException("Enhancement gold PMF entries must be finite and non-negative");
            }
            totalMass += probability;
        }
        if (!Double.isFinite(totalMass) || Math.abs(totalMass - 1.0) > PMF_SUM_TOLERANCE) {
            throw new IllegalArgumentException("Enhancement gold PMF must sum to 1.0");
        }
    }

    private static boolean isFinitePositive(double value) {
        return Double.isFinite(value) && value > 0.0;
    }

    private static boolean isFiniteNonNegative(double value) {
        return Double.isFinite(value) && value >= 0.0;
    }

    private static boolean isFiniteRatio(double value) {
        return Double.isFinite(value) && value >= 0.0 && value <= 1.0;
    }

    private static double checkedRatio(double numerator, double denominator, String label) {
        if (!isFinitePositive(denominator)) {
            throw new IllegalArgumentException(label + " denominator must be finite and positive");
        }
        double ratio = numerator / denominator;
        if (!Double.isFinite(ratio)) {
            throw new IllegalArgumentException(label + " must be finite");
        }
        return ratio;
    }

    private static void addTailCut(Program program, Band band, Tail tail) {
        Anchor anchor = band.anchor();
        double mass = tail.activeMass();
        double[] cut = new double[VARIABLES];
        int bracket = anchor.band();
        cut[index(bracket, Decision.INFLOW)] = 1.0 - INFLATION_LIMIT - mass * anchor.lowerTotalPayoutRatio();
        cut[index(bracket, Decision.SHOP)] = mass - 1;
        cut[index(bracket, Decision.REPAIR)] = mass - 1;
        cut[index(bracket, Decision.ENHANCE)] = tail.activeGold() / anchor.moments().gold() - 1;
        double salvage = anchor.gear().salvageGold() / anchor.sourceGold();
        program.add((1 - mass) * salvage, cut);
    }

    private static Anchor buildAnchor(CareerInputs inputs, int band) {
        CareerInputs.Gear gear = inputs.equipment().get(band);
        EnhancementChain chain = new EnhancementChain(gear.level(), gear.target(), EnhancementChain.UNFORCED_PITY);
        EnhancementChain.Moments moments = chain.analyze();
        List<CareerInputs.Clear> clears = inputs.clearsInBand(band);
        double source = 0;
        double minimumRatio = 1;
        double lowerPayout = 0;
        int stones = 0;
        int seconds = 0;
        for (CareerInputs.Clear clear : clears) {
            double baseline = clear.expectedGold();
            if (!(baseline > 0.0)) {
                throw new IllegalArgumentException("No baseline gold at " + clear.stage());
            }
            source += baseline;
            double lower = clear.goldAt(clear.low());
            lowerPayout += lower;
            minimumRatio = Math.min(minimumRatio, lower / baseline);
            stones = Math.addExact(stones, clear.stones());
            seconds = Math.addExact(seconds, clear.seconds());
        }
        if (clears.size() < LOWEST_LOOT_PITY) {
            throw new IllegalArgumentException("Insufficient clears before gear milestone");
        }
        int worstGold = worstEnhancementGold(chain);
        double repair = 2.4 * gear.repairFixtureGold() * clears.size();
        double shop = 0.30 * source;
        return new Anchor(band, gear, chain, moments, source, minimumRatio, lowerPayout / source,
            clears.size(), stones, seconds, chain.states().size(), worstGold, repair, shop);
    }

    private static int worstEnhancementGold(EnhancementChain chain) {
        int gold = 0;
        // Every reachable attempt has positive probability of being visited along the all-failure prefix.
        for (EnhancementChain.State state : chain.states()) {
            gold += chain.fee(state.level());
        }
        return gold;
    }

    private static void addBand(Program program, Anchor anchor, int configuredLootPity, int configuredOwnBias) {
        int band = anchor.band();
        double source = anchor.sourceGold();
        double salvage = anchor.gear().salvageGold() / source;
        double enhance = anchor.moments().gold() / source;
        double repair = anchor.preferredRepair() / source;
        double shop = anchor.preferredShop() / source;
        double preferredInflow = (shop + enhance + repair + salvage) / (1 - TARGET_NET_SHARE);
        double minimumInflow = Math.max(preferredInflow * 0.74, (enhance + repair + salvage) * 0.9);
        double maxInflow = Math.min(MAXIMUM_PAYOUT_MULTIPLIER, preferredInflow * 1.50);
        double naturalRate = 0.055 * configuredOwnBias / 100.0;
        int upperPity = Math.min(LOOT_PITY_CEILINGS[band], anchor.clears());
        program.between(index(band, Decision.INFLOW), minimumInflow, maxInflow);
        program.between(index(band, Decision.SHOP), shop * 0.5, shop * 2.0);
        program.between(index(band, Decision.ENHANCE), enhance * 0.85, enhance * 1.2);
        program.between(index(band, Decision.REPAIR), repair * 0.9, repair * 1.1);
        program.between(index(band, Decision.DROP_RATE), MINIMUM_DROP, MAXIMUM_DROP);
        program.between(index(band, Decision.LOOT_PITY), LOWEST_LOOT_PITY, upperPity);
        favor(program, band, Decision.INFLOW, preferredInflow, 1.0);
        favor(program, band, Decision.SHOP, shop, 0.9);
        favor(program, band, Decision.ENHANCE, enhance, 3.0);
        favor(program, band, Decision.REPAIR, repair, 2.0);
        favor(program, band, Decision.DROP_RATE, naturalRate, 0.5);
        favor(program, band, Decision.LOOT_PITY, configuredLootPity, 0.02);
        addBandInflation(program, anchor, salvage);
        addLiquidity(program, anchor, salvage);
    }

    private static void addBandInflation(Program program, Anchor anchor, double salvage) {
        double[] sinkFloor = new double[VARIABLES];
        double[] sinkCeiling = new double[VARIABLES];
        inflationRows(anchor.band(), 1, sinkFloor, sinkCeiling);
        program.add(salvage, sinkFloor);
        program.add(-salvage, sinkCeiling);
    }

    private static void addGlobalInflation(Program program, List<Anchor> anchors) {
        double source = anchors.stream().mapToDouble(Anchor::sourceGold).sum();
        double salvage = 0;
        double[] sinkFloor = new double[VARIABLES];
        double[] sinkCeiling = new double[VARIABLES];
        for (Anchor anchor : anchors) {
            inflationRows(anchor.band(), anchor.sourceGold() / source, sinkFloor, sinkCeiling);
            salvage += anchor.gear().salvageGold() / source;
        }
        program.add(salvage, sinkFloor);
        program.add(-salvage, sinkCeiling);
    }

    private static void inflationRows(int band, double scale, double[] floor, double[] ceiling) {
        floor[index(band, Decision.INFLOW)] = (1 - INFLATION_LIMIT) * scale;
        ceiling[index(band, Decision.INFLOW)] = -(1 + INFLATION_LIMIT) * scale;
        for (Decision sink : List.of(Decision.SHOP, Decision.ENHANCE, Decision.REPAIR)) {
            floor[index(band, sink)] = -scale;
            ceiling[index(band, sink)] = scale;
        }
    }

    private static void addLiquidity(Program program, Anchor anchor, double salvage) {
        int band = anchor.band();
        double[] solvency = new double[VARIABLES];
        solvency[index(band, Decision.INFLOW)] = -anchor.minimumPayoutRatio();
        solvency[index(band, Decision.SHOP)] = ESSENTIAL_SHOP_SHARE;
        solvency[index(band, Decision.REPAIR)] = 1.0;
        solvency[index(band, Decision.ENHANCE)] = anchor.worstEnhancementGold() / anchor.moments().gold();
        program.add(-salvage, solvency);
    }

    private static int index(int band, Decision decision) {
        return band * VARIABLES_PER_BAND + decision.ordinal();
    }

    private static void favor(Program program, int band, Decision decision, double target, double weight) {
        int index = index(band, decision);
        program.absoluteDeviation(index, index + Decision.values().length, target, weight);
    }

    static Band decode(Anchor anchor, double[] values) {
        if (anchor == null || values == null || values.length < VARIABLES) {
            throw new IllegalArgumentException(
                "Anchor and decision vector must be non-null with at least " + VARIABLES + " entries");
        }
        int band = anchor.band();
        double source = anchor.sourceGold();
        double pity = values[index(band, Decision.LOOT_PITY)];
        int wholePity = (int) Math.rint(pity);
        if (!Double.isFinite(pity) || !(Math.abs(pity - wholePity) <= PRIMAL_CERTIFICATE_LIMIT)) {
            throw new ArithmeticException("Nonintegral loot pity cannot be emitted");
        }
        double inflow = source * values[index(band, Decision.INFLOW)];
        double shop = source * values[index(band, Decision.SHOP)];
        double enhance = source * values[index(band, Decision.ENHANCE)];
        double repair = source * values[index(band, Decision.REPAIR)];
        double dropRate = values[index(band, Decision.DROP_RATE)];
        if (!Double.isFinite(inflow) || !Double.isFinite(shop) || !Double.isFinite(enhance)
            || !Double.isFinite(repair) || !Double.isFinite(dropRate)) {
            throw new ArithmeticException("Decoded solution contains non-finite decision values");
        }
        return new Band(anchor, inflow, shop, enhance, repair, dropRate, wholePity);
    }

    static void checkBand(Band band) {
        double inflow = band.inflow();
        if (!Double.isFinite(inflow) || !(inflow > 0.0)) {
            throw new ArithmeticException("Decoded solution has non-positive or non-finite inflow");
        }
        double residual = Math.abs(inflow - band.plannedSink()) / inflow;
        double guaranteedNetMandatory = band.guaranteedNetMandatory();
        double naturalChance = 1.0 - Math.pow(1.0 - band.dropRate(), band.lootPity() - 1);
        if (!Double.isFinite(residual) || !Double.isFinite(guaranteedNetMandatory)
            || !Double.isFinite(naturalChance)
            || !(residual <= INFLATION_LIMIT + PRIMAL_CERTIFICATE_LIMIT)
            || !(guaranteedNetMandatory >= -1e-7)
            || !(naturalChance >= NATURAL_HIT_QUOTA - PRIMAL_CERTIFICATE_LIMIT)) {
            throw new ArithmeticException("Decoded solution violates budget, risk, or natural gear chance");
        }
    }
}
