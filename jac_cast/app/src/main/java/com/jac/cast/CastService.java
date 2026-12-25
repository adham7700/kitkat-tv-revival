package com.jac.cast;

import android.app.Notification;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;

import java.util.LinkedList;

public class CastService extends Service implements DlnaHttpServer.Listener {
    public static final String ACTION_STOP_SERVICE = "com.jac.cast.STOP_SERVICE";
    private static final int PREFERRED_PORT = 49152;
    private static final String DEVICE_NAME = "JAC 55 TV";
    private static final int NOTIF_ID = 1901;

    public interface UiListener {
        void onServiceUpdated();
    }

    public class LocalBinder extends Binder {
        public CastService getService() {
            return CastService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler h = new Handler();
    private final LinkedList<String> logs = new LinkedList<String>();

    private PlaybackController playback;
    private String udn;
    private DlnaHttpServer httpServer;
    private SsdpResponder ssdp;
    private WifiManager.MulticastLock mcastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock cpuLock;

    private volatile UiListener uiListener;
    private volatile boolean serverOnline = false;
    private volatile String activeIp = "";
    private volatile String activeIface = "";
    private volatile int boundPort = PREFERRED_PORT;

    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            if (!serverOnline) restartNetworkStack();
            if (!serverOnline) h.postDelayed(this, 10000);
        }
    };

    private final BroadcastReceiver netReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            restartNetworkStack();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        udn = NetworkUtils.getOrCreateUdn(this);
        playback = new PlaybackController(this);
        playback.setStateListener(new Runnable() {
            @Override
            public void run() {
                updateCpuWakeLock();
                DlnaHttpServer s = httpServer;
                if (s != null) s.fireAvtEvent();
                notifyUi();
            }
        });

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jac_cast:play");
            cpuLock.setReferenceCounted(false);
        }

        Notification.Builder nb = new Notification.Builder(this)
                .setContentTitle("JAC Cast")
                .setContentText("Listening as " + DEVICE_NAME)
                .setSmallIcon(android.R.drawable.ic_menu_share);
        startForeground(NOTIF_ID, nb.build());

        registerReceiver(netReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        restartNetworkStack();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP_SERVICE.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setUiListener(UiListener l) {
        uiListener = l;
    }

    public PlaybackController getPlayback() {
        return playback;
    }

    public void fireRcsEvent() {
        DlnaHttpServer s = httpServer;
        if (s != null) s.fireRcsEvent();
    }

    public String getDeviceName() {
        return DEVICE_NAME;
    }

    public String getActiveIp() {
        return activeIp;
    }

    public String getActiveIface() {
        return activeIface;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public boolean isServerOnline() {
        return serverOnline;
    }

    public synchronized String getRecentLogsText() {
        StringBuilder sb = new StringBuilder();
        for (String s : logs) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(s);
        }
        return sb.toString();
    }

    @Override
    public void onLog(String msg) {
        android.util.Log.d("JAC_CAST", msg);
        synchronized (this) {
            logs.add(msg);
            while (logs.size() > 8) logs.removeFirst();
        }
        notifyUi();
    }

    private void notifyUi() {
        UiListener l = uiListener;
        if (l != null) l.onServiceUpdated();
    }

    private void updateCpuWakeLock() {
        if (cpuLock == null) return;
        PlaybackController.State st = playback.getState();
        boolean active = (st == PlaybackController.State.PLAYING_BUILTIN
                || st == PlaybackController.State.TRANSITIONING
                || st == PlaybackController.State.MIRRORING_MJPEG
                || st == PlaybackController.State.MIRRORING_H264);
        if (active && !cpuLock.isHeld()) {
            cpuLock.acquire();
        } else if (!active && cpuLock.isHeld()) {
            cpuLock.release();
        }
    }

    private synchronized void restartNetworkStack() {
        NetworkUtils.ActiveNet net = NetworkUtils.findActiveNetwork();
        if (net == null) {
            stopNetworkStack();
            activeIp = "";
            activeIface = "";
            onLog("Waiting for network...");
            h.removeCallbacks(retry);
            h.postDelayed(retry, 10000);
            return;
        }
        if (serverOnline && net.ip.equals(activeIp)) return;

        stopNetworkStack();
        activeIp = net.ip;
        activeIface = net.ifaceName;

        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && net.ifaceName.startsWith("wlan")) {
                mcastLock = wm.createMulticastLock("jac_cast_ssdp");
                mcastLock.setReferenceCounted(false);
                mcastLock.acquire();

                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "jac_cast");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }

            httpServer = new DlnaHttpServer(PREFERRED_PORT, udn, DEVICE_NAME, playback, this);
            httpServer.start();
            boundPort = httpServer.getBoundPort();

            ssdp = new SsdpResponder(activeIp, boundPort, udn, net.netIf, this);
            ssdp.start();

            serverOnline = true;
            h.removeCallbacks(retry);
            onLog("Online: " + activeIp + ":" + boundPort);
        } catch (Exception e) {
            onLog("Network start failed: " + e.getMessage());
            stopNetworkStack();
            h.removeCallbacks(retry);
            h.postDelayed(retry, 10000);
        }
        notifyUi();
    }

    private void stopNetworkStack() {
        serverOnline = false;
        if (ssdp != null) {
            ssdp.stop();
            ssdp = null;
        }
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
        if (mcastLock != null && mcastLock.isHeld()) {
            try { mcastLock.release(); } catch (Exception ignored) {}
            mcastLock = null;
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            try { wifiLock.release(); } catch (Exception ignored) {}
            wifiLock = null;
        }
    }

    @Override
    public void onDestroy() {
        h.removeCallbacks(retry);
        try { unregisterReceiver(netReceiver); } catch (Exception ignored) {}
        stopNetworkStack();
        if (cpuLock != null && cpuLock.isHeld()) {
            try { cpuLock.release(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }
}
