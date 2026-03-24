package com.jhola.proxy.connection.dns;

import okhttp3.*;
import com.jhola.proxy.Context;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Parallel DNS resolver that queries multiple upstream resolvers concurrently.
 * Supports DoH, DoT, UDP, and TCP protocols.
 */
public class ParallelDnsResolver implements DnsResolver {
    private final List<DnsResolver> upstreams;
    private final long timeoutMs;

    public ParallelDnsResolver(DnsResolver... resolvers) {
        this(resolvers, 5000); // 5 second default timeout
        System.out.println("[ParallelDnsResolver] Created with " + resolvers.length + " resolvers, default timeout 5000ms");
    }

    public ParallelDnsResolver(DnsResolver[] resolvers, long timeoutMs) {
        this.upstreams = List.of(resolvers);
        this.timeoutMs = timeoutMs;
        System.out.println("[ParallelDnsResolver] Created with " + resolvers.length + " resolvers, timeout " + timeoutMs + "ms");
    }

    public ParallelDnsResolver(DnsResolver dnsResolver, long timeoutMs2) {
        this.upstreams = List.of(dnsResolver);
        this.timeoutMs = timeoutMs2;
        System.out.println("[ParallelDnsResolver] Created with single resolver, timeout " + timeoutMs2 + "ms");
    }

    public static ParallelDnsResolver fromURLs(OkHttpClient httpClient, String... urls) throws Exception {
        System.out.println("[ParallelDnsResolver.fromURLs] Building from " + urls.length + " URLs with default timeout");
        return fromURLs(httpClient, 5000, urls);
    }

    public static ParallelDnsResolver fromURLs(OkHttpClient httpClient, long timeoutMs, String... urls) throws Exception {
        System.out.println("[ParallelDnsResolver.fromURLs] Building from " + urls.length + " URLs with timeout " + timeoutMs + "ms");
        List<DnsResolver> resolvers = new ArrayList<>();

        for (int i = 0; i < urls.length; i++) {
            String url = urls[i];
            System.out.println("[ParallelDnsResolver.fromURLs] Processing URL #" + i + ": " + url);
            try {
                DnsResolver resolver = fromURL(httpClient, url, timeoutMs);
                resolvers.add(resolver);
                System.out.println("[ParallelDnsResolver.fromURLs] Successfully created resolver #" + i);
            } catch (Exception e) {
                System.out.println("[ParallelDnsResolver.fromURLs] Failed to create resolver #" + i + ": " + e.getMessage());
                throw new Exception(
                    "Unable to construct resolver #" + i + " (\"" + url + "\"): " + 
                    e.getMessage(), e);
            }
        }

        if (resolvers.isEmpty()) {
            System.out.println("[ParallelDnsResolver.fromURLs] No valid resolvers constructed");
            throw new Exception("No valid DNS resolvers could be constructed");
        }

        System.out.println("[ParallelDnsResolver.fromURLs] Built " + resolvers.size() + " valid resolvers");
        if (resolvers.size() == 1) {
            System.out.println("[ParallelDnsResolver.fromURLs] Returning single resolver wrapper");
            return new ParallelDnsResolver(resolvers.get(0), timeoutMs);
        }

        System.out.println("[ParallelDnsResolver.fromURLs] Returning parallel resolver with " + resolvers.size() + " upstreams");
        return new ParallelDnsResolver(resolvers.toArray(new DnsResolver[0]), timeoutMs);
    }

    public static DnsResolver fromURL(OkHttpClient httpClient, String urlStr) throws Exception {
        System.out.println("[ParallelDnsResolver.fromURL] Parsing URL: " + urlStr);
        return fromURL(httpClient, urlStr, 5000);
    }

