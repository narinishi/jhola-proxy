package com.jhola.proxy;

import okio.Buffer;
import okio.BufferedSink;
import okio.BufferedSource;
import okio.Okio;
import okhttp3.Headers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class ProxyServer {
    private static final String TAG = "ProxyServer";
    private static final AtomicLong CONNECTION_COUNTER = new AtomicLong(0);
    private static final int BUFFER_SIZE = 65536;

    private final String bindHost;
    private final int bindPort;
    private final ExecutorService executor;
    private final AtomicBoolean running;
    private ServerSocket serverSocket;

    public ProxyServer(String bindHost, int bindPort) {
        this.bindHost = bindHost;
        this.bindPort = bindPort;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.running = new AtomicBoolean(false);
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.setReceiveBufferSize(BUFFER_SIZE);
        serverSocket.bind(new InetSocketAddress(bindHost, bindPort));

        running.set(true);
        System.out.println("[ProxyServer] INFO: Listening on " + bindHost + ":" + bindPort);
        System.out.println("[ProxyServer] INFO: Using virtual threads for concurrency");

        while (running.get()) {
            try {
                Socket clientSocket = serverSocket.accept();
                clientSocket.setKeepAlive(true);
                clientSocket.setTcpNoDelay(true);

                long connId = CONNECTION_COUNTER.incrementAndGet();
                System.out.println("[ProxyServer] DEBUG: New connection #" + connId +
                    " from " + clientSocket.getRemoteSocketAddress());

                executor.submit(() -> handleConnection(clientSocket, connId));
            } catch (IOException e) {
                if (running.get()) {
                    System.err.println("[ProxyServer] ERROR: Accept failed: " + e.getMessage());
                }
            }
        }
    }

    private void handleConnection(Socket clientSocket, long connId) {
        String originalName = Thread.currentThread().getName();
        Thread.currentThread().setName("ProxyConn-" + connId);

        try {
            handleRequest(clientSocket, connId);
        } catch (Exception e) {
            System.err.println("[ProxyServer#" + connId + "] ERROR: " + e.getMessage());
            e.printStackTrace();
        } finally {
            closeQuietly(clientSocket);
            System.out.println("[ProxyServer#" + connId + "] DEBUG: Connection closed");
            Thread.currentThread().setName(originalName);
        }
    }

    private void handleRequest(Socket clientSocket, long connId) throws IOException {
        BufferedSource clientSource = Okio.buffer(Okio.source(clientSocket.getInputStream()));
        clientSource.timeout().timeout(30000, TimeUnit.MILLISECONDS);

        long startTime = System.nanoTime();

        // Read request line
        String requestLine = readLine(clientSource, connId);
        if (requestLine == null || requestLine.isEmpty()) {
            System.out.println("[ProxyServer#" + connId + "] DEBUG: Empty request, closing");
            return;
        }

        System.out.println("[ProxyServer#" + connId + "] --> " + requestLine);

        String[] parts = requestLine.split(" ");
        if (parts.length < 3) {
            System.err.println("[ProxyServer#" + connId + "] ERROR: Malformed request line");
            sendError(clientSocket, "400 Bad Request", connId);
            return;
        }

        String method = parts[0];
        String uri = parts[1];
        String httpVersion = parts[2];

        // Read headers
        Headers headers = readHeaders(clientSource, connId);
        System.out.println("[ProxyServer#" + connId + "] Headers: " + headers);

        switch (method) {
            case "CONNECT":
                handleConnect(clientSocket, clientSource, uri, headers, connId);
                break;
            case "GET":
                handleHttpRequest(clientSocket, clientSource, method, uri, httpVersion, headers, connId);
                break;
            case "POST":
            case "PUT":
            case "DELETE":
            case "PATCH":
            case "HEAD":
                handleHttpRequest(clientSocket, clientSource, method, uri, httpVersion, headers, connId);
                break;
            case "OPTIONS":
                handleOptions(clientSocket, httpVersion, connId);
                break;
            default:
                System.out.println("[ProxyServer#" + connId + "] INFO: Unsupported method: " + method);
                sendError(clientSocket, "405 Method Not Allowed", connId);
        }

        long durationNanos = System.nanoTime() - startTime;
        System.out.println("[ProxyServer#" + connId + "] <-- Request handled in " +
            (durationNanos / 1_000_000) + "ms");
    }

    private void handleHttpRequest(Socket clientSocket, BufferedSource clientSource,
                                   String method, String uri, String httpVersion,
                                   Headers headers, long connId) throws IOException {

        // Parse the target URL
        URL url;
        try {
            url = new URL(uri);
        } catch (Exception e) {
            System.err.println("[ProxyServer#" + connId + "] ERROR: Invalid URL: " + uri);
            sendError(clientSocket, "400 Bad Request", connId);
            return;
        }

        String targetHost = url.getHost();
        int targetPort = url.getPort();
        if (targetPort == -1) {
            targetPort = url.getDefaultPort();
            if (targetPort == -1) {
                targetPort = 80;
            }
        }
        String targetPath = url.getPath();
        if (targetPath.isEmpty()) {
            targetPath = "/";
        }
        if (url.getQuery() != null) {
            targetPath += "?" + url.getQuery();
        }

        System.out.println("[ProxyServer#" + connId + "] INFO: " + method + " to " +
            targetHost + ":" + targetPort + targetPath);

        Socket targetSocket = new Socket();
        try {
            targetSocket.setSoTimeout(30000);
            targetSocket.connect(new InetSocketAddress(targetHost, targetPort), 10000);

            BufferedSink targetOut = Okio.buffer(Okio.sink(targetSocket.getOutputStream()));
            BufferedSource targetIn = Okio.buffer(Okio.source(targetSocket.getInputStream()));
            targetIn.timeout().timeout(30000, TimeUnit.MILLISECONDS);

            // Rewrite request line: GET /path HTTP/1.1
            targetOut.writeUtf8(method + " " + targetPath + " " + httpVersion + "\r\n");

            // Forward headers, removing proxy-specific ones
            for (int i = 0; i < headers.size(); i++) {
                String name = headers.name(i);
                String value = headers.value(i);
                // Skip proxy-specific headers
                if (name.equalsIgnoreCase("Proxy-Connection") ||
                    name.equalsIgnoreCase("Proxy-Authenticate")) {
                    continue;
                }
                // Update Host header
                if (name.equalsIgnoreCase("Host")) {
                    value = targetHost + (targetPort != 80 ? ":" + targetPort : "");
                }
                targetOut.writeUtf8(name + ": " + value + "\r\n");
            }
            targetOut.writeUtf8("\r\n");
            targetOut.flush();

            // Forward request body for methods that may have one
            boolean hasBody = headers.get("Content-Length") != null ||
                              headers.get("Transfer-Encoding") != null;
            if (hasBody && (method.equals("POST") || method.equals("PUT") || method.equals("PATCH"))) {
                forwardBody(clientSource, targetOut, headers, connId);
            }

            // Read and forward response
            forwardResponse(targetSocket, clientSocket, method, connId);

        } catch (IOException e) {
            System.err.println("[ProxyServer#" + connId + "] ERROR: HTTP request failed: " + e.getMessage());
            try {
                sendError(clientSocket, "502 Bad Gateway", connId);
            } catch (IOException ignored) {}
            throw e;
        } finally {
            closeQuietly(targetSocket);
        }
    }

    private void forwardBody(BufferedSource clientSource, BufferedSink targetOut,
                             Headers requestHeaders, long connId) throws IOException {
        String contentLengthStr = requestHeaders.get("Content-Length");
        String transferEncoding = requestHeaders.get("Transfer-Encoding");

        if (contentLengthStr != null) {
            // Content-Length: read exactly that many bytes
            long contentLength = Long.parseLong(contentLengthStr);
            if (contentLength > 0) {
                Buffer buf = new Buffer();
                long bytesRead = 0;
                while (bytesRead < contentLength) {
                    long toRead = Math.min(BUFFER_SIZE, contentLength - bytesRead);
                    long read = clientSource.read(buf, toRead);
                    if (read == -1) break;
                    targetOut.write(buf, read);
                    targetOut.flush();
                    bytesRead += read;
                }
                System.out.println("[ProxyServer#" + connId + "] DEBUG: Forwarded " +
                    bytesRead + " bytes of request body");
            }
        } else if ("chunked".equalsIgnoreCase(transferEncoding)) {
            // Transfer-Encoding: chunked
            String chunkSizeLine;
            while (!(chunkSizeLine = clientSource.readUtf8Line()).equals("0")) {
                if (chunkSizeLine == null) break;
                int chunkSize = Integer.parseInt(chunkSizeLine.trim(), 16);
                if (chunkSize > 0) {
                    Buffer buf = new Buffer();
                    long bytesRead = 0;
                    while (bytesRead < chunkSize) {
                        long read = clientSource.read(buf, chunkSize - bytesRead);
                        if (read == -1) break;
                        targetOut.write(buf, read);
                        targetOut.flush();
                        bytesRead += read;
                    }
                    // Read trailing \r\n after chunk data
                    clientSource.readUtf8Line();
                    targetOut.writeUtf8(chunkSizeLine + "\r\n");
                    targetOut.flush();
                }
            }
            // Read final terminating CRLF
            clientSource.readUtf8Line();
            clientSource.readUtf8Line();
        }
    }

    private void forwardResponse(Socket targetSocket, Socket clientSocket,
                                 String requestMethod, long connId) throws IOException {
        BufferedSource targetIn = Okio.buffer(Okio.source(targetSocket.getInputStream()));
        targetIn.timeout().timeout(30000, TimeUnit.MILLISECONDS);
        BufferedSink clientOut = Okio.buffer(Okio.sink(clientSocket.getOutputStream()));

        // Read response status line
        String statusLine = targetIn.readUtf8Line();
        if (statusLine == null || statusLine.isEmpty()) {
            System.out.println("[ProxyServer#" + connId + "] DEBUG: Empty response from target");
            return;
        }
        System.out.println("[ProxyServer#" + connId + "] <-- " + statusLine);
        clientOut.writeUtf8(statusLine + "\r\n");

        // Read response headers
        Headers responseHeaders = readHeaders(targetIn, connId);
        System.out.println("[ProxyServer#" + connId + "] Response Headers: " + responseHeaders);

        // Forward headers, adjusting or removing proxy-specific ones
        boolean isChunked = "chunked".equalsIgnoreCase(responseHeaders.get("Transfer-Encoding"));
        long contentLength = -1;
        String contentLengthStr = responseHeaders.get("Content-Length");
        if (contentLengthStr != null) {
            try {
                contentLength = Long.parseLong(contentLengthStr);
            } catch (NumberFormatException ignored) {}
        }

        for (int i = 0; i < responseHeaders.size(); i++) {
            String name = responseHeaders.name(i);
            String value = responseHeaders.value(i);
            // Remove hop-by-hop headers
            if (name.equalsIgnoreCase("Transfer-Encoding") && isChunked) {
                continue; // We'll handle chunking ourselves
            }
            if (name.equalsIgnoreCase("Connection") ||
                name.equalsIgnoreCase("Keep-Alive")) {
                continue;
            }
            clientOut.writeUtf8(name + ": " + value + "\r\n");
        }
        clientOut.writeUtf8("\r\n");
        clientOut.flush();

        // Skip response body for HEAD requests and 1xx/204/304 responses
        boolean skipBody = requestMethod.equals("HEAD") ||
                           statusLine.startsWith("HTTP/1.0") ||
                           statusLine.contains(" 204 ") ||
                           statusLine.contains(" 304 ");

        if (!skipBody) {
            if (isChunked) {
                // Forward chunked body
                String chunkSizeLine;
                while ((chunkSizeLine = targetIn.readUtf8Line()) != null) {
                    if (chunkSizeLine.equals("0")) {
                        // End of chunks, read final CRLF
                        targetIn.readUtf8Line();
                        break;
                    }
                    int chunkSize = Integer.parseInt(chunkSizeLine.trim(), 16);
                    if (chunkSize > 0) {
                        Buffer buf = new Buffer();
                        long bytesRead = 0;
                        while (bytesRead < chunkSize) {
                            long read = targetIn.read(buf, chunkSize - bytesRead);
                            if (read == -1) break;
                            clientOut.write(buf, read);
                            clientOut.flush();
                            bytesRead += read;
                        }
                        // Read trailing CRLF after chunk
                        targetIn.readUtf8Line();
                    }
                }
            } else if (contentLength > 0) {
                // Content-Length: forward exact number of bytes
                Buffer buf = new Buffer();
                long bytesRead = 0;
                while (bytesRead < contentLength) {
                    long read = targetIn.read(buf, Math.min(BUFFER_SIZE, contentLength - bytesRead));
                    if (read == -1) break;
                    clientOut.write(buf, read);
                    clientOut.flush();
                    bytesRead += read;
                }
            } else {
                // No length indicator: drain remaining data until close
                Buffer buf = new Buffer();
                long totalBytes = 0;
                long read;
                while ((read = targetIn.read(buf, BUFFER_SIZE)) != -1) {
                    clientOut.write(buf, read);
                    clientOut.flush();
                    totalBytes += read;
                }
                System.out.println("[ProxyServer#" + connId + "] DEBUG: Forwarded " +
                    totalBytes + " bytes (no length indicator)");
            }
        }
        clientOut.flush();
    }

    private void handleConnect(Socket clientSocket, BufferedSource clientSource,
                                String targetUri, Headers headers, long connId) throws IOException {

        // Parse host:port
        String[] hostPort = targetUri.split(":");
        String targetHost = hostPort[0];
        int targetPort = hostPort.length > 1 ? Integer.parseInt(hostPort[1]) : 443;

        System.out.println("[ProxyServer#" + connId + "] INFO: CONNECT to " +
            targetHost + ":" + targetPort);

        Socket targetSocket = new Socket();
        try {
            targetSocket.setSoTimeout(30000);
            targetSocket.connect(new InetSocketAddress(targetHost, targetPort), 10000);

            System.out.println("[ProxyServer#" + connId + "] DEBUG: Connected to target, sending 200");

            // Send 200 Connection Established
            BufferedSink out = Okio.buffer(Okio.sink(clientSocket.getOutputStream()));
            out.writeUtf8("HTTP/1.1 200 Connection Established\r\n");
            out.writeUtf8("Proxy-Agent: JholaProxy/1.0\r\n");
            out.writeUtf8("\r\n");
            out.flush();

            System.out.println("[ProxyServer#" + connId + "] DEBUG: Tunnel established, piping data");

            // Bidirectional pipe
            long[] bytesTransferred = {0, 0};
            pipeBidirectional(clientSocket, targetSocket, connId, bytesTransferred);

            System.out.println("[ProxyServer#" + connId + "] INFO: Tunnel closed. " +
                "Client->Server: " + bytesTransferred[0] + " bytes, " +
                "Server->Client: " + bytesTransferred[1] + " bytes");

        } catch (IOException e) {
            System.err.println("[ProxyServer#" + connId + "] ERROR: CONNECT failed: " + e.getMessage());
            try {
                sendError(clientSocket, "502 Bad Gateway", connId);
            } catch (IOException ignored) {}
            throw e;
        } finally {
            closeQuietly(targetSocket);
        }
    }

    private void handleOptions(Socket clientSocket, String httpVersion, long connId) throws IOException {
        System.out.println("[ProxyServer#" + connId + "] INFO: Responding to OPTIONS");
        BufferedSink out = Okio.buffer(Okio.sink(clientSocket.getOutputStream()));
        out.writeUtf8(httpVersion + " 200 OK\r\n");
        out.writeUtf8("Proxy-Agent: JholaProxy/1.0\r\n");
        out.writeUtf8("Allow: GET, POST, PUT, DELETE, HEAD, PATCH, OPTIONS, CONNECT\r\n");
        out.writeUtf8("Cache-Control: no-store\r\n");
        out.writeUtf8("Content-Length: 0\r\n");
        out.writeUtf8("\r\n");
        out.flush();
    }

    private void pipeBidirectional(Socket socketA, Socket socketB,
                                    long connId, long[] bytesTransferred) throws IOException {

        BufferedSource sourceA = Okio.buffer(Okio.source(socketA.getInputStream()));
        BufferedSink sinkB = Okio.buffer(Okio.sink(socketB.getOutputStream()));
        BufferedSource sourceB = Okio.buffer(Okio.source(socketB.getInputStream()));
        BufferedSink sinkA = Okio.buffer(Okio.sink(socketA.getOutputStream()));

        // Pipe A -> B in a separate task
        Thread readerA = new Thread(() -> {
            try {
                Buffer buf = new Buffer();
                long bytes;
                while ((bytes = sourceA.read(buf, BUFFER_SIZE)) != -1) {
                    synchronized (bytesTransferred) {
                        bytesTransferred[0] += bytes;
                    }
                    sinkB.write(buf, bytes);
                    sinkB.flush();
                }
                sinkB.close();
                sourceB.close();
            } catch (IOException e) {
                // Connection closed or error
                closeQuietly(socketB);
            }
        }, "Pipe-A->B-" + connId);

        // Pipe B -> A in a separate task
        Thread readerB = new Thread(() -> {
            try {
                Buffer buf = new Buffer();
                long bytes;
                while ((bytes = sourceB.read(buf, BUFFER_SIZE)) != -1) {
                    synchronized (bytesTransferred) {
                        bytesTransferred[1] += bytes;
                    }
                    sinkA.write(buf, bytes);
                    sinkA.flush();
                }
                sinkA.close();
                sourceA.close();
            } catch (IOException e) {
                closeQuietly(socketA);
            }
        }, "Pipe-B->A-" + connId);

        readerA.start();
        readerB.start();

        // Wait for either direction to close
        try {
            readerA.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Interrupt the other thread if still running
        readerB.interrupt();
    }

    private Headers readHeaders(BufferedSource source, long connId) throws IOException {
        Headers.Builder builder = new Headers.Builder();
        String line;
        while ((line = readLine(source, connId)) != null && !line.isEmpty()) {
            int colonPos = line.indexOf(':');
            if (colonPos > 0) {
                String name = line.substring(0, colonPos).trim();
                String value = line.substring(colonPos + 1).trim();
                builder.add(name, value);
            }
        }
        return builder.build();
    }

    private String readLine(BufferedSource source, long connId) throws IOException {
        try {
            String line = source.readUtf8Line();
            if (line != null && line.length() > 1024) {
                System.out.println("[ProxyServer#" + connId + "] DEBUG: Long line truncated");
                return line.substring(0, 1024);
            }
            return line;
        } catch (IOException e) {
            System.out.println("[ProxyServer#" + connId + "] DEBUG: Error reading line: " +
                e.getMessage());
            throw e;
        }
    }

    private void sendError(Socket clientSocket, String status, long connId)
            throws IOException {
        BufferedSink out = Okio.buffer(Okio.sink(clientSocket.getOutputStream()));
        out.writeUtf8("HTTP/1.1 " + status + "\r\n");
        out.writeUtf8("Proxy-Agent: JholaProxy/1.0\r\n");
        out.writeUtf8("Content-Length: 0\r\n");
        out.writeUtf8("Connection: close\r\n");
        out.writeUtf8("\r\n");
        out.flush();
    }

    private void closeQuietly(Socket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.setSoTimeout(100);
                socket.close();
            } catch (IOException ignored) {}
        }
    }

    public void shutdown() {
        System.out.println("[ProxyServer] INFO: Shutting down...");
        running.set(false);
        if (serverSocket != null && !serverSocket.isClosed()) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {}
        }
        executor.shutdown();
        System.out.println("[ProxyServer] INFO: Shutdown complete");
    }
}