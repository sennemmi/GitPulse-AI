package cn.hhu.sen.agentsproj.config;

import org.slf4j.MDC;

import java.util.Map;
import java.util.function.Supplier;

public final class TaskMdc {
    private TaskMdc() {
    }

    public static <T> T withContext(Map<String, String> context, Supplier<T> action) {
        var previous = MDC.getCopyOfContextMap();
        set(context);
        try {
            return action.get();
        } finally {
            set(previous);
        }
    }

    private static void set(Map<String, String> context) {
        if (context == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(context);
        }
    }
}