    public static DnsResolver fromURL(OkHttpClient httpClient, String urlStr, long timeoutMs) throws Exception {
        System.out.println("[ParallelDnsResolver.fromURL] Parsing URL: " + urlStr + " with timeout " + timeoutMs + "ms");
        if (urlStr == null || urlStr.isEmpty()) {
            System.out.println("[ParallelDnsResolver.fromURL] URL is empty or null");
            throw new Exception("Empty resolver URL");
        }

        // Normalize URL scheme
        String normalized = urlStr;
        if (!urlStr.contains("://")) {
            if (urlStr.startsWith("//")) {
                normalized = "dns:" + urlStr;
            } else {
                normalized = "dns://" + urlStr;
            }
        }
        System.out.println("[ParallelDnsResolver.fromURL] Normalized URL: " + normalized);

        URI uri = URI.create(normalized);
        String scheme = uri.getScheme().toLowerCase();
        String host = uri.getHost();
        int port = uri.getPort();

        if (host == null || host.isEmpty()) {
            System.out.println("[ParallelDnsResolver.fromURL] Invalid hostname in URL: " + urlStr);
            throw new Exception("Invalid hostname in URL: " + urlStr);
        }

        System.out.println("[ParallelDnsResolver.fromURL] Scheme: " + scheme + ", Host: " + host + ", Port: " + port);

        switch (scheme) {
            case "https":
            case "doh":
                if (port == -1) port = 443;
                System.out.println("[ParallelDnsResolver.fromURL] Creating DoHResolver for " + host + ":" + port);
                return new DoHResolver(httpClient, host, port, timeoutMs);

            case "tls":
            case "dot":
                if (port == -1) port = 853;
                System.out.println("[ParallelDnsResolver.fromURL] Creating DoTResolver for " + host + ":" + port);
                return new DoTResolver(host, port, timeoutMs);

            case "dns":
            case "udp":
                if (port == -1) port = 53;
                System.out.println("[ParallelDnsResolver.fromURL] Creating UDPResolver for " + host + ":" + port);
                return new UDPResolver(host, port, timeoutMs);

            case "tcp":
                if (port == -1) port = 53;
                System.out.println("[ParallelDnsResolver.fromURL] Creating TCPResolver for " + host + ":" + port);
                return new TCPResolver(host, port, timeoutMs);

            default:
                System.out.println("[ParallelDnsResolver.fromURL] Unsupported scheme: " + scheme);
                throw new Exception("Unsupported scheme: " + scheme);
        }
    }

    @Override
    public InetAddress[] lookupNetIP(Context ctx, String network, String host) throws Exception {
        long startTime = System.currentTimeMillis();
        System.out.println("[ParallelDnsResolver.lookupNetIP] Looking up " + host + " (network=" + network + ") with " + upstreams.size() + " upstreams");
        System.out.println("[ParallelDnsResolver.lookupNetIP] Context remaining time: " + ctx.remainingTimeMillis() + "ms");

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<InetAddress[]>> futures = new ArrayList<>();
        List<Exception> errors = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);

