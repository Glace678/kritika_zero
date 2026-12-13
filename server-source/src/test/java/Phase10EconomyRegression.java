import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;
import org.jfzr.balance.equilibrium.DenseLu;
import org.jfzr.balance.equilibrium.EnhancementChain;
import org.jfzr.balance.equilibrium.RevisedSimplex;
import org.jfzr.economy.SalvageFormulas;

/**
 * Dependency-free regressions for the public optimizer and independent catalog Lua adapters.
 * This does not touch the actual server process, packets, user tables, or deployment configuration.
 */
public final class Phase10EconomyRegression {
    private static int assertions;
    private static int formulaRows;

    private Phase10EconomyRegression() {
    }

    public static void main(String[] arguments) throws Exception {
        testLu();
        testChains();
        testSimplex();
        testRandomBoundedPrograms();
        if (arguments.length != 2) {
            throw new IllegalArgumentException("Phase10EconomyRegression <runtime-resource-root> <Lua quote TSV>");
        }
        checkRuntimeLua(Path.of(arguments[0]), Path.of(arguments[1]));
        System.out.printf("PASS assertions=%d lua_rows=%d bounded_random_cases=5000%n", assertions, formulaRows);
    }

    private static void testLu() {
        double[][] matrix = {{0, 2, 1}, {3, 4, 2}, {1, 0, 4}};
        double[] rhs = {7, 21, 13};
        double[] result = new DenseLu(matrix).solve(rhs);
        for (int row = 0; row < rhs.length; row++) {
            double recovered = matrix[row][0] * result[0] + matrix[row][1] * result[1]
                + matrix[row][2] * result[2];
            near(recovered, rhs[row], 1e-12, "LU pivoting");
        }
        fails(ArithmeticException.class, () -> new DenseLu(new double[][]{{1, 2}, {2, 4}}));
        fails(IllegalArgumentException.class, () -> new DenseLu(new double[][]{{Double.NaN}}));
        fails(IllegalArgumentException.class, () -> new DenseLu(new double[][]{{1, 2}}));
        fails(IllegalArgumentException.class, () -> new DenseLu(new double[][]{{1}}).solve(new double[0]));
    }

    private static void testChains() {
        EnhancementChain guaranteed = new EnhancementChain(70, 1);
        EnhancementChain.Moments exact = guaranteed.analyze();
        near(exact.attempts(), 15, 0, "forced first-attempt success");
        near(exact.attemptVariance(), 0, 0, "forced variance");
        near(exact.goldVariance(), 0, 0, "forced fee variance");
        check(EnhancementChain.quantile(guaranteed.distributions().attempts(), 0.999) == 15, "forced PMF");
        EnhancementChain oneRandomLevel = new EnhancementChain(1, 2, 11);
        EnhancementChain.Moments known = oneRandomLevel.analyze();
        near(known.attempts(), 2.042, 1e-14, "one Bernoulli failure");
        near(known.attemptVariance(), 0.042 * 0.958, 1e-14, "known Bernoulli variance");
        for (int itemLevel : new int[]{1, 15, 35, 55, 70, 150}) {
            for (int pity = 1; pity <= 11; pity++) {
                checkLaw(new EnhancementChain(itemLevel, pity));
            }
        }
        fails(IllegalArgumentException.class, () -> new EnhancementChain(0, 5));
        fails(IllegalArgumentException.class, () -> new EnhancementChain(70, 16, 5));
        fails(IllegalArgumentException.class, () -> new EnhancementChain(70, 5, 0));
        fails(IllegalArgumentException.class, () -> EnhancementChain.quantile(new double[]{1}, 0));
    }

    private static void checkLaw(EnhancementChain chain) {
        EnhancementChain.Moments result = chain.analyze();
        EnhancementChain.Distribution pmf = chain.distributions();
        check(result.inverseResidual() < 1e-12, "Markov inverse residual");
        check(result.absorptionResidual() < 1e-12, "Markov total absorption");
        check(result.attemptVariance() > -1e-12 && result.goldVariance() >= 0, "Nonnegative variance");
        validatePmf(pmf.attempts(), result.attempts(), result.attemptVariance());
        validatePmf(pmf.gold(), result.gold(), result.goldVariance());
        double[][] matrix = chain.transitionMatrix();
        for (double[] row : matrix) {
            double weight = 0;
            for (double probability : row) {
                check(probability >= 0 && probability <= 1, "Transition is a probability");
                weight += probability;
            }
            near(weight, 1.0, 1e-15, "Stochastic transition row");
        }
    }

    private static void validatePmf(double[] law, double mean, double variance) {
        double mass = 0;
        double observedMean = 0;
        double observedVariance = 0;
        for (int cost = 0; cost < law.length; cost++) {
            mass += law[cost];
            observedMean += law[cost] * cost;
            double deviation = cost - mean;
            observedVariance += law[cost] * deviation * deviation;
        }
        near(mass, 1.0, 1e-12, "PMF mass");
        near(observedMean, mean, 1e-12 * Math.max(1, mean), "PMF mean agrees with LU");
        near(observedVariance, variance, 1e-12 * Math.max(1, variance), "PMF variance agrees with LU");
        int p95 = EnhancementChain.quantile(law, 0.95);
        int p99 = EnhancementChain.quantile(law, 0.99);
        int p999 = EnhancementChain.quantile(law, 0.999);
        check(p95 <= p99 && p99 <= p999, "Discrete quantiles ordered");
    }

