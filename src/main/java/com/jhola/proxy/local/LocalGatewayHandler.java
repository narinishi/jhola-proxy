package com.jhola.proxy.local;

import com.jhola.proxy.connection.dns.*;
import com.jhola.proxy.dialer.NetworkDialer;
import com.jhola.proxy.local.util.*;
import com.sun.net.httpserver.*;
import okio.*;

import java.io.*;
import java.lang.reflect.Field;
import java.net.Socket;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class LocalGatewayHandler implements HttpHandler {
    private final CondLogger logger;
    private final NetworkDialer dialer;
    private final com.jhola.proxy.AuthProvider authProvider;
    private final DnsResolver resolver;
    private final NetworkDialer requestDialer;

    private static final String[] HOP_HEADERS = {
        "Connection", "Keep-Alive", "Proxy-Authenticate",
        "Proxy-Connection", "Te", "Trailers", "Transfer-Encoding", "Upgrade"
    };

    private static final int DIAL_TIMEOUT_MS = 10_000;
    private static final int UPSTREAM_READ_TIMEOUT_MS = 30_000;

    // Chunk size for streaming reads
    private static final int STREAM_CHUNK_SIZE = 8 * 1024;

    public LocalGatewayHandler(NetworkDialer dialer, NetworkDialer requestDialer,
                        com.jhola.proxy.AuthProvider auth, DnsResolver resolver,
                        CondLogger logger) {
        this.dialer = dialer;
        this.requestDialer = requestDialer;
        this.authProvider = auth;
        this.resolver = resolver;
        this.logger = logger;

        System.out.println("DEBUG [ProxyHandler.ctor]: Created ProxyHandler:");
        System.out.println("DEBUG [ProxyHandler.ctor]:   dialer class: " +
            dialer.getClass().getName());
        System.out.println("DEBUG [ProxyHandler.ctor]:   requestDialer class: " +
            requestDialer.getClass().getName());
        System.out.println("DEBUG [ProxyHandler.ctor]:   authProvider null? " + (auth == null));
        System.out.println("DEBUG [ProxyHandler.ctor]:   resolver class: " +
            resolver.getClass().getName());
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            doHandle(exchange);
        } catch (Throwable t) {
            System.out.println("DEBUG [ProxyHandler.handle]: Unhandled exception: " + t.getMessage());
            System.out.println("DEBUG [ProxyHandler.handle]:   exception class: " + t.getClass().getName());
            t.printStackTrace(System.out);
            try {
                sendError(exchange, 502, "Proxy error: " + t.getMessage());
            } catch (IOException ioe) {
            }
        } finally {
            try { exchange.close(); } catch (Exception e) { }
        }
    }

    private void doHandle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        URI uri = exchange.getRequestURI();

        System.out.println("DEBUG [ProxyHandler.doHandle]: === New request ===");
        System.out.println("DEBUG [ProxyHandler.doHandle]: method: " + method);
        System.out.println("DEBUG [ProxyHandler.doHandle]: URI: " + uri);
        System.out.println("DEBUG [ProxyHandler.doHandle]: request headers:");
        for (Map.Entry<String, List<String>> entry : exchange.getRequestHeaders().entrySet()) {
            System.out.println("DEBUG [ProxyHandler.doHandle]:   " + entry.getKey() + ": " + entry.getValue());
        }

        String host = uri.getHost();
        int port = uri.getPort();
        String path = uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");

        if (host == null && !"CONNECT".equalsIgnoreCase(method)) {
            String hostHeader = exchange.getRequestHeaders().getFirst("Host");
            System.out.println("DEBUG [ProxyHandler.doHandle]: host is null, Host header: " + hostHeader);
            if (hostHeader != null) {
                String[] parts = hostHeader.split(":");
                host = parts[0];
                port = parts.length > 1 ? Integer.parseInt(parts[1]) :
                       "https".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Scheme")) ? 443 : 80;
            }
        }

        if (host == null && !"CONNECT".equalsIgnoreCase(method)) {
            System.out.println("DEBUG [ProxyHandler.doHandle]: No host found, returning 400");
            sendError(exchange, 400, "Bad Request - No Host");
            return;
        }

        boolean isConnect = "CONNECT".equalsIgnoreCase(method);
        System.out.println("DEBUG [ProxyHandler.doHandle]: isConnect: " + isConnect);
        System.out.println("DEBUG [ProxyHandler.doHandle]: host: " + host + ", port: " + port);

        if (isConnect) {
            handleTunnel(exchange, method, uri);
        } else {
            handleRequest(exchange, method, host, port, path);
        }
    }

    private boolean handleTunnel(HttpExchange exchange, String method,
                                 URI uri) throws IOException {
        String target = uri.getHost() + ":" + uri.getPort();
        System.out.println("DEBUG [ProxyHandler.handleTunnel]: === BEGIN ===");
        System.out.println("DEBUG [ProxyHandler.handleTunnel]: CONNECT target: " + target);

        Socket remote = null;

        try {
            System.out.println("DEBUG [ProxyHandler.handleTunnel]: Calling dialer.dialContext...");
            remote = dialer.dialContext(com.jhola.proxy.Context.current(), "tcp", target);
            System.out.println("DEBUG [ProxyHandler.handleTunnel]: dialer returned successfully.");
            System.out.println("DEBUG [ProxyHandler.handleTunnel]:   remote class: " +
                remote.getClass().getName());
            System.out.println("DEBUG [ProxyHandler.handleTunnel]:   remote connected: " +
                remote.isConnected());

            Headers responseHeaders = exchange.getResponseHeaders();
            responseHeaders.set("Connection", "keep-alive");
            exchange.sendResponseHeaders(200, -1);
            System.out.println("DEBUG [ProxyHandler.handleTunnel]: Sent 200 to client.");

            Socket client = getUnderlyingSocket(exchange);
            if (client == null) {
                System.out.println("DEBUG [ProxyHandler.handleTunnel]: *** Cannot get client socket! ***");
                throw new IOException("Cannot obtain raw client socket for CONNECT tunnel");
            }
            System.out.println("DEBUG [ProxyHandler.handleTunnel]: Client socket: " +
                client.getClass().getName());

            tunnel(client, remote);
            System.out.println("DEBUG [ProxyHandler.handleTunnel]: === END (tunnel complete) ===");
            return true;
        } catch (Exception e) {
            System.out.println("DEBUG [ProxyHandler.handleTunnel]: FAILED: " + e.getMessage());
            System.out.println("DEBUG [ProxyHandler.handleTunnel]:   exception: " + e.getClass().getName());
            e.printStackTrace(System.out);

            try {
                if (e instanceof java.net.ConnectException) {
                    exchange.getResponseHeaders().set("X-Proxy-Error", "Connection refused");
                    exchange.sendResponseHeaders(502, -1);
                } else if (e instanceof java.net.SocketTimeoutException) {
                    exchange.getResponseHeaders().set("X-Proxy-Error", "Upstream timeout");
                    exchange.sendResponseHeaders(504, -1);
                } else {
                    exchange.getResponseHeaders().set("X-Proxy-Error", e.getMessage());
                    exchange.sendResponseHeaders(502, -1);
                }
            } catch (IOException sendErr) {
            }
            return false;
        } finally {
            if (remote != null) try { remote.close(); } catch (IOException ignored) {}
        }
    }

    private boolean tunnel(Socket client, Socket remote) throws IOException {
        System.out.println("DEBUG [ProxyHandler.tunnel]: === BEGIN ===");
        System.out.println("DEBUG [ProxyHandler.tunnel]: client: " + client.getClass().getName());
        System.out.println("DEBUG [ProxyHandler.tunnel]: remote: " + remote.getClass().getName());

        final AtomicBoolean done = new AtomicBoolean(false);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

        try {
            BufferedSource clientIn = Okio.buffer(Okio.source(client));
            clientIn.timeout().timeout(60, TimeUnit.SECONDS);

            BufferedSink clientOut = Okio.buffer(Okio.sink(client));
            clientOut.timeout().timeout(60, TimeUnit.SECONDS);

            BufferedSource remoteIn = Okio.buffer(Okio.source(remote));
            remoteIn.timeout().timeout(60, TimeUnit.SECONDS);

            BufferedSink remoteOut = Okio.buffer(Okio.sink(remote));
            remoteOut.timeout().timeout(60, TimeUnit.SECONDS);

            CompletableFuture<?> c2r = CompletableFuture.runAsync(() -> {
                try {
                    copyStream(clientIn, remoteOut, "c->r");
                } catch (IOException e) {
                    System.out.println("DEBUG [ProxyHandler.tunnel]: c->r FAILED: " + e.getMessage());
                }
            }, pool);

            CompletableFuture<?> r2c = CompletableFuture.runAsync(() -> {
                try {
                    copyStream(remoteIn, clientOut, "r->c");
                } catch (IOException e) {
                    System.out.println("DEBUG [ProxyHandler.tunnel]: r->c FAILED: " + e.getMessage());
                }
            }, pool);

            try {
                CompletableFuture.allOf(c2r, r2c)
                    .orTimeout(120, TimeUnit.SECONDS)
                    .join();
            } catch (Exception e) {
                System.out.println("DEBUG [ProxyHandler.tunnel]: CompletableFuture exception: " +
                    e.getMessage());
            }
            System.out.println("DEBUG [ProxyHandler.tunnel]: === END ===");
            return true;
        } finally {
            pool.shutdownNow();
            try { Thread.sleep(50); } catch (InterruptedException ignored) {}
            quietlyClose(client);
            quietlyClose(remote);
        }
    }

    private void copyStream(BufferedSource source, BufferedSink sink,
                            String label) throws IOException {
        Buffer buffer = new Buffer();
        long total = 0;
        try {
            long bytesRead;
            while ((bytesRead = source.read(buffer, 8192)) != -1) {
                sink.write(buffer, bytesRead);
                sink.flush();
                total += bytesRead;
            }
        } catch (IOException e) {
            throw e;
        } finally {
            logger.debug("Tunnel %s: %d bytes", label, total);
			System.out.println("DEBUG [copyStream " + label + "]: total=" + total);
        }
    }

    private boolean handleRequest(HttpExchange exchange, String method,
                                  String host, int port, String path) throws IOException {
        // Determine dial target - this is the ORIGINAL target, NOT the resolved proxy IP
        String dialTarget = host + ":" + (port > 0 ? port :
            "https".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Scheme")) ? 443 : 80);

        System.out.println("DEBUG [ProxyHandler.handleRequest]: === BEGIN ===");
        System.out.println("DEBUG [ProxyHandler.handleRequest]: method: " + method);
        System.out.println("DEBUG [ProxyHandler.handleRequest]: dialTarget (original): " + dialTarget);
        System.out.println("DEBUG [ProxyHandler.handleRequest]: path: " + path);

        Socket conn = null;
        BufferedSource remoteIn = null;
        BufferedSink remoteOut = null;

        try {
            System.out.println("DEBUG [ProxyHandler.handleRequest]: Calling requestDialer.dialContext...");

            // The dialer handles CONNECT tunnel through HTTP proxy
            // The returned socket is connected through the tunnel to the target
            conn = requestDialer.dialContext(com.jhola.proxy.Context.current(), "tcp", dialTarget);
            System.out.println("DEBUG [ProxyHandler.handleRequest]: requestDialer returned.");
            System.out.println("DEBUG [ProxyHandler.handleRequest]:   conn class: " +
                conn.getClass().getName());
            System.out.println("DEBUG [ProxyHandler.handleRequest]:   conn remote: " +
                conn.getRemoteSocketAddress());

            conn.setSoTimeout(UPSTREAM_READ_TIMEOUT_MS);

            // The socket from requestDialer is ALREADY the tunneled connection.
            // We write HTTP directly to it - no additional TLS needed.
            // The TLS was performed when establishing the tunnel through the proxy.
            remoteIn = Okio.buffer(Okio.source(conn));
            remoteIn.timeout().timeout(UPSTREAM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            remoteOut = Okio.buffer(Okio.sink(conn));
            remoteOut.timeout().timeout(UPSTREAM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            System.out.println("DEBUG [ProxyHandler.handleRequest]: Using tunnel streams (no additional TLS).");

            // IMPORTANT: When going through an HTTP proxy, the request line must contain
            // the FULL URL, not just the path. This is how the proxy knows where to route.
            String requestLine;
            if (dialTarget.startsWith("http://") || dialTarget.contains("://")) {
                requestLine = method + " " + dialTarget + path + " HTTP/1.1\r\n";
            } else {
                // Build full URL from components
                String scheme = (port == 443 || dialTarget.contains(":443")) ? "https" : "http";
                int actualPort = port > 0 ? port : (scheme.equals("https") ? 443 : 80);
                String fullUrl = scheme + "://" + host + (actualPort != 80 && actualPort != 443 ? ":" + actualPort : "") + path;
                requestLine = method + " " + fullUrl + " HTTP/1.1\r\n";
            }

            System.out.println("DEBUG [ProxyHandler.handleRequest]: requestLine: " + requestLine.trim());
            remoteOut.writeUtf8(requestLine);
            remoteOut.writeUtf8("Host: " + host + (port != 80 && port != 443 ? ":" + port : "") + "\r\n");

            // Add Proxy-Authorization header from auth provider
            if (authProvider != null) {
                String authValue = authProvider.get();
                if (authValue != null && !authValue.isEmpty()) {
                    remoteOut.writeUtf8("Proxy-Authorization: " + authValue + "\r\n");
                    System.out.println("DEBUG [ProxyHandler.handleRequest]: Added Proxy-Authorization header.");
                }
            }

            for (Map.Entry<String, List<String>> entry : exchange.getRequestHeaders().entrySet()) {
                String name = entry.getKey();
                if (isHopByHop(name) || "Host".equalsIgnoreCase(name)) continue;

                for (String val : entry.getValue()) {
                    remoteOut.writeUtf8(name + ": " + val + "\r\n");
                }
            }

            remoteOut.writeUtf8("Connection: close\r\n\r\n");
            remoteOut.flush();
            System.out.println("DEBUG [ProxyHandler.handleRequest]: Request sent to upstream.");

            String statusLine = remoteIn.readUtf8Line();
            System.out.println("DEBUG [ProxyHandler.handleRequest]: Upstream status: " + statusLine);
            if (statusLine == null) throw new IOException("No response from upstream");

            String[] parts = statusLine.split(" ", 3);
            int statusCode = Integer.parseInt(parts[1]);
            System.out.println("DEBUG [ProxyHandler.handleRequest]: Status code: " + statusCode);

            Headers respHdrs = exchange.getResponseHeaders();
            long contentLength = -1;
            boolean chunked = false;

            String line;
            while ((line = remoteIn.readUtf8Line()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim();
                    String value = line.substring(colon + 1).trim();

                    if ("content-length".equalsIgnoreCase(name)) {
                        contentLength = Long.parseLong(value);
                    } else if ("transfer-encoding".equalsIgnoreCase(name) && "chunked".equalsIgnoreCase(value)) {
                        chunked = true;
                        continue;
                    }

                    if (!isHopByHop(name)) {
                        respHdrs.add(name, value);
                    }
                }
            }

            exchange.sendResponseHeaders(statusCode, chunked ? -1 : contentLength);

            OutputStream clientOut = exchange.getResponseBody();

            if (chunked) {
                // Chunked transfer encoding - stream each chunk as it arrives
                Buffer buf = new Buffer();
                while (true) {
                    String chunkLen = remoteIn.readUtf8Line();
                    if (chunkLen == null || chunkLen.trim().isEmpty()) break;
                    int len = Integer.parseInt(chunkLen.trim(), 16);
                    if (len == 0) {
                        // Final chunk - read remaining trailers
                        while ((line = remoteIn.readUtf8Line()) != null && !line.isEmpty()) {
                            // Consume trailer headers
                        }
                        break;
                    }
                    // Read chunk data
                    remoteIn.readFully(buf, len);
                    clientOut.write(buf.readByteArray());
                    clientOut.flush();
                    buf.clear();
                    // Read trailing CRLF after chunk
                    remoteIn.readUtf8Line();
                }
            } else if (contentLength >= 0) {
                // Content-Length known - stream in chunks, writing each immediately
                Buffer buf = new Buffer();
                long remaining = contentLength;
                long totalRead = 0;

                while (remaining > 0) {
                    long toRead = Math.min(STREAM_CHUNK_SIZE, remaining);
                    long bytesRead = remoteIn.read(buf, toRead);
                    if (bytesRead == -1) {
                        // EOF before contentLength - check if we got data
                        if (totalRead == contentLength) {
                            break; // All expected bytes received despite early EOF
                        }
                        throw new IOException("Unexpected EOF: received " + totalRead +
                            " bytes but expected " + contentLength);
                    }
                    clientOut.write(buf.readByteArray());
                    clientOut.flush();
                    buf.clear();
                    remaining -= bytesRead;
                    totalRead += bytesRead;
                }
            } else {
                // No Content-Length, no chunked - read until EOF
                // This may encounter TlsNoCloseNotifyException from BouncyCastle
                Buffer buf = new Buffer();
                try {
                    remoteIn.readAll(buf);
                    clientOut.write(buf.readByteArray());
                } catch (org.bouncycastle.tls.TlsNoCloseNotifyException e) {
                    // Server closed TCP connection without sending TLS close_notify.
                    // Data may have been received successfully - check buffer.
                    System.out.println("DEBUG [ProxyHandler.handleRequest]: TlsNoCloseNotifyException: "
                        + e.getMessage() + " (sending " + buf.size() + " buffered bytes)");
                    if (buf.size() > 0) {
                        clientOut.write(buf.readByteArray());
                    }
                    // If buf is empty, this is a real error (no data received)
                }
            }

            clientOut.close();
            System.out.println("DEBUG [ProxyHandler.handleRequest]: === END (success) ===");
            return true;

        } catch (Exception e) {
            System.out.println("DEBUG [ProxyHandler.handleRequest]: FAILED: " + e.getMessage());
            System.out.println("DEBUG [ProxyHandler.handleRequest]:   exception: " + e.getClass().getName());
            e.printStackTrace(System.out);
            if (!exchange.getResponseHeaders().containsKey("X-Proxy-Error")) {
                sendError(exchange, 502, "Proxy error: " + e.getMessage());
            }
            return false;
        } finally {
            quietlyClose(conn);
        }
    }

    private boolean isHopByHop(String name) {
        for (String h : HOP_HEADERS) {
            if (h.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private void sendError(HttpExchange exchange, int code,
                           String msg) throws IOException {
        exchange.getResponseHeaders().set("X-Proxy-Error", "true");
        byte[] body = msg.getBytes();
        try {
            exchange.sendResponseHeaders(code, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        } catch (IOException e) {
        }
    }

    private static void quietlyClose(Socket s) {
        try { s.close(); } catch (IOException ignored) {}
    }

    private Socket getUnderlyingSocket(HttpExchange exchange) {
		System.out.println("DEBUG [getUnderlyingSocket]: === BEGIN ===");
		System.out.println("DEBUG [getUnderlyingSocket]: exchange class: " + exchange.getClass().getName());
		System.out.println("DEBUG [getUnderlyingSocket]: exchange class hierarchy: ");
		
        String[] socketAttributes = {
            "com.sun.net.httpserver.HttpServerImpl.dictatedRequestSocket",
            "com.sun.net.httpserver.HttpExchangeImpl.dictatedRequestSocket",
            "com.sun.net.httpserver.ExchangeImpl.dictatedRequestSocket",
            "socket"
        };

        for (String key : socketAttributes) {
            try {
                Object o = exchange.getAttribute(key);
                if (o instanceof Socket s) {
                    return s;
                }
            } catch (Exception ignored) {}
        }

        for (Class<?> c = exchange.getClass();
                c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Socket.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object o = f.get(exchange);
						if (o instanceof Socket s) {
							System.out.println("DEBUG [getUnderlyingSocket]: Found socket via field '" + 
								f.getName() + "' in " + c.getName());
							return s;
						}
                    } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }
}