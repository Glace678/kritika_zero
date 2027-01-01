// 【模块职责】在 SI 冲量与浅水动量之间变换并生成局部水花描述。
// 【上游入口与下游输出】LiveWaterPatches 传入碰撞样本，返回反冲及做功能量。
// 【线程模型与不变量】水花是显示数据；反冲由调用者消费而非直接修改角色权威状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改换算前复核冲量符号与能量界限。

package org.jfzr.physics.fluid;

/**
 * Server-side action adapter: metre-second game velocity in, equal-and-opposite impulse out.
 * Reaction and injected energy must be consumed by the caller; splash particles are visual only.
 * The SWE patch has unit-density conserved momentum; the action boundary uses SI impulse (N·s).
 */
public final class WaterInteraction {
    private static final double MAX_FLUID_REACTION_SPEED = 12.0;
    private static final Normal UP_NORMAL = new Normal(0.0, 1.0, 0.0);

    private WaterInteraction() {
    }

    public enum Action {
        STEP(0.25, 0.75),
        SLIDE(0.60, 1.60),
        AREA_SKILL(0.75, 2.00);

        final double transfer;
        final double splashSpeed;

        Action(double transfer, double splashSpeed) {
            this.transfer = transfer;
            this.splashSpeed = splashSpeed;
        }
    }

    public record Exchange(double reactionX, double reactionY, double fluidWorkJoules, Splash splash) {
    }

    /** All positions and velocities are in physical (not mesh-index) coordinates. */
    public record Splash(double x, double vertical, double y, double vx, double vy, double upwardVelocity) {
        public Point position(double seconds) {
            if (!Double.isFinite(seconds) || seconds < 0.0) {
                throw new IllegalArgumentException("Invalid particle time");
            }
            return new Point(x + vx * seconds,
                    vertical + upwardVelocity * seconds - (0.5 * ShallowWater.GRAVITY) * seconds * seconds,
                    y + vy * seconds);
        }
    }

    public record Point(double x, double vertical, double y) {
    }

    public record Normal(double x, double vertical, double y) {
    }

    /** Negative free-surface slopes yield a renderer-friendly, up-facing unit normal. */
    public static Normal normal(ShallowWater patch, int cellX, int cellY) {
        ShallowWater.Gradient gradient = patch.gradient(cellX, cellY);
        if (!Double.isFinite(gradient.x()) || !Double.isFinite(gradient.y())) {
            return UP_NORMAL;
        }
        double length = Math.hypot(1.0, Math.hypot(gradient.x(), gradient.y()));
        double nx = -gradient.x() / length;
        double ny = 1.0 / length;
        double nz = -gradient.y() / length;
        if (!Double.isFinite(length) || length == 0.0
                || !Double.isFinite(nx) || !Double.isFinite(ny) || !Double.isFinite(nz)) {
            return UP_NORMAL;
        }
        return new Normal(nx, ny, nz);
    }

    public static Exchange contact(ShallowWater patch, int cellX, int cellY, Action action,
            double actorMass, double vx, double vy, double density) {
        if (action == null || !Double.isFinite(actorMass) || !Double.isFinite(density)
                || !Double.isFinite(vx) || !Double.isFinite(vy) || !(actorMass > 0.0) || !(density > 0.0)) {
            throw new IllegalArgumentException("Invalid action contact");
        }
        ShallowWater.Cell target = patch.cell(cellX, cellY);
        if (target.depth() <= 1e-10) {
            return new Exchange(0.0, 0.0, 0.0, null);
        }
        double fluidMass = density * target.depth() * patch.cellWidth() * patch.cellHeight();
        // Reduced mass bounds relative-velocity reduction to the selected fraction of an inelastic contact.
        double reducedMass = 1.0 / (1.0 / actorMass + 1.0 / fluidMass);
        double fluidVx = clampFluidVelocity(target.qx() / target.depth());
        double fluidVy = clampFluidVelocity(target.qy() / target.depth());
        double transferX = action.transfer * reducedMass * (vx - fluidVx);
        double transferY = action.transfer * reducedMass * (vy - fluidVy);
        double maxImpulse = actorMass * MAX_FLUID_REACTION_SPEED;
        double impulseMag = Math.hypot(transferX, transferY);
        if (!Double.isFinite(impulseMag)) {
            return new Exchange(0.0, 0.0, 0.0, null);
        }
        if (impulseMag > maxImpulse) {
            double scale = maxImpulse / impulseMag;
            transferX *= scale;
            transferY *= scale;
        }
        double fluidWork = patch.impulse(cellX, cellY, transferX / density, transferY / density) * density;
        Splash splash = new Splash((cellX + 0.5) * patch.cellWidth(), target.elevation() + target.depth(),
                (cellY + 0.5) * patch.cellHeight(), 0.5 * vx, 0.5 * vy, action.splashSpeed);
        return new Exchange(-transferX, -transferY, fluidWork, splash);
    }

    private static double clampFluidVelocity(double velocity) {
        if (Double.isNaN(velocity)) {
            return 0.0;
        }
        return Math.max(-MAX_FLUID_REACTION_SPEED, Math.min(MAX_FLUID_REACTION_SPEED, velocity));
    }
}
