public class L109Ac002Pos03UnauthAdminBan {
    @PostMapping("/admin/ban")
    public void handleBanAccount(AdminRequest req, AccountService svc) {
        svc.banAccount(req.getTargetId());
    }
}
