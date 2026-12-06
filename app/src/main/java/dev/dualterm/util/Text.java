package dev.dualterm.util;

import android.content.Context;

/**
 * 「还没渲染的一句话」：资源 id + 参数。
 *
 * <p>纯逻辑层（导入 / 拉取 / 解包 / 校验）只回这个东西，由 UI 层用当前语言一次性
 * {@link #render(Context)} 出来。这样做的原因见第 36 节：
 *
 * <ul>
 *   <li>这些类不碰 Context 才能在桌面回归里直接跑（{@code tools/RegistryTest}、
 *       {@code ImportTest} 承诺的就是「纯函数、不碰 Context」）；</li>
 *   <li>文案一旦在逻辑层拼成字符串，切换语言时它不会跟着变——导入进度、拉取失败
 *       原因这些恰好是常驻显示的东西。</li>
 * </ul>
 *
 * <p>允许为空：{@code null} 表示「没有提示」（校验通过、不需要解释）。
 */
public final class Text {

    /** 资源 id（{@code R.string.*}）；0 表示没有文案。 */
    public final int res;
    /** 格式化参数；{@code getString(res, args)} 的那一份，可能为空数组。 */
    public final Object[] args;

    private Text(int res, Object[] args) {
        this.res = res;
        this.args = args == null ? new Object[0] : args;
    }

    public static Text of(int res) {
        return new Text(res, null);
    }

    public static Text of(int res, Object... args) {
        return new Text(res, args);
    }

    /** 交给 UI 层：这是唯一把 {@link Text} 变成人话的入口。 */
    public String render(Context ctx) {
        if (args.length == 0) {
            return ctx.getString(res);
        }
        // 参数本身也可能是 Text（「查询失败：%1$s」里的 %1$s 就是另一句话），
        // 递归渲掉再交给 getString，避免上层自己拼串
        Object[] flat = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            flat[i] = args[i] instanceof Text ? ((Text) args[i]).render(ctx) : args[i];
        }
        return ctx.getString(res, flat);
    }

    /** 诊断用（日志 / 异常 {@code getMessage()}）：不渲染成任何语言。 */
    @Override
    public String toString() {
        return "res#" + res + (args.length == 0 ? "" : " " + java.util.Arrays.toString(args));
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Text)) {
            return false;
        }
        Text t = (Text) o;
        return res == t.res && java.util.Arrays.equals(args, t.args);
    }

    @Override
    public int hashCode() {
        return res * 31 + java.util.Arrays.hashCode(args);
    }
}
