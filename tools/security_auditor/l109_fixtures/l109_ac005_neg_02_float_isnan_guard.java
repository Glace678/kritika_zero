public class L109Ac005Neg02FloatIsNanGuard {
    public float applyDiscountSafe(float basePrice, float discount) {
        if (Float.isNaN(discount) || Float.isInfinite(discount) || discount < 0.0f) {
            return basePrice;
        }
        return basePrice * (1.0f - discount);
    }
}
