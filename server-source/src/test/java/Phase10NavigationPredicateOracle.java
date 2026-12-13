import java.math.BigDecimal;
import java.util.SplittableRandom;

import org.jfzr.physics.navigation.ExactPredicates;
import org.jfzr.physics.navigation.Point2;

/** Independent, exact determinant oracle; no Shewchuk expansion or translated formula is used. */
final class Phase10NavigationPredicateOracle {
    private Phase10NavigationPredicateOracle() {
    }

    static void verify(int cases) {
        SplittableRandom random = new SplittableRandom(0xCD7842E1);
        for (int index = 0; index < cases; index++) {
            verifyCase(random, index);
        }
    }

    static void verifyWideExponents(int cases) {
        SplittableRandom random = new SplittableRandom(0xDE6E420);
        for (int index = 0; index < cases; index++) {
            Point2 first = mixedPoint(random);
            Point2 second = mixedPoint(random);
            Point2 third = mixedPoint(random);
            Point2 query = mixedPoint(random);
            compare(ExactPredicates.orient2d(first, second, third), orient(first, second, third), index);
            compare(ExactPredicates.incircle(first, second, third, query),
                circle(first, second, third, query), index);
        }
    }

    private static Point2 mixedPoint(SplittableRandom random) {
        double x = finiteDouble(random);
        double y = finiteDouble(random);
        return new Point2(x, y);
    }

    private static double finiteDouble(SplittableRandom random) {
        double value;
        do {
            value = Double.longBitsToDouble(random.nextLong());
        } while (!Double.isFinite(value));
        return value;
    }

    private static void verifyCase(SplittableRandom random, int index) {
        int exponent = random.nextInt(-230, 231);
        double scale = Math.scalb(1.0, exponent);
        double offsetX = random.nextInt(-10, 11) * scale;
        double offsetY = random.nextInt(-10, 11) * scale;
        double perturbation = random.nextInt(-8, 9) * 1e-15 * scale;
        Point2 first = new Point2(offsetX - scale, offsetY - scale);
        Point2 second = new Point2(offsetX, offsetY);
        Point2 third = new Point2(offsetX + scale, offsetY + scale + perturbation);
        compare(ExactPredicates.orient2d(first, second, third), orient(first, second, third), index);
        int slope = random.nextInt(-13, 14);
        Point2 unstructured = new Point2(offsetX - 2.0 * scale, offsetY + slope * scale);
        compare(ExactPredicates.orient2d(first, unstructured, third), orient(first, unstructured, third), index);
        Point2 corner = new Point2(offsetX - scale, offsetY + scale);
        Point2 query = new Point2(offsetX + scale, offsetY - scale + perturbation);
        compare(ExactPredicates.incircle(first, query, third, corner), circle(first, query, third, corner), index);
        Point2 uneven = new Point2(offsetX - random.nextDouble() * scale, offsetY + random.nextDouble() * scale);
        compare(ExactPredicates.incircle(first, uneven, third, corner),
            circle(first, uneven, third, corner), index);
    }

    private static int orient(Point2... points) {
        BigDecimal[][] matrix = new BigDecimal[3][];
        for (int index = 0; index < matrix.length; index++) {
            Point2 point = points[index];
            matrix[index] = new BigDecimal[] {
                new BigDecimal(point.x()), new BigDecimal(point.y()), BigDecimal.ONE
            };
        }
        return determinant(matrix).signum();
    }

    private static int circle(Point2... points) {
        BigDecimal[][] matrix = new BigDecimal[4][];
        for (int index = 0; index < matrix.length; index++) {
            Point2 point = points[index];
            BigDecimal x = new BigDecimal(point.x());
            BigDecimal y = new BigDecimal(point.y());
            matrix[index] = new BigDecimal[] {x, y, x.pow(2).add(y.pow(2)), BigDecimal.ONE};
        }
        return determinant(matrix).signum();
    }

    private static BigDecimal determinant(BigDecimal[][] matrix) {
        if (matrix.length == 1) {
            return matrix[0][0];
        }
        BigDecimal total = BigDecimal.ZERO;
        for (int column = 0; column < matrix.length; column++) {
            BigDecimal term = matrix[0][column].multiply(determinant(minor(matrix, column)));
            if (column % 2 == 0) {
                total = total.add(term);
            } else {
                total = total.subtract(term);
            }
        }
        return total;
    }

    private static BigDecimal[][] minor(BigDecimal[][] matrix, int removed) {
        int size = matrix.length - 1;
        BigDecimal[][] minor = new BigDecimal[size][size];
        for (int row = 0; row < size; row++) {
            for (int column = 0; column < size; column++) {
                if (column < removed) {
                    minor[row][column] = matrix[row + 1][column];
                } else {
                    minor[row][column] = matrix[row + 1][column + 1];
                }
            }
        }
        return minor;
    }

    private static void compare(int actual, int expected, int caseIndex) {
        if (actual != expected) {
            throw new AssertionError("Wrong predicate sign in independently verified case " + caseIndex
                + ": actual=" + actual + ", expected=" + expected);
        }
    }
}