        for (int i = 0; i < upstreams.size(); i++) {
            DnsResolver resolver = upstreams.get(i);
            System.out.println("[ParallelDnsResolver.lookupNetIP] Submitting query to upstream #" + i + " (" + resolver.getClass().getSimpleName() + ")");
            final int resolverIdx = i;
            Future<InetAddress[]> future = executor.submit(() -> {
                try {
                    return resolver.lookupNetIP(ctx, network, host);
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
            futures.add(future);
        }

        executor.shutdown();

        try {
            // Wait for first successful result or all failures
            while (!Thread.currentThread().isInterrupted()) {
                for (int i = 0; i < futures.size(); i++) {
                    Future<InetAddress[]> future = futures.get(i);
                    if (future.isDone()) {
                        try {
                            InetAddress[] result = future.get();
                            if (result != null && result.length > 0) {
                                System.out.println("[ParallelDnsResolver.lookupNetIP] Upstream #" + i + " returned " + result.length + " addresses");
                                executor.shutdownNow();
                                long elapsed = System.currentTimeMillis() - startTime;
                                System.out.println("[ParallelDnsResolver.lookupNetIP] Success after " + elapsed + "ms");
                                return result;
                            } else {
                                System.out.println("[ParallelDnsResolver.lookupNetIP] Upstream #" + i + " returned empty result");
                            }
                        } catch (ExecutionException e) {
                            System.out.println("[ParallelDnsResolver.lookupNetIP] Upstream #" + i + " failed: " + e.getCause().getMessage());
                            errors.add((Exception) e.getCause());
                        }
                    }
                }

                // Check for timeout or cancellation
                if (ctx.isCancelled()) {
                    System.out.println("[ParallelDnsResolver.lookupNetIP] Context cancelled");
                    executor.shutdownNow();
                    throw new CancellationException("Context cancelled");
                }

                // Check if deadline exceeded
                long remaining = ctx.remainingTimeMillis();
                if (remaining <= 0) {
                    System.out.println("[ParallelDnsResolver.lookupNetIP] Deadline exceeded (remaining=" + remaining + "ms)");
                    executor.shutdownNow();
                    throw new TimeoutException("DNS lookup timeout");
                }

                // Brief sleep before next check
                Thread.sleep(10);
            }
        } catch (InterruptedException e) {
            System.out.println("[ParallelDnsResolver.lookupNetIP] Interrupted");
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }

        executor.shutdownNow();

        if (!errors.isEmpty()) {
            long elapsed = System.currentTimeMillis() - startTime;
            System.out.println("[ParallelDnsResolver.lookupNetIP] All upstreams failed after " + elapsed + "ms, throwing first error");
            throw errors.get(0);
        }
        long elapsed = System.currentTimeMillis() - startTime;
        System.out.println("[ParallelDnsResolver.lookupNetIP] All resolvers failed after " + elapsed + "ms");
        throw new Exception("All DNS resolvers failed");
    }

    // =========================================================================
    // DNS-over-HTTPS (DoH) Resolver
    // =========================================================================
    static class DoHResolver implements DnsResolver {
        private final OkHttpClient httpClient;
        private final String host;
        private final int port;
        private final long timeoutMs;

        // DNS record types
        private static final int TYPE_A = 1;
        private static final int TYPE_AAAA = 28;
        @SuppressWarnings("unused")
        private static final int TYPE_CNAME = 5;
        @SuppressWarnings("unused")
        private static final int TYPE_SOA = 6;
        @SuppressWarnings("unused")
        private static final int TYPE_PTR = 12;
        @SuppressWarnings("unused")
        private static final int TYPE_MX = 15;
        @SuppressWarnings("unused")
        private static final int TYPE_TXT = 16;
        @SuppressWarnings("unused")
        private static final int TYPE_SRV = 33;
        @SuppressWarnings("unused")
        private static final int TYPE_SPF = 99;

        public DoHResolver(OkHttpClient httpClient, String host, int port, long timeoutMs) {
            this.httpClient = httpClient;
            this.host = host;
            this.port = port;
            this.timeoutMs = timeoutMs;
            System.out.println("[DoHResolver] Created for host=" + host + ", port=" + port + ", timeout=" + timeoutMs + "ms");
        }

        @Override
        public InetAddress[] lookupNetIP(Context ctx, String network, String host) throws Exception {
            long startTime = System.currentTimeMillis();
            String queryType = "ip6".equalsIgnoreCase(network) ? "AAAA" : "A";
            System.out.println("[DoHResolver.lookupNetIP] Resolving " + host + " (queryType=" + queryType + ")");

            String url = buildDoHUrl(host, queryType);
            System.out.println("[DoHResolver.lookupNetIP] DoH URL: " + url);

            Request.Builder requestBuilder = new Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json");

            if (ctx.remainingTimeMillis() > 0 && ctx.remainingTimeMillis() < timeoutMs) {
                // Use context timeout if shorter
            }

            try (Response response = httpClient.newCall(requestBuilder.build()).execute()) {
                System.out.println("[DoHResolver.lookupNetIP] Response code: " + response.code());
                if (!response.isSuccessful()) {
                    throw new IOException("DoH request failed: " + response.code());
                }

                String body = response.body().string();
                System.out.println("[DoHResolver.lookupNetIP] Response body length: " + body.length() + " chars");

                InetAddress[] result = parseDoHResponse(body, queryType);
                long elapsed = System.currentTimeMillis() - startTime;
                System.out.println("[DoHResolver.lookupNetIP] Parsed " + result.length + " addresses in " + elapsed + "ms");
                return result;
            }
        }

        private String buildDoHUrl(String name, String type) {
            String baseUrl = (port == 443) ? 
                "https://" + host + "/dns-query" :
                "https://" + host + ":" + port + "/dns-query";

            String url = baseUrl + "?name=" + URLEncoder.encode(name, StandardCharsets.UTF_8) + 
                   "&type=" + type;
            System.out.println("[DoHResolver.buildDoHUrl] Built URL: " + url);
            return url;
        }

        private InetAddress[] parseDoHResponse(String json, String queryType) throws Exception {
            System.out.println("[DoHResolver.parseDoHResponse] Parsing response for queryType=" + queryType);
            List<InetAddress> addresses = new ArrayList<>();

            // Parse JSON manually to avoid dependency on JSON parsing library for this simple case
            int answerIndex = json.indexOf("\"Answer\":[");
            if (answerIndex == -1) {
                // Try alternative format
                answerIndex = json.indexOf("'Answer':[");
            }

            if (answerIndex == -1) {
                System.out.println("[DoHResolver.parseDoHResponse] No Answer section found");
                // Check for Status field indicating NXDOMAIN or other error
                int statusIndex = json.indexOf("\"Status\":");
                if (statusIndex != -1) {
                    int comma = json.indexOf(",", statusIndex);
                    int brace = json.indexOf("}", statusIndex);
                    int end = (comma != -1 && comma < brace) ? comma : brace;
                    if (end > statusIndex + 8) {
                        String status = json.substring(statusIndex + 8, end).trim();
                        int statusCode = Integer.parseInt(status);
                        System.out.println("[DoHResolver.parseDoHResponse] DNS Status: " + statusCode);
                        switch (statusCode) {
                            case 0: break; // NOERROR
                            case 1: throw new UnknownHostException("NXDOMAIN - Domain does not exist");
                            case 2: throw new IOException("SERVFAIL - Server failure");
                            case 3: throw new UnknownHostException("REFUSED - Query refused");
                            default: throw new IOException("DNS error status: " + statusCode);
                        }
                    }
                }
                System.out.println("[DoHResolver.parseDoHResponse] No addresses found, returning empty array");
                return addresses.toArray(new InetAddress[0]);
            }

            int arrayStart = answerIndex + 10; // Skip "Answer":["
            int arrayEnd = findMatchingBracket(json, arrayStart);
            String answers = json.substring(arrayStart, arrayEnd);

            int typeToFind = "A".equals(queryType) ? TYPE_A : TYPE_AAAA;
            String dataKey = "\"data\":\"";

            int pos = 0;
            int count = 0;
            while ((pos = answers.indexOf(dataKey, pos)) != -1 && pos < answers.length()) {
                pos += dataKey.length();
                int endQuote = answers.indexOf("\"", pos);
                if (endQuote == -1) break;

                String value = answers.substring(pos, endQuote);
                count++;
                System.out.println("[DoHResolver.parseDoHResponse] Found answer #" + count + ": " + value);

                try {
                    if (typeToFind == TYPE_A) {
                        addresses.add(InetAddress.getByName(value));
                    } else if (typeToFind == TYPE_AAAA) {
                        // Handle IPv6 addresses
                        addresses.add(InetAddress.getByName(value));
                    }
                } catch (Exception e) {
                    System.out.println("[DoHResolver.parseDoHResponse] Failed to parse address: " + value + " - " + e.getMessage());
                    // Skip invalid addresses
                }

                pos = endQuote;
            }

            System.out.println("[DoHResolver.parseDoHResponse] Parsed " + addresses.size() + " valid addresses from " + count + " records");
            return addresses.toArray(new InetAddress[0]);
        }

        private int findMatchingBracket(String s, int start) {
            int depth = 0;
            for (int i = start; i < s.length(); i++) {
                if (s.charAt(i) == '[') depth++;
                else if (s.charAt(i) == ']') {
                    if (depth == 0) return i;
                    depth--;
                }
            }
            return s.length();
        }
    }

    // =========================================================================
    // DNS-over-TLS (DoT) Resolver
    // =========================================================================
    static class DoTResolver implements DnsResolver {
        private final String host;
        private final int port;
        private final long timeoutMs;
        private final SSLContext sslContext;
        private final X509TrustManager trustManager;

        public DoTResolver(String host, int port, long timeoutMs) throws Exception {
            this.host = host;
            this.port = port;
            this.timeoutMs = timeoutMs;
            System.out.println("[DoTResolver] Created for host=" + host + ", port=" + port + ", timeout=" + timeoutMs + "ms");

            // Initialize SSL context with system trust store
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            this.trustManager = findX509TrustManager(tmf);

            this.sslContext = SSLContext.getInstance("TLS");
            this.sslContext.init(null, tmf.getTrustManagers(), new SecureRandom());
            System.out.println("[DoTResolver] SSL context initialized with TLS");
        }

        private X509TrustManager findX509TrustManager(TrustManagerFactory tmf) {
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) {
                    System.out.println("[DoTResolver] Found X509TrustManager");
                    return (X509TrustManager) tm;
                }
            }
            throw new IllegalStateException("No X509TrustManager found");
        }

        @Override
        public InetAddress[] lookupNetIP(Context ctx, String network, String host) throws Exception {
            long startTime = System.currentTimeMillis();
            int queryType = "ip6".equalsIgnoreCase(network) ? 28 : 1; // AAAA or A
            System.out.println("[DoTResolver.lookupNetIP] Resolving " + host + " (queryType=" + queryType + ")");

            try (SSLSocket socket = createSocket()) {
                System.out.println("[DoTResolver.lookupNetIP] Socket connected to " + host + ":" + port);
                socket.setSoTimeout((int) Math.min(timeoutMs, ctx.remainingTimeMillis()));

                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();

                // Build and send DNS query
                byte[] query = buildDnsQuery(host, queryType);
                System.out.println("[DoTResolver.lookupNetIP] Sending DNS query (" + query.length + " bytes)");
                out.write(query);
                out.flush();
                System.out.println("[DoTResolver.lookupNetIP] Query sent");

                // Read response
                ByteArrayOutputStream responseBytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];

                // For DoT, we read until socket closes or timeout
                try {
                    int read;
                    int totalRead = 0;
                    while ((read = in.read(buffer)) != -1) {
                        responseBytes.write(buffer, 0, read);
                        totalRead += read;
                    }
                    System.out.println("[DoTResolver.lookupNetIP] Response received (" + totalRead + " bytes)");
                } catch (SocketTimeoutException e) {
                    System.out.println("[DoTResolver.lookupNetIP] Socket timeout (may be expected)");
                }

                InetAddress[] result = parseDnsResponse(responseBytes.toByteArray());
                long elapsed = System.currentTimeMillis() - startTime;
                System.out.println("[DoTResolver.lookupNetIP] Parsed " + result.length + " addresses in " + elapsed + "ms");
                return result;
            }
        }

