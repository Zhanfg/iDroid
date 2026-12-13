// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class NetworkReportTest {
    private static void check(String raw, boolean done, String expected) {
        byte[] bytes = raw.getBytes(StandardCharsets.US_ASCII);
        if (NetworkReport.complete(bytes, bytes.length) != done ||
                !Objects.equals(NetworkReport.stages(raw), expected)) throw new AssertionError(raw);
    }

    public static void main(String[] args) {
        check("", false, null);
        check("B", true, null);
        check("+", false, "+T?");
        check("++", false, "++T");
        check("+-", true, "+-?");
        check("-T", true, "-T?");
        for (String result : new String[]{"+++", "-++", "++-", "++H", "++T", "++S"})
            check(result, true, result);
        for (String invalid : new String[]{"+-+", "+T+", "++X", "123"})
            check(invalid, true, null);
        String same = NetworkReport.hostDetails("wifi=true", "wifi=true", 12);
        if (!same.contains("observed_host_state_changed=false") || !same.endsWith("elapsed_ms=12"))
            throw new AssertionError(same);
        String changed = NetworkReport.hostDetails("wifi=true", "vpn=true", 34);
        if (!changed.contains("observed_host_state_changed=true") || !changed.contains("Host after:\nvpn=true"))
            throw new AssertionError(changed);
        System.out.println("Guest network reports passed");
    }
}
