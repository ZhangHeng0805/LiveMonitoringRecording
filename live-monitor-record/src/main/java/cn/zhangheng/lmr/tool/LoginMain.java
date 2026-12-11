package cn.zhangheng.lmr.tool;

import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.browser.login.BiliLogin;
import cn.zhangheng.browser.login.LoginFlow;
import cn.zhangheng.browser.login.LoginSite;
import cn.zhangheng.douyin.browser.DouYinLogin;
import cn.zhangheng.kuaishou.browser.KuaiShouLogin;

import java.util.Scanner;

/**
 * 统一登录命令行：一个入口登录三个平台，不再满仓库找 main。
 * <p>
 * 用法：
 * <pre>
 *   java -cp ... cn.zhangheng.lmr.tool.LoginMain DouYin
 *   java -cp ... cn.zhangheng.lmr.tool.LoginMain Bili
 *   java -cp ... cn.zhangheng.lmr.tool.LoginMain KuaiShou
 * </pre>
 * 不带参数时按提示选。登录成功后 Cookie 落到 {@code cookie/<Platform>.cookie}（最新）
 * 与 {@code cookie/<Platform>-<账号>.cookie}（快照），配置里用
 * {@code Cookie.DouYin=file:cookie/DouYin.cookie} 这种写法即可。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 统一登录入口
 */
public class LoginMain {

    public static void main(String[] args) {
        String name = args != null && args.length > 0 ? args[0] : ask();
        LoginSite site = siteOf(name);
        if (site == null) {
            System.out.println("不认识的平台：" + name + "，可选 DouYin / Bili / KuaiShou");
            return;
        }
        String cookie = LoginFlow.run(site);
        if (cookie == null) {
            System.out.println("登录未完成。");
            return;
        }
        System.out.println("Cookie 长度：" + cookie.length());
    }

    private static LoginSite siteOf(String name) {
        CookiePlatform platform = CookiePlatform.of(name);
        if (platform == null) {
            return null;
        }
        switch (platform) {
            case DouYin:
                return new DouYinLogin();
            case Bili:
                return new BiliLogin();
            case KuaiShou:
                return new KuaiShouLogin();
            default:
                return null;
        }
    }

    private static String ask() {
        System.out.println("请选择要登录的平台：1) 抖音  2) B站  3) 快手");
        System.out.print("输入序号后回车：");
        Scanner scanner = new Scanner(System.in);
        String line = scanner.hasNextLine() ? scanner.nextLine().trim() : "";
        switch (line) {
            case "1":
                return "DouYin";
            case "2":
                return "Bili";
            case "3":
                return "KuaiShou";
            default:
                return line;
        }
    }
}
