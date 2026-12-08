package citysim;

import static citysim.RegressionTests.check;

final class PauseLeasesRegression {
    static void run() {
        var leases = new PauseLeases();
        check(leases.acquire("tab-a", "window-a", 100, 20) && leases.acquire("tab-b", "window-b", 100, 40)
                && leases.active(110) == 2, "暂停令牌：多个窗口分别持有", "-");
        leases.release("tab-b", "window-a");
        check(leases.active(110) == 2 && !leases.acquire("tab-b", "window-a", 110, 30),
                "暂停令牌：其他窗口不能释放或冒领", "-");
        check(leases.active(120) == 1, "暂停令牌：断开连接后过期清理", "-");
        leases.releaseOwner("tab-b");
        check(leases.active(125) == 0, "暂停令牌：会话关闭释放", "-");
        check(!leases.renew("tab-b", "window-b", 125, 30) && leases.active(125) == 0,
                "暂停令牌：心跳不会重建已关闭窗口", "-");
        leases.acquire("tab-a", "window-a", 200, 20);
        check(leases.renew("tab-a", "window-a", 210, 30) && leases.owned("tab-a", 230) == 1
                && !leases.renew("tab-a", "window-a", 240, 30) && leases.active(240) == 0,
                "暂停令牌：续期和过期不会永久暂停", "-");
        // An object-detail modal holds one token per inspected window. Closing it must release only
        // its own token, so a manual pause and any other pause reason survive untouched.
        var modal = new PauseLeases();
        check(modal.acquire("web-session", "web-session:window-1", 300, 50)
                && modal.acquire("map-batch", "job-7", 300, 50),
                "暂停令牌：界面详情与批处理可同时持有", "-");
        modal.release("web-session", "web-session:window-1");
        check(modal.active(310) == 1 && modal.contains("map-batch", "job-7", 310),
                "暂停令牌：关闭详情不释放其他暂停原因", "-");
        // Replacing the inspected object releases the old window and takes a new one, never two.
        modal.acquire("web-session", "web-session:window-2", 320, 50);
        check(modal.owned("web-session", 330) == 1, "暂停令牌：替换被检查对象不累积令牌", "-");
        modal.releaseOwner("web-session");
        check(modal.contains("map-batch", "job-7", 340),
                "暂停令牌：结束会话不影响其他暂停原因", "-");
        System.out.println("PAUSE LEASE PASS: multi-reason holds, owner-scoped release, expiry and replacement");
    }
}
