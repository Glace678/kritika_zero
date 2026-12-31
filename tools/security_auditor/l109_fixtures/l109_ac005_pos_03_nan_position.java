public class L109Ac005Pos03NanPosition {
    private float currentX;

    public void moveHorizontal(float posX) {
        if (posX < -1000.0f || posX > 1000.0f) {
            return;
        }
        this.currentX = posX;
    }
}
