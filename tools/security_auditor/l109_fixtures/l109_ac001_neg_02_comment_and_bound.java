public class L109Ac001Neg02CommentAndBound {
    public long boundedReward(long balance, long deposit) {
        // gold += 999999; (comment decoy)
        String doc = """
                balance += deposit;
                totalGold = gold * 100;
                """;
        if (deposit > Long.MAX_VALUE - balance) {
            return Long.MAX_VALUE;
        }
        return balance + deposit;
    }
}
