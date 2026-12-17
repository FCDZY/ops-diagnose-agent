package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.dto.ToolInvocation;

import java.util.ArrayList;
import java.util.List;

/**
 * 用 ThreadLocal 收集"本次请求、本线程"发生的工具调用（耗时与成败）。
 *
 * <p>Spring AI 2.0 的 ToolCallingManager 负责执行工具，我们没法在 FcAgent 的循环里逐个拿到
 * 每次工具调用的耗时，所以让 OpsToolCallback 在执行时记一笔，循环结束后 drain 出来组装 trace。
 * 工具执行是同步的，ThreadLocal 足够；每次请求 start/drain 配对，避免线程池复用导致串数据。
 */
public final class ToolInvocationRecorder {

    private static final ThreadLocal<List<ToolInvocation>> CURRENT = new ThreadLocal<>();

    private ToolInvocationRecorder() {
    }

    public static void start() {
        CURRENT.set(new ArrayList<>());
    }

    static void record(String name, long costMs, boolean success) {
        List<ToolInvocation> list = CURRENT.get();
        if (list != null) {
            list.add(new ToolInvocation(name, costMs, success));
        }
    }

    /** 取出并清理，避免线程池复用导致串数据 */
    public static List<ToolInvocation> drain() {
        List<ToolInvocation> list = CURRENT.get();
        if (list == null) {
            return List.of();
        }
        List<ToolInvocation> copy = List.copyOf(list);
        CURRENT.remove();
        return copy;
    }
}
