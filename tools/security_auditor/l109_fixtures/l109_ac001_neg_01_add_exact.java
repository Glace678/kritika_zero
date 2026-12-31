public class L109Ac001Neg01AddExact {
    public long safeReward(long gold, long bonusGold, int stack) {
        long scaled = Math.multiplyExact(bonusGold, stack);
        return Math.addExact(gold, scaled);
    }
}
