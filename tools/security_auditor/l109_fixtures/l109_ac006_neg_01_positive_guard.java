public class L109Ac006Neg01PositiveGuard {
    private long balance;

    public void buyPotionSafe(int count, long unitPrice) {
        if (count <= 0) {
            throw new IllegalArgumentException("count must be positive");
        }
        long cost = Math.multiplyExact(unitPrice, count);
        balance -= cost;
    }
}
