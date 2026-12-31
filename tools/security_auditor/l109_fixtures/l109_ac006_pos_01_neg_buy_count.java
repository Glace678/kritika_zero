public class L109Ac006Pos01NegBuyCount {
    private long balance;

    public void buyPotion(int count, long unitPrice) {
        long cost = unitPrice * count;
        balance -= cost;
    }
}
