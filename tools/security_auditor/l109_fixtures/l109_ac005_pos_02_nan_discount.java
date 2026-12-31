public class L109Ac005Pos02NanDiscount {
    public double applyDiscount(double basePrice, double discount) {
        if (discount < 0.0 || discount > 0.9) {
            return basePrice;
        }
        return basePrice * (1.0 - discount);
    }
}
