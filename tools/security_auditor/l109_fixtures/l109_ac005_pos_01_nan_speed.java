public class L109Ac005Pos01NanSpeed {
    private double moveSpeed;

    public void updateSpeed(double speed) {
        if (speed > 15.0) {
            return;
        }
        this.moveSpeed = speed;
    }
}