    private static void testSimplex() {
        RevisedSimplex.Solution shifted = RevisedSimplex.maximize(
            new double[][]{{1, 1}, {-1, 0}, {0, 1}}, new double[]{4, -1, 2}, new double[]{1, 3});
        certified(shifted, 8);
        check(shifted.phaseOnePivots() > 0, "Phase I tested with a negative RHS");
        RevisedSimplex.Solution beale = RevisedSimplex.maximize(
            new double[][]{{0.5, -5.5, -2.5, 9}, {0.5, -1.5, -0.5, 1}, {1, 0, 0, 0}},
            new double[]{0, 0, 1}, new double[]{10, -57, -9, -24});
        certified(beale, 1);
        check(beale.phaseTwoPivots() < 12, "Bland bypasses classic cycling");
        RevisedSimplex.Solution duplicate = RevisedSimplex.maximize(
            new double[][]{{1}, {-1}, {-1}}, new double[]{1, -1, -1}, new double[]{1});
        certified(duplicate, 1);
        RevisedSimplex.Solution impossible = RevisedSimplex.maximize(
            new double[][]{{1}, {-1}}, new double[]{1, -2}, new double[]{1});
        check(impossible.status() == RevisedSimplex.Status.INFEASIBLE, "Infeasibility detected");
        RevisedSimplex.Solution unbounded = RevisedSimplex.maximize(
            new double[][]{{-1}}, new double[]{-1}, new double[]{1});
        check(unbounded.status() == RevisedSimplex.Status.UNBOUNDED, "Unbounded positive direction detected");
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{Double.NaN}}, new double[]{1}, new double[]{1}));
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1}}, new double[]{1, 0}, new double[]{1}));
    }

    private static void testRandomBoundedPrograms() {
        SplittableRandom rng = new SplittableRandom(0x02049357L);
        for (int iteration = 0; iteration < 5_000; iteration++) {
            int xLower = rng.nextInt(0, 6);
            int yLower = rng.nextInt(0, 6);
            int xWidth = rng.nextInt(1, 6);
            int yWidth = rng.nextInt(1, 6);
            int budget = rng.nextInt(0, xWidth + yWidth + 1);
            int xValue = rng.nextInt(-4, 9);
            int yValue = rng.nextInt(-4, 9);
            double[][] matrix = {{-1, 0}, {0, -1}, {1, 0}, {0, 1}, {1, 1}};
            double[] rhs = {-xLower, -yLower, xLower + xWidth, yLower + yWidth, xLower + yLower + budget};
            double[] objective = {xValue, yValue};
            int exact = independentIntegerOptimum(xLower, yLower, xWidth, yWidth, budget, xValue, yValue);
            certified(RevisedSimplex.maximize(matrix, rhs, objective), exact);
        }
    }

    private static int independentIntegerOptimum(int xLower, int yLower, int xWidth, int yWidth, int budget,
                                                  int xValue, int yValue) {
        // The box clipped by x+y<=integer has only integer vertices. Exhaustive integer search is exact here.
        int best = Integer.MIN_VALUE;
        for (int xShift = 0; xShift <= xWidth; xShift++) {
            for (int yShift = 0; yShift <= yWidth; yShift++) {
                if (xShift + yShift <= budget) {
                    int objective = (xLower + xShift) * xValue + (yLower + yShift) * yValue;
                    best = Math.max(best, objective);
                }
            }
        }
        return best;
    }

    private static void certified(RevisedSimplex.Solution solution, double expected) {
        check(solution.status() == RevisedSimplex.Status.OPTIMAL, "LP reached optimality");
        near(solution.objective(), expected, 1e-10, "Independent LP optimum");
        check(solution.kkt() < 1e-10, "KKT certificate");
    }

    private static void checkRuntimeLua(Path resource, Path quotes) throws Exception {
        SalvageFormulas formulas = new SalvageFormulas(resource);
        try (BufferedReader rows = Files.newBufferedReader(quotes)) {
            String header = "itemLevel\tgrade\titem\tuniform\tsellPrice\tsalvageGold\trecipe";
            check(header.equals(rows.readLine()), "Lua result TSV version");
            for (String line = rows.readLine(); line != null; line = rows.readLine()) {
                verifyLuaQuote(formulas, line.split("\t", -1));
                formulaRows++;
            }
        }
        check(formulaRows == 20, "Five Lua random boundary vectors across four actual weapon rows");
    }

    private static void verifyLuaQuote(SalvageFormulas formulas, String[] cells) {
        int itemLevel = Integer.parseInt(cells[0]);
        String grade = cells[1];
        String item = cells[2];
        double uniform = Double.parseDouble(cells[3]);
        double nativeSell = Double.parseDouble(cells[4]);
        int nativeFee = Integer.parseInt(cells[5]);
        String nativeRecipe = cells[6];
        double javaSell = formulas.equipmentPrice(itemLevel, grade);
        near(javaSell, nativeSell, 1e-12, "native Lua vs production sell quote");
        FixedDraw random = new FixedDraw(uniform);
        var result = formulas.quote(item, itemLevel, grade, "EQUIPMENT_TAB", "MAIN_WEAPON", random);
        check(result.outputKey().equals(nativeRecipe), "native Lua vs production salvage recipe");
        check(result.fee() == nativeFee, "native Lua vs production salvage fee");
    }

    private record FixedDraw(double uniform) implements RandomGenerator {
        @Override
        public long nextLong() {
            throw new UnsupportedOperationException("Formula review expects only unit draws");
        }

        @Override
        public double nextDouble() {
            return uniform;
        }
    }

    private static void fails(Class<? extends RuntimeException> kind, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            check(kind.isInstance(failure), "Problem rejected by documented exception");
            return;
        }
        throw new AssertionError("Expected " + kind.getSimpleName());
    }

    private static void near(double actual, double expected, double tolerance, String property) {
        check(Math.abs(actual - expected) <= tolerance, property + ": " + actual + " vs " + expected);
    }

    private static void check(boolean success, String property) {
        assertions++;
        if (!success) {
            throw new AssertionError(property);
        }
    }
}
