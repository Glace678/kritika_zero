public class L109Ac006Pos03NegConsumeQty {
    public void consumeItem(Inventory inventory, int itemId, int qty) {
        inventory.remove(itemId, qty);
    }
}
