package com.jhola.proxy.dialer;

import okio.*;
import javax.net.ssl.X509TrustManager;

import com.jhola.proxy.AuthProvider;
import com.jhola.proxy.Context;

import java.io.IOException;
import java.net.Socket;
import java.net.InetAddress;

public class UpstreamServiceDialer implements NetworkDialer {
    private final String address;
    private final String tlsServerName;
    private final AuthProvider auth;
    private final NetworkDialer next;
    private final boolean hideSNI;
    private final X509TrustManager customTrustManager;

    public UpstreamServiceDialer(String address, String tlsServerName,
                      X509TrustManager customTrustManager, AuthProvider auth,
                      boolean hideSNI, NetworkDialer nextDialer) {
        this.address = address;
        this.tlsServerName = tlsServerName;
        this.customTrustManager = customTrustManager;
        this.auth = auth;
        this.hideSNI = hideSNI;
        this.next = nextDialer;

        System.out.println("DEBUG [ProxyDialer.ctor]: Created ProxyDialer:");
        System.out.println("DEBUG [ProxyDialer.ctor]:   address: " + address);
        System.out.println("DEBUG [ProxyDialer.ctor]:   tlsServerName: " + tlsServerName);
        System.out.println("DEBUG [ProxyDialer.ctor]:   hideSNI: " + hideSNI);
        System.out.println("DEBUG [ProxyDialer.ctor]:   auth null? " + (auth == null));
        System.out.println("DEBUG [ProxyDialer.ctor]:   customTrustManager null? " + (customTrustManager == null));
        System.out.println("DEBUG [ProxyDialer.ctor]:   next class: " + nextDialer.getClass().getName());
    }

