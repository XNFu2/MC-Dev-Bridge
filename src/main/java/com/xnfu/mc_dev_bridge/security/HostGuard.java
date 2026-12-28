package com.xnfu.mc_dev_bridge.security;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Matches literal loopback authorities without performing a DNS lookup. */
public final class HostGuard {
    private static final Pattern LOOPBACK = Pattern.compile(
            "(?:127\\.0\\.0\\.1|localhost|\\[::1])(?::([1-9][0-9]{0,4}))?", Pattern.CASE_INSENSITIVE);

    private HostGuard() {
    }

    /** Syntax-only check for callers which do not have an HTTP listener. */
    public static boolean isAllowedHost(String hostHeader) {
        return portOf(hostHeader) > 0;
    }

    public static boolean isAllowedHost(String hostHeader, int localPort) {
        return localPort > 0 && portOf(hostHeader) == localPort;
    }

    private static int portOf(String hostHeader) {
        if (hostHeader == null) {
            return -1;
        }
        Matcher matcher = LOOPBACK.matcher(hostHeader);
        if (!matcher.matches()) {
            return -1;
        }
        int port = matcher.group(1) == null ? 80 : Integer.parseInt(matcher.group(1));
        return port <= 65535 ? port : -1;
    }
}
