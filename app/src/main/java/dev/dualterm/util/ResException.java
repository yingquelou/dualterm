package dev.dualterm.util;

import android.content.Context;

import dev.dualterm.R;

import java.io.IOException;

/**
 * 带文案资源的 {@link IOException}：深层逻辑（解包 / 导入 / 拉取）只报「哪一句、带什么参数」，
 * 不拼人话。
 *
 * <p>为什么不用 {@code ctx.getString(...)} 直接抛：解包与拉取里的纯函数要在桌面回归里跑，
 * 一旦它们拿 Context 就测不动了（见第 36 节）。
 *
 * <p>{@link #getMessage()} 故意返回诊断串而不是文案——它只进日志；给人看的那一句由
 * {@link #render(Context)} 现算，语言跟着系统走。
 */
public class ResException extends IOException {

    /** 要显示的那句话。 */
    public final Text text;

    public ResException(Text text) {
        super(text == null ? "res#0" : text.toString());
        this.text = text == null ? Text.of(0) : text;
    }

    public ResException(Text text, Throwable cause) {
        super(text == null ? "res#0" : text.toString(), cause);
        this.text = text == null ? Text.of(0) : text;
    }

    /** 渲染成当前语言。UI 与异常展示统一走这里。 */
    public String render(Context ctx) {
        return text.res == 0 ? getMessage() : text.render(ctx);
    }

    /**
     * 全仓唯一的「把异常变成一句话」的入口（第 36 节：取串只有一条路）。
     *
     * <p>带资源码的异常按当前语言渲染；普通异常回退到它自己的 message，
     * 那是 JDK / 系统给的技术串，本来就没有语言之分。
     */
    public static String describe(Context ctx, Throwable t) {
        if (t == null) {
            return ctx.getString(R.string.err_unknown);
        }
        if (t instanceof ResException) {
            return ((ResException) t).render(ctx);
        }
        String msg = t.getMessage();
        return (msg == null || msg.isEmpty()) ? t.toString() : msg;
    }
}
