// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Network;
import android.net.LinkProperties;
import android.net.LinkAddress;
import android.net.RouteInfo;
import android.os.Build;
import java.net.Inet4Address;
import java.net.Inet6Address;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;

/** Android reports its own capabilities. Only idroid-installd can supply the guest checks. */
final class NetworkCheck {
    // 主线程管理同一次检查。重新打开对话框只订阅现有任务，不再发出网络请求。
    private static NetworkCheck current;
    private final Device device;
    private final ArrayList<WeakReference<AlertDialog>> dialogs = new ArrayList<>();
    private String unseen;

    private NetworkCheck(Device device) { this.device = device; }

    private static String androidNetwork(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) return c.getString(R.string.net_unknown);
            NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (caps == null) return c.getString(R.string.net_offline);
            return c.getString(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ? R.string.net_validated : R.string.net_unverified)
                    + (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? " · VPN" : "");
        } catch (RuntimeException e) {
            return c.getString(R.string.net_unknown);
        }
    }

    private static String host(Context c) {
        return c.getString(R.string.net_host, androidNetwork(c)) + "\n\n";
    }

    // Report only capabilities and counts, never addresses, network names or DNS hostnames.
    private static String snapshot(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) return "host=unknown";
            Network network = cm.getActiveNetwork();
            if (network == null) return "host=offline";
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            LinkProperties link = cm.getLinkProperties(network);
            StringBuilder out = new StringBuilder();
            if (caps != null) {
                out.append("wifi=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                   .append(" cellular=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
                   .append(" vpn=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                   .append(" ethernet=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                   .append(" internet=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                   .append(" validated=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                   .append(" captive=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL));
            } else out.append("capabilities=unknown");
            if (link == null) return out.append("\nlink=unknown").toString();
            int v4 = 0, v6 = 0, dns4 = 0, dns6 = 0;
            boolean route4 = false, route6 = false;
            for (LinkAddress address : link.getLinkAddresses()) {
                if (address.getAddress() instanceof Inet4Address) v4++;
                else if (address.getAddress() instanceof Inet6Address) v6++;
            }
            for (RouteInfo route : link.getRoutes()) {
                if (!route.isDefaultRoute()) continue;
                if (route.getDestination().getAddress() instanceof Inet4Address) route4 = true;
                else if (route.getDestination().getAddress() instanceof Inet6Address) route6 = true;
            }
            for (java.net.InetAddress address : link.getDnsServers()) {
                if (address instanceof Inet4Address) dns4++;
                else if (address instanceof Inet6Address) dns6++;
            }
            out.append("\naddresses_v4=").append(v4).append(" addresses_v6=").append(v6)
               .append(" default_v4=").append(route4).append(" default_v6=").append(route6)
               .append(" dns_v4=").append(dns4).append(" dns_v6=").append(dns6);
            if (Build.VERSION.SDK_INT >= 28)
                out.append(" private_dns_active=").append(link.isPrivateDnsActive())
                   .append(" private_dns_hostname_present=").append(link.getPrivateDnsServerName() != null);
            if (!network.equals(cm.getActiveNetwork())) out.append("\nnetwork_changed_during_snapshot=true");
            return out.toString();
        } catch (RuntimeException e) {
            return "host=unknown";
        }
    }

    private static void copy(Context c, String message) {
        ClipboardManager clipboard = c.getSystemService(ClipboardManager.class);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("iDroid network diagnostics", message));
    }

    static void show(Activity a, Device device) {
        if (current != null && current.unseen == null) {
            current.observe(a);
            return;
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(a).setTitle(R.string.net_check)
                .setNegativeButton(android.R.string.cancel, null);
        if (current != null && current.device == device) {
            String previous = current.unseen;
            dialog.setMessage(a.getString(R.string.net_previous, previous))
                    .setNeutralButton(R.string.net_copy_report, (d, w) -> copy(a, previous)).show();
            current = null;
            return;
        }
        if (!device.installed(a)) {
            dialog.setMessage(host(a) + a.getString(R.string.net_not_running)).show();
            return;
        }
        dialog.setMessage(host(a) + a.getString(R.string.net_consent, device.system))
                .setPositiveButton(R.string.net_run, (d, w) -> run(a, device)).show();
    }

    private void observe(Activity a) {
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle(R.string.net_check)
                .setMessage(host(a) + a.getString(R.string.net_in_progress, device.system))
                .setNeutralButton(R.string.net_copy_report, null)
                .setPositiveButton(android.R.string.ok, null).show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
        dialog.setOwnerActivity(a);
        dialogs.add(new WeakReference<>(dialog));
    }

    private static void run(Activity a, Device device) {
        if (current != null && current.unseen == null) {
            current.observe(a);
            return;
        }
        current = new NetworkCheck(device);
        current.observe(a);
        current.start(a.getApplicationContext());
    }

    private void start(Context app) {
        new Thread(() -> {
            String before = snapshot(app);
            long started = SystemClock.elapsedRealtime();
            String result;
            try {
                result = check(app, device);
            } catch (IOException | ErrnoException | RuntimeException e) {
                result = app.getString(R.string.net_unavailable);
            }
            String after = snapshot(app);
            long elapsed = SystemClock.elapsedRealtime() - started;
            String message = host(app) + result + NetworkReport.hostDetails(before, after, elapsed);
            new Handler(Looper.getMainLooper()).post(() -> finish(message));
        }, "guest network check").start();
    }

    private void finish(String message) {
        boolean shown = false;
        for (WeakReference<AlertDialog> ref : dialogs) {
            AlertDialog dialog = ref.get();
            if (dialog == null || !dialog.isShowing()) continue;
            Activity a = dialog.getOwnerActivity();
            if (a == null || a.isDestroyed() || a.isFinishing()) continue;
            dialog.setMessage(message);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(true);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> copy(a, message));
            shown = true;
        }
        dialogs.clear();
        if (shown) current = null;
        else unseen = message;
    }

    private static String check(Context c, Device device) throws IOException, ErrnoException {
        if (Device.current(c) != device || !device.ios() || !device.installed(c))
            return c.getString(R.string.net_not_running);
        // 只读取本次独占创建的文件描述符，旧进程的迟到结果无法写入下一次检查。
        File file = new File(device.home(c), "network-check.report");
        Files.deleteIfExists(file.toPath());
        FileDescriptor fd = Os.open(file.getPath(), OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW
                | OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0600);
        try {
            if (!Installer.checkNetwork(c, device)) return c.getString(R.string.net_not_running);
            long deadline = SystemClock.elapsedRealtime() + 22000;
            byte[] codes = new byte[3];
            int n = 0;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (Device.current(c) != device) return c.getString(R.string.net_unavailable);
                int bytes = Os.read(fd, codes, n, codes.length - n);
                if (bytes > 0) n += bytes;
                if (NetworkReport.complete(codes, n)) break;
                SystemClock.sleep(150);
            }
            return report(c, device.system, new String(codes, 0, n, StandardCharsets.US_ASCII));
        } finally {
            try { Os.close(fd); } finally { Files.deleteIfExists(file.toPath()); }
        }
    }

    private static String report(Context c, String system, String codes) {
        if ("B".equals(codes)) return c.getString(R.string.net_busy, system);
        String stages = NetworkReport.stages(codes);
        if (stages == null) return c.getString(R.string.net_unavailable);
        return c.getString(R.string.net_report, system, status(c, stages.charAt(0)),
                status(c, stages.charAt(1)), status(c, stages.charAt(2)));
    }

    private static String status(Context c, char code) {
        switch (code) {
            case '+': return c.getString(R.string.net_ok);
            case '-': return c.getString(R.string.net_failed);
            case 'H': return c.getString(R.string.net_http);
            case 'S': return c.getString(R.string.net_tls);
            case 'T': return c.getString(R.string.net_timeout);
            default: return c.getString(R.string.net_skipped);
        }
    }
}
