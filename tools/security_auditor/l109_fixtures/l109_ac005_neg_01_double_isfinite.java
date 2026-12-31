public class L109Ac005Neg01DoubleIsFinite {
    private double moveSpeed;

    public void updateSpeedSafe(double speed) {
        if (!Double.isFinite(speed) || speed < 0.0 || speed > 15.0) {
            return;
        }
        this.moveSpeed = speed;
    }
}