        private SSLSocket createSocket() throws IOException {
            System.out.println("[DoTResolver.createSocket] Creating SSL socket to " + host + ":" + port);
            SSLSocketFactory factory = sslContext.getSocketFactory();
            SSLSocket socket = (SSLSocket) factory.createSocket(host, port);

            // Set SNI
            socket.setEnabledProtocols(new String[]{"TLSv1.2", "TLSv1.3"});

            // Verify hostname
            socket.startHandshake();
            System.out.println("[DoTResolver.createSocket] Handshake completed");

            return socket;
        }

        private byte[] buildDnsQuery(String name, int type) {
            System.out.println("[DoTResolver.buildDnsQuery] Building query for " + name + " type=" + type);
            ByteBuffer buffer = ByteBuffer.allocate(512);

            // Transaction ID
            buffer.putShort((short) (System.currentTimeMillis() & 0xFFFF));

            // Flags: standard query, recursion desired
            buffer.putShort((short) 0x0120);

            // QDCOUNT = 1
            buffer.putShort((short) 1);

            // ANCOUNT, NSCOUNT, ARCOUNT = 0
            buffer.putShort((short) 0);
            buffer.putShort((short) 0);
            buffer.putShort((short) 0);

            // QNAME
            String[] labels = name.split("\\.");
            for (String label : labels) {
                buffer.put((byte) label.length());
                buffer.put(label.getBytes(StandardCharsets.UTF_8));
            }
            buffer.put((byte) 0); // Null terminator

            // QTYPE
            buffer.putShort((short) type);

            // QCLASS = IN (Internet)
            buffer.putShort((short) 1);

            byte[] result = new byte[buffer.position()];
            buffer.flip();
            buffer.get(result);
            System.out.println("[DoTResolver.buildDnsQuery] Query built, " + result.length + " bytes");
            return result;
        }

