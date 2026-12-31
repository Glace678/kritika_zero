public class L109Ac003Pos01ClientDamage {
    public void onAttack(CombatTarget target, AttackRequest req) {
        int dmg = req.getDamage();
        target.applyDamage(dmg);
    }
}
