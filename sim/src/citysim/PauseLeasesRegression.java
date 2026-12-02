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
    }
}
