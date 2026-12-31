public class L109Ac006Neg02MinOneGuard {
    public boolean consumeItemSafe(Inventory inventory, int itemId, int qty) {
        // buyPotion(-10) decoy in comment
        if (qty < 1) {
            return false;
        }
        inventory.remove(itemId, qty);
        return true;
    }
}
