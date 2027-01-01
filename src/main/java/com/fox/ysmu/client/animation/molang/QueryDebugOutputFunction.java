package com.fox.ysmu.client.animation.molang;

import java.util.ArrayDeque;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;
import com.fox.ysmu.expression.host.MolangExecutionFailures;

import software.bernie.geckolib3.core.molang.MolangActionPermission;

/**
 * {@code query.debug_output(arg1, arg2...)} 的 mclib 实现。
 *
 * <p>
 * YSM-wiki: molang/ref（1.2.0）—— 把参数拼起来输出到聊天框，仅在动画调试模式下有效。
 * 参数按出现顺序**直接拼接**（wiki 的例子把空格写在前一个字符串字面量里：
 * {@code q.debug_output('同步完成！参数为：', args[0], ' 和 ', args[1])}），字符串字面量与
 * 数字混用，格式化和限流都在 {@link MolangDebugOutput}。
 * </p>
 *
 * <p>
 * 返回值恒为 0：wiki 的自定义函数示例把它当语句用（{@code q.debug_output('喵');}），
 * 没有可依赖的语义。调试输出未开启时连字符串拼接都不做。
 * </p>
 */
public class QueryDebugOutputFunction extends Function {

    public QueryDebugOutputFunction(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 1;
    }

    @Override
    public double get() {
        if (!MolangActionPermission.isAllowed()) return 0.0d;
        try {
            if (!MolangDebugOutput.isEnabled()) {
                return 0.0d;
            }
            StringBuilder message = new StringBuilder();
            for (int i = 0; i < this.args.length; i++) {
                message.append(MolangDebugOutput.formatArg(getArg(i)));
            }
            MolangDebugOutput.emit(message.toString());
        } catch (Exception ignored) {
            MolangExecutionFailures.rethrowIfExtensionFailure(ignored);
            // 调试函数本身绝不能把表达式求值带崩。
        }
        return 0.0d;
    }

    // DebugOutputBuiltins.java:15-63. Nested output is local to one evaluation.
    private static final ThreadLocal<ArrayDeque<StringBuilder>> MESSAGES = ThreadLocal.withInitial(ArrayDeque::new);

    public static void clear() {
        MESSAGES.get()
            .clear();
    }

    public static final class Enabled extends Function {

        public Enabled(IValue[] values, String name) throws Exception {
            super(values, name);
        }

        @Override
        public int getRequiredArguments() {
            return 0;
        }

        @Override
        public double get() {
            return MolangDebugOutput.isEnabled() ? 1 : 0;
        }
    }

    public static final class Begin extends Function {

        public Begin(IValue[] values, String name) throws Exception {
            super(values, name);
        }

        @Override
        public int getRequiredArguments() {
            return 0;
        }

        @Override
        public double get() {
            if (MolangActionPermission.isAllowed() && MolangDebugOutput.isEnabled()) {
                MESSAGES.get()
                    .push(new StringBuilder());
            }
            return 0;
        }
    }

    public static final class Append extends Function {

        public Append(IValue[] values, String name) throws Exception {
            super(values, name);
        }

        @Override
        public int getRequiredArguments() {
            return 1;
        }

        @Override
        public double get() {
            if (!MolangActionPermission.isAllowed()) return 0;
            var message = MESSAGES.get()
                .peek();
            if (message != null) message.append(MolangDebugOutput.formatArg(getArg(0)));
            return 0;
        }
    }

    public static final class End extends Function {

        public End(IValue[] values, String name) throws Exception {
            super(values, name);
        }

        @Override
        public int getRequiredArguments() {
            return 0;
        }

        @Override
        public double get() {
            if (!MolangActionPermission.isAllowed()) return 0;
            var message = MESSAGES.get()
                .poll();
            if (message != null) MolangDebugOutput.emit(message.toString());
            return 0;
        }
    }
}
