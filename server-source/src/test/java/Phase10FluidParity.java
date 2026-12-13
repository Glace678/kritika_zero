import java.io.DataOutputStream;
import java.io.IOException;

import org.jfzr.physics.fluid.ShallowWater;

/**
 * Binary parity workload for Java and independently compiled C++. Each snapshot writes IEEE-754
 * binary64 in big-endian order. All initial data and impulses use exactly representable dyadics.
 */
public final class Phase10FluidParity {
    private static final int WIDTH = 19;
    private static final int HEIGHT = 13;
    private static final int FIXTURES = 12;
    private static final int STEPS = 480;

    private Phase10FluidParity() {
    }

    public static void main(String[] args) throws IOException {
        try (DataOutputStream out = new DataOutputStream(System.out)) {
            for (int caseIndex = 0; caseIndex < FIXTURES; caseIndex++) {
                caseRun(caseIndex, out);
            }
        }
    }

    private static void caseRun(int caseIndex, DataOutputStream out) throws IOException {
        ShallowWater water = create(caseIndex);
        snapshot(water, out, 0.0);
        for (int step = 1; step <= STEPS; step++) {
            if (step % 37 == 0) {
                int x = 2 + step % 15;
                int y = 1 + (step / 3) % 10;
                water.impulse(x, y, 0x1.4p-7, -0x1.8p-8);
            }
            double dt = water.step(0x1.0p-6);
            if (step % 20 == 0) {
                snapshot(water, out, dt);
            }
        }
    }

    private static ShallowWater create(int caseIndex) {
        double[] bed = new double[WIDTH * HEIGHT];
        boolean[] mask = new boolean[bed.length];
        for (int index = 0; index < bed.length; index++) {
            int mixed = Math.floorMod(index * 7919 + caseIndex * 5693 + index * index, 513);
            bed[index] = (mixed - 256) * 0x1.0p-9;
            mask[index] = caseIndex % 2 == 0 || (index + caseIndex) % 11 != 0;
        }
        ShallowWater water = new ShallowWater(WIDTH, HEIGHT, 0x1.0p-2, 0x1.8p-2, bed, mask, caseIndex % 3 != 1);
        water.initializeLake(0x1.0p-3);
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                ShallowWater.Cell cell = water.cell(x, y);
                if (cell.depth() > 0x1.0p-5 && (x + y + caseIndex) % 3 == 0) {
                    water.setCell(x, y, cell.depth(), (y - 6) * 0x1.0p-11, (9 - x) * 0x1.0p-12);
                }
            }
        }
        return water;
    }

    private static void snapshot(ShallowWater water, DataOutputStream out, double dt) throws IOException {
        out.writeDouble(dt);
        out.writeDouble(water.volume());
        out.writeDouble(water.energy(0x1.0p-2));
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                ShallowWater.Cell cell = water.cell(x, y);
                out.writeDouble(cell.depth());
                out.writeDouble(cell.qx());
                out.writeDouble(cell.qy());
                if (water.active(x, y)) {
                    ShallowWater.Gradient gradient = water.gradient(x, y);
                    out.writeDouble(gradient.x());
                    out.writeDouble(gradient.y());
                }
            }
        }
    }
}
