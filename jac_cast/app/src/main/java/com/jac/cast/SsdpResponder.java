package com.jac.cast;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class SsdpResponder {
    private static final String MCAST_IP = "239.255.255.250";
    private static final int MCAST_PORT = 1900;

    private final String localIp;
    private final int httpPort;
    private final String udn;
    private final NetworkInterface netIf;
    private final DlnaHttpServer.Listener log;

    private volatile boolean running = false;
    private MulticastSocket mcastSocket;
    private DatagramSocket replySocket;
    private Thread announceThread;
    private ScheduledExecutorService replyScheduler;

    private static final String[] SEARCH_TARGETS = {
            "upnp:rootdevice",
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:service:AVTransport:1",
            "urn:schemas-upnp-org:service:ConnectionManager:1",
            "urn:schemas-upnp-org:service:RenderingControl:1"
    };

    public SsdpResponder(String localIp, int httpPort, String udn, NetworkInterface netIf, DlnaHttpServer.Listener log) {
        this.localIp = localIp;
        this.httpPort = httpPort;
        this.udn = udn;
        this.netIf = netIf;
        this.log = log;
    }

    public static String httpDate() {
        SimpleDateFormat sdf = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("GMT"));
        return sdf.format(new Date());
    }

    public void start() {
        if (running) return;
        running = true;

        try {
            replySocket = new DatagramSocket();
        } catch (Exception ignored) {
        }
        replyScheduler = Executors.newSingleThreadScheduledExecutor();

        new Thread(new Runnable() {
            @Override
            public void run() {
                listenLoop();
            }
        }, "SSDP-Listen").start();

        announceThread = new Thread(new Runnable() {
            @Override
            public void run() {
                announceLoop();
            }
        }, "SSDP-Notify");
        announceThread.start();
    }

    public void stop() {
        if (!running) return;
        running = false;
        Thread bye = new Thread(new Runnable() {
            @Override
            public void run() {
                sendNotifyBatch("ssdp:byebye");
            }
        }, "SSDP-Bye");
        bye.start();
        try {
            bye.join(400);
        } catch (InterruptedException ignored) {
        }
        if (mcastSocket != null) {
            try {
                mcastSocket.close();
            } catch (Exception ignored) {
            }
            mcastSocket = null;
        }
        if (replySocket != null) {
            try {
                replySocket.close();
            } catch (Exception ignored) {
            }
            replySocket = null;
        }
        if (announceThread != null) {
            announceThread.interrupt();
            announceThread = null;
        }
        if (replyScheduler != null) {
            replyScheduler.shutdownNow();
            replyScheduler = null;
        }
    }

    private void listenLoop() {
        while (running) {
            MulticastSocket s = null;
            try {
                InetAddress group = InetAddress.getByName(MCAST_IP);
                s = new MulticastSocket(null);
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(MCAST_PORT));
                if (netIf != null) {
                    s.setNetworkInterface(netIf);
                    s.joinGroup(new InetSocketAddress(group, MCAST_PORT), netIf);
                } else {
                    s.joinGroup(group);
                }
                mcastSocket = s;
                log.onLog("SSDP listening on 239.255.255.250:1900");
                byte[] buf = new byte[2048];
                while (running) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    s.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                    if (msg.startsWith("M-SEARCH")) {
                        handleSearch(msg, pkt.getAddress(), pkt.getPort());
                    }
                }
            } catch (Exception e) {
                if (running) log.onLog("SSDP error: " + e.getMessage() + " (retry in 3s)");
            } finally {
                if (s != null) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            if (running) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private void handleSearch(String msg, final InetAddress addr, final int port) {
        String st = "";
        int mx = 1;
        for (String line : msg.split("\r\n")) {
            String upper = line.toUpperCase(Locale.US);
            if (upper.startsWith("ST:")) {
                st = line.substring(3).trim();
            } else if (upper.startsWith("MX:")) {
                try {
                    mx = Math.max(1, Math.min(5, Integer.parseInt(line.substring(3).trim())));
                } catch (Exception ignored) {
                }
            }
        }

        final String targetSt = st;
        long delayMs = (long) (Math.random() * mx * 200);
        ScheduledExecutorService sched = replyScheduler;
        if (sched == null || sched.isShutdown()) return;

        try {
            sched.schedule(new Runnable() {
                @Override
                public void run() {
                    if (!running) return;
                    if ("ssdp:all".equalsIgnoreCase(targetSt)) {
                        for (String target : SEARCH_TARGETS) {
                            sendResponse(target, addr, port);
                        }
                        sendResponse("uuid:" + udn, addr, port);
                    } else if (targetSt.equalsIgnoreCase("uuid:" + udn)) {
                        sendResponse(targetSt, addr, port);
                    } else {
                        for (String target : SEARCH_TARGETS) {
                            if (target.equalsIgnoreCase(targetSt)) {
                                sendResponse(target, addr, port);
                                break;
                            }
                        }
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    private synchronized void sendResponse(String st, InetAddress addr, int port) {
        DatagramSocket rs = replySocket;
        if (rs == null || rs.isClosed()) return;
        String usn = st.equals("uuid:" + udn) ? ("uuid:" + udn) : ("uuid:" + udn + "::" + st);
        String resp = "HTTP/1.1 200 OK\r\n"
                + "CACHE-CONTROL: max-age=1800\r\n"
                + "DATE: " + httpDate() + "\r\n"
                + "EXT:\r\n"
                + "LOCATION: http://" + localIp + ":" + httpPort + "/description.xml\r\n"
                + "SERVER: Linux/3.7 UPnP/1.1 JACCast/1.0\r\n"
                + "ST: " + st + "\r\n"
                + "USN: " + usn + "\r\n\r\n";
        try {
            byte[] data = resp.getBytes("UTF-8");
            rs.send(new DatagramPacket(data, data.length, addr, port));
        } catch (Exception ignored) {
        }
    }

    private void announceLoop() {
        for (int i = 0; i < 3 && running; i++) {
            sendNotifyBatch("ssdp:alive");
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
        }
        while (running) {
            try {
                Thread.sleep(25000);
                if (running) sendNotifyBatch("ssdp:alive");
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void sendNotifyBatch(String nts) {
        DatagramSocket ds = null;
        try {
            InetAddress group = InetAddress.getByName(MCAST_IP);
            if (netIf != null) {
                MulticastSocket ms = new MulticastSocket();
                ms.setNetworkInterface(netIf);
                ds = ms;
            } else {
                ds = new DatagramSocket();
            }
            for (String nt : SEARCH_TARGETS) {
                sendNotifyPacket(ds, group, nt, "uuid:" + udn + "::" + nt, nts);
            }
            sendNotifyPacket(ds, group, "uuid:" + udn, "uuid:" + udn, nts);
        } catch (Exception ignored) {
        } finally {
            if (ds != null) {
                try {
                    ds.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void sendNotifyPacket(DatagramSocket ds, InetAddress group, String nt, String usn, String nts) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("NOTIFY * HTTP/1.1\r\n");
            sb.append("HOST: 239.255.255.250:1900\r\n");
            if ("ssdp:alive".equals(nts)) {
                sb.append("CACHE-CONTROL: max-age=1800\r\n");
                sb.append("LOCATION: http://").append(localIp).append(":").append(httpPort).append("/description.xml\r\n");
            }
            sb.append("NT: ").append(nt).append("\r\n");
            sb.append("NTS: ").append(nts).append("\r\n");
            if ("ssdp:alive".equals(nts)) {
                sb.append("SERVER: Linux/3.7 UPnP/1.1 JACCast/1.0\r\n");
            }
            sb.append("USN: ").append(usn).append("\r\n\r\n");
            byte[] data = sb.toString().getBytes("UTF-8");
            ds.send(new DatagramPacket(data, data.length, group, MCAST_PORT));
        } catch (Exception ignored) {
        }
    }
}
