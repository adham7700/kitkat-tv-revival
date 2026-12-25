package com.jac.cast;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.UUID;

public final class NetworkUtils {
    private static final String PREFS = "jac_cast_prefs";
    private static final String KEY_UDN = "device_udn";

    public static final class ActiveNet {
        public final String ip;
        public final String ifaceName;
        public final NetworkInterface netIf;

        public ActiveNet(String ip, String ifaceName, NetworkInterface netIf) {
            this.ip = ip;
            this.ifaceName = ifaceName;
            this.netIf = netIf;
        }
    }

    private NetworkUtils() {}

    public static String getOrCreateUdn(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String udn = sp.getString(KEY_UDN, null);
        if (udn == null || udn.isEmpty()) {
            udn = UUID.randomUUID().toString();
            sp.edit().putString(KEY_UDN, udn).apply();
        }
        return udn;
    }

    public static ActiveNet findActiveNetwork() {
        ActiveNet fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (name != null && (name.startsWith("wlan") || name.startsWith("eth"))) {
                            return new ActiveNet(ip, name, ni);
                        }
                        if (fallback == null) {
                            fallback = new ActiveNet(ip, name != null ? name : "net", ni);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }
}