    @Override
    public Socket dialContext(Context ctx, String network, String address)
            throws IOException {
        System.out.println("DEBUG [ProxyDialer.dialContext]: === BEGIN ===");
        System.out.println("DEBUG [ProxyDialer.dialContext]: network: " + network);
        System.out.println("DEBUG [ProxyDialer.dialContext]: address (target): " + address);
        System.out.println("DEBUG [ProxyDialer.dialContext]: this.address (fixed): " + this.address);
        System.out.println("DEBUG [ProxyDialer.dialContext]: tlsServerName: " + tlsServerName);

        if (!network.startsWith("tcp")) {
            throw new IOException(
                "Bad network specified for DialContext: only tcp is supported");
        }

        System.out.println("DEBUG [ProxyDialer.dialContext]: Calling next.dialContext to " +
            "establish base connection...");
        Socket conn = next.dialContext(ctx, "tcp", this.address);

        System.out.println("DEBUG [ProxyDialer.dialContext]: Base connection established.");
        System.out.println("DEBUG [ProxyDialer.dialContext]:   conn class: " + conn.getClass().getName());
        System.out.println("DEBUG [ProxyDialer.dialContext]:   conn connected: " + conn.isConnected());
        System.out.println("DEBUG [ProxyDialer.dialContext]:   conn remote: " + conn.getInetAddress() +
            ":" + conn.getPort());
        System.out.println("DEBUG [ProxyDialer.dialContext]:   conn is SSLSocket? " +
            (conn instanceof javax.net.ssl.SSLSocket));

        boolean shouldCreateTLS = tlsServerName != null && !tlsServerName.isEmpty() 
            && !(conn instanceof javax.net.ssl.SSLSocket);

        System.out.println("DEBUG [ProxyDialer.dialContext]: shouldCreateTLS: " + shouldCreateTLS);

        if (shouldCreateTLS) {
            System.out.println("DEBUG [ProxyDialer.dialContext]: Initiating TLS handshake " +
                "with SNI=" + tlsServerName + "...");
            try {
                conn = createTLSsocket(conn, tlsServerName);
                System.out.println("DEBUG [ProxyDialer.dialContext]: TLS handshake SUCCEEDED.");
                System.out.println("DEBUG [ProxyDialer.dialContext]:   TLS conn class: " +
                    conn.getClass().getName());
            } catch (IOException e) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: TLS handshake FAILED: " +
                    e.getMessage());
                System.out.println("DEBUG [ProxyDialer.dialContext]:   Exception class: " +
                    e.getClass().getName());
                e.printStackTrace(System.out);
                conn.close();
                throw e;
            }
        } else {
            System.out.println("DEBUG [ProxyDialer.dialContext]: Skipping TLS (no server name " +
                "or already SSL)");
        }

        OkioSocket wrapped = new OkioSocket(conn);

        try {
            BufferedSink sink = wrapped.sink();
            BufferedSource source = wrapped.source();

			String authValue = (auth != null) ? auth.get() : null;

			System.out.println("DEBUG [ProxyDialer.dialContext]: auth value: " + authValue);
			System.out.println("DEBUG [ProxyDialer.dialContext]: auth value empty? " + 
				(authValue == null || authValue.isEmpty()));

            String connectHeader = "CONNECT " + address + " HTTP/1.1\r\n" +
                                   "Host: " + address + "\r\n";
            if (authValue != null && !authValue.isEmpty()) {
                connectHeader += "Proxy-Authorization: " + authValue + "\r\n";
                System.out.println("DEBUG [ProxyDialer.dialContext]: Sending Proxy-Authorization header");
            } else {
                System.out.println("DEBUG [ProxyDialer.dialContext]: WARNING - No auth header being sent!");
            }

            System.out.println("DEBUG [ProxyDialer.dialContext]: Preparing CONNECT request " +
                "to proxy...");
            System.out.println("DEBUG [ProxyDialer.dialContext]: target address: " + address);
            System.out.println("DEBUG [ProxyDialer.dialContext]: auth provider null? " + (auth == null));
            System.out.println("DEBUG [ProxyDialer.dialContext]: auth value: " + authValue);
            System.out.println("DEBUG [ProxyDialer.dialContext]: auth value empty? " + 
                (authValue == null || authValue.isEmpty()));
            System.out.println("DEBUG [ProxyDialer.dialContext]: auth value length: " +
                (authValue != null ? authValue.length() : "N/A"));

            connectHeader += "\r\n";

            System.out.println("DEBUG [ProxyDialer.dialContext]: CONNECT request:");
            for (String line : connectHeader.split("\r\n")) {
                if (line.toLowerCase().startsWith("proxy-authorization:") && authValue != null) {
                    // Redact the actual auth value but show prefix
                    System.out.println("DEBUG [ProxyDialer.dialContext]:   " +
                        line.substring(0, Math.min(50, line.length())) + "...");
                } else {
                    System.out.println("DEBUG [ProxyDialer.dialContext]:   " + line);
                }
            }

            System.out.println("DEBUG [ProxyDialer.dialContext]: Writing CONNECT request...");
            sink.writeUtf8(connectHeader).flush();
            System.out.println("DEBUG [ProxyDialer.dialContext]: CONNECT request sent. " +
                "Reading response...");

            String statusLine = source.readUtf8Line();
            System.out.println("DEBUG [ProxyDialer.dialContext]: Response status line: " + statusLine);

            if (statusLine == null) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: *** NULL STATUS LINE - " +
                    "remote closed connection? ***");
                throw new IOException("Empty response from proxy");
            }

            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: Malformed status line parts: " +
                    java.util.Arrays.toString(parts));
                throw new IOException("Malformed status line: " + statusLine);
            }

            int statusCode;
            try {
                statusCode = Integer.parseInt(parts[1]);
            } catch (NumberFormatException nfe) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: Cannot parse status code from: " +
                    parts[1]);
                throw new IOException("Bad status code in: " + statusLine);
            }
            System.out.println("DEBUG [ProxyDialer.dialContext]: Status code: " + statusCode);

            String headerLine;
            int headerCount = 0;
            while ((headerLine = source.readUtf8Line()) != null && !headerLine.isEmpty()) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: Response header: " + headerLine);
                headerCount++;
            }
            System.out.println("DEBUG [ProxyDialer.dialContext]: Total response headers: " + headerCount);

            if (statusCode == 407) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: *** 407 PROXY AUTH REQUIRED ***");
                System.out.println("DEBUG [ProxyDialer.dialContext]:   Auth was sent: " +
                    (authValue != null));
                System.out.println("DEBUG [ProxyDialer.dialContext]:   Auth header length: " +
                    (authValue != null ? authValue.length() : "N/A"));
                System.out.println("DEBUG [ProxyDialer.dialContext]:   Auth scheme: " +
                    (authValue != null && authValue.startsWith("basic") ? "basic" :
                    (authValue != null ? authValue.substring(0, Math.min(10, authValue.length())) : "N/A")));
                throw new IOException("Proxy authentication required (407). " +
                    "Auth header sent: " + (authValue != null ? "yes, length=" + authValue.length() : "NO"));
            }

            if (statusCode == 403) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: *** 403 FORBIDDEN ***");
                throw new IOException("Forbidden by upstream proxy");
            }

            if (statusCode != 200) {
                System.out.println("DEBUG [ProxyDialer.dialContext]: *** UNEXPECTED STATUS: " +
                    statusCode + " ***");
                throw new IOException("Bad response from proxy: " + statusLine);
            }

            System.out.println("DEBUG [ProxyDialer.dialContext]: 200 OK - tunnel established. " +
                "Returning wrapped socket.");
            System.out.println("DEBUG [ProxyDialer.dialContext]: === END (success) ===");
            return wrapped;

        } catch (IOException e) {
            System.out.println("DEBUG [ProxyDialer.dialContext]: IOException during CONNECT: " +
                e.getMessage());
            System.out.println("DEBUG [ProxyDialer.dialContext]: Exception class: " +
                e.getClass().getName());
            e.printStackTrace(System.out);
            wrapped.close();
            throw e;
        }
    }

    @Override
    public Socket dial(String network, String address) throws IOException {
        return dialContext(Context.current(), network, address);
    }

    private Socket createTLSsocket(Socket conn, String serverName) throws IOException {
        System.out.println("DEBUG [ProxyDialer.createTLSsocket]: === BEGIN ===");
        System.out.println("DEBUG [ProxyDialer.createTLSsocket]: serverName: " + serverName);
        System.out.println("DEBUG [ProxyDialer.createTLSsocket]: conn class: " + conn.getClass().getName());
        System.out.println("DEBUG [ProxyDialer.createTLSsocket]: conn connected: " + conn.isConnected());
        System.out.println("DEBUG [ProxyDialer.createTLSsocket]: hideSNI: " + hideSNI);
        System.out.println("DEBUG [ProxyDialer.createTLSsocket]: Delegating to PlaintextDialer" +
            ".performTLSHandshake...");

        JholaPeerTlsDialer internalHandshaker = new JholaPeerTlsDialer(
            this.address, serverName, this.customTrustManager, this.hideSNI, null
        );

        Socket result;
        try {
            result = internalHandshaker.performTLSHandshake(conn, serverName);
            System.out.println("DEBUG [ProxyDialer.createTLSsocket]: TLS handshake returned " +
                "successfully.");
            System.out.println("DEBUG [ProxyDialer.createTLSsocket]: result class: " +
                result.getClass().getName());
        } catch (IOException e) {
            System.out.println("DEBUG [ProxyDialer.createTLSsocket]: TLS handshake FAILED: " +
                e.getMessage());
            e.printStackTrace(System.out);
            throw e;
        }

        System.out.println("DEBUG [ProxyDialer.createTLSsocket]: === END ===");
        return result;
    }

    private static class OkioSocket extends Socket {
        private final Socket delegate;
        private BufferedSource source;
        private BufferedSink sink;

        OkioSocket(Socket delegate) {
            this.delegate = delegate;
        }

        public BufferedSource source() throws IOException {
            if (source == null) {
                source = Okio.buffer(Okio.source(delegate.getInputStream()));
            }
            return source;
        }

        public BufferedSink sink() throws IOException {
            if (sink == null) {
                sink = Okio.buffer(Okio.sink(delegate.getOutputStream()));
            }
            return sink;
        }

        @Override
        public java.io.InputStream getInputStream() throws IOException {
            return delegate.getInputStream();
        }

        @Override
        public java.io.OutputStream getOutputStream() throws IOException {
            return delegate.getOutputStream();
        }

        @Override
        public void close() throws IOException {
            IOException ex = null;
            try { if (sink != null) sink.close(); } catch (IOException e) { ex = e; }
            try { if (source != null) source.close(); } catch (IOException e) { if (ex == null) ex = e; }
            try { delegate.close(); } catch (IOException e) { if (ex == null) ex = e; }
            if (ex != null) throw ex;
        }

        @Override public boolean isConnected() { return delegate.isConnected(); }
        @Override public InetAddress getInetAddress() { return delegate.getInetAddress(); }
        @Override public int getPort() { return delegate.getPort(); }
    }
}