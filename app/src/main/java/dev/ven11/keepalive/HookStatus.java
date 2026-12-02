package dev.ven11.keepalive;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 记录每个关键 Hook 点在当前进程中的挂载自检状态。
 */
final class HookStatus {

    private static final Map<String, Boolean> STATUS = new LinkedHashMap<>();

    private HookStatus() {
    }

    static synchronized void check(String key, boolean ok) {
        STATUS.put(key, ok ? Boolean.TRUE : Boolean.FALSE);
    }

    static synchronized String summary() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Boolean> e : STATUS.entrySet()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e.getKey())
                    .append('=')
                    .append(Boolean.TRUE.equals(e.getValue()) ? "OK" : "MISS");
        }
        return sb.toString();
    }
}