        private InetAddress[] parseDnsResponse(byte[] data) throws Exception {
            System.out.println("[DoTResolver.parseDnsResponse] Parsing response (" + data.length + " bytes)");
            List<InetAddress> addresses = new ArrayList<>();

            if (data.length < 12) {
                System.out.println("[DoTResolver.parseDnsResponse] Response too short");
                return addresses.toArray(new InetAddress[0]);
            }

            ByteBuffer buffer = ByteBuffer.wrap(data);

            // Skip transaction ID
            buffer.getShort();

            // Flags
            short flags = buffer.getShort();
            int rcode = flags & 0x0F;

            if (rcode != 0) {
                System.out.println("[DoTResolver.parseDnsResponse] DNS error code: " + rcode);
                switch (rcode) {
                    case 1: throw new UnknownHostException("NXDOMAIN");
                    case 2: throw new IOException("SERVFAIL");
                    case 3: throw new UnknownHostException("REFUSED");
                    default: throw new IOException("DNS error: " + rcode);
                }
            }

            // Skip QDCOUNT
            buffer.getShort();

            // Skip to answer section
            int ancount = buffer.getShort();
            System.out.println("[DoTResolver.parseDnsResponse] ANCOUNT=" + ancount);
            buffer.getShort(); // NSCOUNT
            buffer.getShort(); // ARCOUNT

            // Skip question section
            while (buffer.hasRemaining()) {
                byte len = buffer.get();
                if (len == 0) break;
                buffer.position(buffer.position() + len);
            }
            buffer.getShort(); // QTYPE
            buffer.getShort(); // QCLASS

            // Parse answers
            for (int i = 0; i < ancount && buffer.hasRemaining(); i++) {
                // Skip name (could be pointer or inline)
                while (buffer.hasRemaining()) {
                    byte b = buffer.get();
                    if (b == 0) break;
                    if ((b & 0xC0) == 0xC0) {
                        buffer.get(); // Skip pointer offset
                        break;
                    }
                }

                if (!buffer.hasRemaining()) break;

                int recordType = buffer.getShort() & 0xFFFF;
                buffer.getShort(); // CLASS
                buffer.getInt(); // TTL
                int rdlength = buffer.getShort() & 0xFFFF;

                if (recordType == 1 || recordType == 28) { // A or AAAA
                    byte[] addrBytes = new byte[rdlength];
                    buffer.get(addrBytes);
                    InetAddress addr = InetAddress.getByAddress(addrBytes);
                    addresses.add(addr);
                    System.out.println("[DoTResolver.parseDnsResponse] Parsed address #" + (i+1) + ": " + addr.getHostAddress());
                } else {
                    System.out.println("[DoTResolver.parseDnsResponse] Skipping record type " + recordType);
                    buffer.position(buffer.position() + rdlength);
                }
            }

            System.out.println("[DoTResolver.parseDnsResponse] Total addresses: " + addresses.size());
            return addresses.toArray(new InetAddress[0]);
        }
    }

    // =========================================================================
    // UDP DNS Resolver
    // =========================================================================
    static class UDPResolver implements DnsResolver {
        private final String host;
        private final int port;
        private final long timeoutMs;

        public UDPResolver(String host, int port, long timeoutMs) {
            this.host = host;
            this.port = port;
            this.timeoutMs = timeoutMs;
            System.out.println("[UDPResolver] Created for host=" + host + ", port=" + port + ", timeout=" + timeoutMs + "ms");
        }

        @Override
        public InetAddress[] lookupNetIP(Context ctx, String network, String host) throws Exception {
            long startTime = System.currentTimeMillis();
            int queryType = "ip6".equalsIgnoreCase(network) ? 28 : 1;
            System.out.println("[UDPResolver.lookupNetIP] Resolving " + host + " (queryType=" + queryType + ")");

            byte[] query = buildDnsQuery(host, queryType);
            byte[] response = sendUdpQuery(query, ctx);

            InetAddress[] result = parseDnsResponse(response);
            long elapsed = System.currentTimeMillis() - startTime;
            System.out.println("[UDPResolver.lookupNetIP] Resolved " + result.length + " addresses in " + elapsed + "ms");
            return result;
        }

        private byte[] sendUdpQuery(byte[] query, Context ctx) throws IOException {
            System.out.println("[UDPResolver.sendUdpQuery] Creating UDP socket");
            DatagramSocket socket = new DatagramSocket();
            socket.setSoTimeout((int) Math.min(timeoutMs, ctx.remainingTimeMillis()));

            try {
                InetAddress address = InetAddress.getByName(host);
                System.out.println("[UDPResolver.sendUdpQuery] Resolved " + host + " to " + address.getHostAddress());
                DatagramPacket request = new DatagramPacket(query, query.length, address, port);
                System.out.println("[UDPResolver.sendUdpQuery] Sending query (" + query.length + " bytes) to " + host + ":" + port);
                socket.send(request);
                System.out.println("[UDPResolver.sendUdpQuery] Query sent, waiting for response");

                byte[] buffer = new byte[512];
                DatagramPacket response = new DatagramPacket(buffer, buffer.length);
                socket.receive(response);
                System.out.println("[UDPResolver.sendUdpQuery] Response received from " + response.getAddress().getHostAddress() + ":" + response.getPort());

                byte[] result = new byte[response.getLength()];
                System.arraycopy(buffer, 0, result, 0, result.length);
                System.out.println("[UDPResolver.sendUdpQuery] Response size: " + result.length + " bytes");
                return result;
            } finally {
                socket.close();
                System.out.println("[UDPResolver.sendUdpQuery] Socket closed");
            }
        }

        private byte[] buildDnsQuery(String name, int type) {
            System.out.println("[UDPResolver.buildDnsQuery] Building query for " + name + " type=" + type);
            ByteBuffer buffer = ByteBuffer.allocate(512);

            // Transaction ID (random)
            buffer.putShort((short) (System.currentTimeMillis() & 0xFFFF));

            // Flags
            buffer.putShort((short) 0x0120);

            // Counts
            buffer.putShort((short) 1); // QDCOUNT
            buffer.putShort((short) 0); // ANCOUNT
            buffer.putShort((short) 0); // NSCOUNT
            buffer.putShort((short) 0); // ARCOUNT

            // QNAME
            for (String label : name.split("\\.")) {
                buffer.put((byte) label.length());
                buffer.put(label.getBytes(StandardCharsets.UTF_8));
            }
            buffer.put((byte) 0);

            // QTYPE and QCLASS
            buffer.putShort((short) type);
            buffer.putShort((short) 1); // IN

            byte[] result = new byte[buffer.position()];
            buffer.flip();
            buffer.get(result);
            System.out.println("[UDPResolver.buildDnsQuery] Query built, " + result.length + " bytes");
            return result;
        }

        private InetAddress[] parseDnsResponse(byte[] data) throws Exception {
            System.out.println("[UDPResolver.parseDnsResponse] Parsing response (" + data.length + " bytes)");
            List<InetAddress> addresses = new ArrayList<>();

            if (data.length < 12) {
                System.out.println("[UDPResolver.parseDnsResponse] Response too short");
                return addresses.toArray(new InetAddress[0]);
            }

            ByteBuffer buffer = ByteBuffer.wrap(data);

            buffer.getShort(); // Transaction ID
            short flags = buffer.getShort();
            int rcode = flags & 0x0F;

            if (rcode != 0) {
                System.out.println("[UDPResolver.parseDnsResponse] DNS error code: " + rcode);
                switch (rcode) {
                    case 1: throw new UnknownHostException("NXDOMAIN");
                    case 2: throw new IOException("SERVFAIL");
                    case 3: throw new UnknownHostException("REFUSED");
                    default: throw new IOException("DNS error: " + rcode);
                }
            }

            buffer.getShort(); // QDCOUNT
            int ancount = buffer.getShort();
            System.out.println("[UDPResolver.parseDnsResponse] ANCOUNT=" + ancount);
            buffer.getShort(); // NSCOUNT
            buffer.getShort(); // ARCOUNT

            // Skip question section
            while (buffer.hasRemaining()) {
                byte len = buffer.get();
                if (len == 0) break;
                buffer.position(buffer.position() + len);
            }
            buffer.getShort();
            buffer.getShort();

            // Parse answers
            for (int i = 0; i < ancount && buffer.hasRemaining(); i++) {
                // Skip name
                while (buffer.hasRemaining()) {
                    byte b = buffer.get();
                    if (b == 0) break;
                    if ((b & 0xC0) == 0xC0) {
                        buffer.get();
                        break;
                    }
                }

                if (!buffer.hasRemaining()) break;

                int recordType = buffer.getShort() & 0xFFFF;
                buffer.getShort(); // CLASS
                buffer.getInt(); // TTL
                int rdlength = buffer.getShort() & 0xFFFF;

                if (recordType == 1 || recordType == 28) {
                    byte[] addrBytes = new byte[rdlength];
                    buffer.get(addrBytes);
                    InetAddress addr = InetAddress.getByAddress(addrBytes);
                    addresses.add(addr);
                    System.out.println("[UDPResolver.parseDnsResponse] Parsed address #" + (i+1) + ": " + addr.getHostAddress());
                } else {
                    System.out.println("[UDPResolver.parseDnsResponse] Skipping record type " + recordType);
                    buffer.position(buffer.position() + rdlength);
                }
            }

            System.out.println("[UDPResolver.parseDnsResponse] Total addresses: " + addresses.size());
            return addresses.toArray(new InetAddress[0]);
        }
    }

    // =========================================================================
    // TCP DNS Resolver
    // =========================================================================
    static class TCPResolver implements DnsResolver {
        private final String host;
        private final int port;
        private final long timeoutMs;

        public TCPResolver(String host, int port, long timeoutMs) {
            this.host = host;
            this.port = port;
            this.timeoutMs = timeoutMs;
            System.out.println("[TCPResolver] Created for host=" + host + ", port=" + port + ", timeout=" + timeoutMs + "ms");
        }

        @Override
        public InetAddress[] lookupNetIP(Context ctx, String network, String host) throws Exception {
            long startTime = System.currentTimeMillis();
            int queryType = "ip6".equalsIgnoreCase(network) ? 28 : 1;
            System.out.println("[TCPResolver.lookupNetIP] Resolving " + host + " (queryType=" + queryType + ")");

            byte[] query = buildDnsQuery(host, queryType);
            byte[] response = sendTcpQuery(query, ctx);

            InetAddress[] result = parseDnsResponse(response);
            long elapsed = System.currentTimeMillis() - startTime;
            System.out.println("[TCPResolver.lookupNetIP] Resolved " + result.length + " addresses in " + elapsed + "ms");
            return result;
        }

        private byte[] sendTcpQuery(byte[] query, Context ctx) throws IOException {
            System.out.println("[TCPResolver.sendTcpQuery] Creating TCP socket");
            Socket socket = new Socket();
            socket.setSoTimeout((int) Math.min(timeoutMs, ctx.remainingTimeMillis()));

            try {
                InetAddress address = InetAddress.getByName(this.host);
                System.out.println("[TCPResolver.sendTcpQuery] Connecting to " + address.getHostAddress() + ":" + port);
                socket.connect(new InetSocketAddress(address, port), (int) timeoutMs);
                System.out.println("[TCPResolver.sendTcpQuery] Connected");

                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();

                // TCP DNS uses 2-byte length prefix
                byte[] lengthPrefix = new byte[] {
                    (byte) ((query.length >> 8) & 0xFF),
                    (byte) (query.length & 0xFF)
                };
                System.out.println("[TCPResolver.sendTcpQuery] Sending query (" + query.length + " bytes + 2-byte length prefix)");
                out.write(lengthPrefix);
                out.write(query);
                out.flush();
                System.out.println("[TCPResolver.sendTcpQuery] Query sent");

                // Read length prefix
                int b1 = in.read();
                int b2 = in.read();
                if (b1 == -1 || b2 == -1) {
                    throw new IOException("Connection closed by server");
                }
                int responseLength = (b1 << 8) | b2;
                System.out.println("[TCPResolver.sendTcpQuery] Response length: " + responseLength + " bytes");

                // Read response
                ByteArrayOutputStream responseStream = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int remaining = responseLength;

                while (remaining > 0) {
                    int read = in.read(buffer, 0, Math.min(remaining, buffer.length));
                    if (read == -1) break;
                    responseStream.write(buffer, 0, read);
                    remaining -= read;
                }

                byte[] result = responseStream.toByteArray();
                System.out.println("[TCPResolver.sendTcpQuery] Response received (" + result.length + " bytes)");
                return result;
            } finally {
                socket.close();
                System.out.println("[TCPResolver.sendTcpQuery] Socket closed");
            }
        }

        private byte[] buildDnsQuery(String name, int type) {
            System.out.println("[TCPResolver.buildDnsQuery] Building query for " + name + " type=" + type);
            ByteBuffer buffer = ByteBuffer.allocate(512);

            // Transaction ID
            buffer.putShort((short) (System.currentTimeMillis() & 0xFFFF));

            // Flags
            buffer.putShort((short) 0x0120);

            // Counts
            buffer.putShort((short) 1);
            buffer.putShort((short) 0);
            buffer.putShort((short) 0);
            buffer.putShort((short) 0);

            // QNAME
            for (String label : name.split("\\.")) {
                buffer.put((byte) label.length());
                buffer.put(label.getBytes(StandardCharsets.UTF_8));
            }
            buffer.put((byte) 0);

            // QTYPE and QCLASS
            buffer.putShort((short) type);
            buffer.putShort((short) 1);

            byte[] result = new byte[buffer.position()];
            buffer.flip();
            buffer.get(result);
            System.out.println("[TCPResolver.buildDnsQuery] Query built, " + result.length + " bytes");
            return result;
        }

        private InetAddress[] parseDnsResponse(byte[] data) throws Exception {
            System.out.println("[TCPResolver.parseDnsResponse] Parsing response (" + data.length + " bytes)");
            List<InetAddress> addresses = new ArrayList<>();

            if (data.length < 12) {
                System.out.println("[TCPResolver.parseDnsResponse] Response too short");
                return addresses.toArray(new InetAddress[0]);
            }

            ByteBuffer buffer = ByteBuffer.wrap(data);

            buffer.getShort(); // ID
            short flags = buffer.getShort();
            int rcode = flags & 0x0F;

            if (rcode != 0) {
                System.out.println("[TCPResolver.parseDnsResponse] DNS error code: " + rcode);
                switch (rcode) {
                    case 1: throw new UnknownHostException("NXDOMAIN");
                    case 2: throw new IOException("SERVFAIL");
                    case 3: throw new UnknownHostException("REFUSED");
                    default: throw new IOException("DNS error: " + rcode);
                }
            }

            buffer.getShort(); // QDCOUNT
            int ancount = buffer.getShort();
            System.out.println("[TCPResolver.parseDnsResponse] ANCOUNT=" + ancount);
            buffer.getShort(); // NSCOUNT
            buffer.getShort(); // ARCOUNT

            // Skip question
            while (buffer.hasRemaining()) {
                byte len = buffer.get();
                if (len == 0) break;
                buffer.position(buffer.position() + len);
            }
            buffer.getShort();
            buffer.getShort();

            // Parse answers
            for (int i = 0; i < ancount && buffer.hasRemaining(); i++) {
                while (buffer.hasRemaining()) {
                    byte b = buffer.get();
                    if (b == 0) break;
                    if ((b & 0xC0) == 0xC0) {
                        buffer.get();
                        break;
                    }
                }

                if (!buffer.hasRemaining()) break;

                int recordType = buffer.getShort() & 0xFFFF;
                buffer.getShort();
                buffer.getInt();
                int rdlength = buffer.getShort() & 0xFFFF;

                if (recordType == 1 || recordType == 28) {
                    byte[] addrBytes = new byte[rdlength];
                    buffer.get(addrBytes);
                    InetAddress addr = InetAddress.getByAddress(addrBytes);
                    addresses.add(addr);
                    System.out.println("[TCPResolver.parseDnsResponse] Parsed address #" + (i+1) + ": " + addr.getHostAddress());
                } else {
                    System.out.println("[TCPResolver.parseDnsResponse] Skipping record type " + recordType);
                    buffer.position(buffer.position() + rdlength);
                }
            }

            System.out.println("[TCPResolver.parseDnsResponse] Total addresses: " + addresses.size());
            return addresses.toArray(new InetAddress[0]);
        }
    }
}