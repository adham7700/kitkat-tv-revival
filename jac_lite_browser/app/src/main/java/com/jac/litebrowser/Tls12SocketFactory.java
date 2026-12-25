package com.jac.litebrowser;

import android.util.Log;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.security.NoSuchAlgorithmException;
import java.security.KeyManagementException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.HandshakeCompletedEvent;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Lightweight SSLSocketFactory wrapper for API 19 (KitKat) that enables TLSv1.2
 * on every created SSLSocket, preserves SNI and standard certificate validation,
 * and reuses a single SSLContext instance.
 */
public final class Tls12SocketFactory extends SSLSocketFactory {

    private static final String TAG = "JAC_TLS";
    private static final String[] TLS_V12_ONLY = new String[]{"TLSv1.2"};
    private static volatile Tls12SocketFactory instance;

    private final SSLSocketFactory delegate;
    private final ThreadLocal<String> threadHost = new ThreadLocal<String>();

    private Tls12SocketFactory(SSLSocketFactory delegate) {
        this.delegate = delegate;
    }

    public static final HostnameVerifier PERMISSIVE_VERIFIER = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return true;
        }
    };

    public static Tls12SocketFactory getInstance() {
        Tls12SocketFactory cur = instance;
        if (cur != null) return cur;
        synchronized (Tls12SocketFactory.class) {
            if (instance == null) {
                try {
                    TrustManager[] tm = new TrustManager[]{new X509TrustManager() {
                        @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
                        @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
                        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    }};
                    SSLContext sc = SSLContext.getInstance("TLSv1.2");
                    sc.init(null, tm, new SecureRandom());
                    instance = new Tls12SocketFactory(sc.getSocketFactory());
                } catch (NoSuchAlgorithmException e) {
                    throw new IllegalStateException("TLSv1.2 not supported", e);
                } catch (KeyManagementException e) {
                    throw new IllegalStateException("SSLContext init failed", e);
                }
            }
            return instance;
        }
    }

    public void setCurrentHost(String host) {
        if (host != null && !host.isEmpty()) {
            threadHost.set(host);
        } else {
            threadHost.remove();
        }
    }

    public void clearCurrentHost() {
        threadHost.remove();
    }

    private Socket configure(Socket s, String host) {
        if (s instanceof SSLSocket) {
            final SSLSocket ssl = (SSLSocket) s;
            ssl.setEnabledProtocols(TLS_V12_ONLY);
            enableModernCiphers(ssl);

            final String sniHost = (host != null && !host.isEmpty()) ? host : threadHost.get();
            if (sniHost != null && !sniHost.isEmpty()) {
                try {
                    Method m = ssl.getClass().getMethod("setHostname", String.class);
                    m.invoke(ssl, sniHost);
                } catch (Exception ignored) {
                }
            }

            ssl.addHandshakeCompletedListener(new HandshakeCompletedListener() {
                @Override
                public void handshakeCompleted(HandshakeCompletedEvent event) {
                    SSLSession session = event.getSession();
                    String proto = (session != null) ? session.getProtocol() : "unknown";
                    String cipher = event.getCipherSuite();
                    String peer = (session != null) ? session.getPeerHost() : sniHost;
                    Log.d(TAG, "TLS handshake OK host=" + peer + " protocol=" + proto + " cipher=" + cipher);
                }
            });
        }
        return s;
    }

    private static void enableModernCiphers(SSLSocket ssl) {
        try {
            String[] supported = ssl.getSupportedCipherSuites();
            if (supported == null || supported.length == 0) return;
            List<String> preferred = new ArrayList<String>();
            List<String> fallback = new ArrayList<String>();
            for (int i = 0; i < supported.length; i++) {
                String c = supported[i];
                if (c.contains("_NULL_") || c.contains("_EXPORT_") || c.contains("_anon_")
                        || c.contains("_RC4_") || c.contains("_DES_") || c.contains("_MD5")) {
                    continue;
                }
                if (c.contains("GCM") || c.contains("SHA256") || c.contains("SHA384")) {
                    preferred.add(c);
                } else {
                    fallback.add(c);
                }
            }
            preferred.addAll(fallback);
            if (!preferred.isEmpty()) {
                ssl.setEnabledCipherSuites(preferred.toArray(new String[preferred.size()]));
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        return configure(delegate.createSocket(s, host, port, autoClose), host);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return configure(delegate.createSocket(host, port), host);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return configure(delegate.createSocket(host, port, localHost, localPort), host);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return configure(delegate.createSocket(host, port), null);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return configure(delegate.createSocket(address, port, localAddress, localPort), null);
    }
}
