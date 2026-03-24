package com.jhola.proxy;

import com.jhola.proxy.cli.CLIArgs;
import com.jhola.proxy.connection.dns.*;
import com.jhola.proxy.dialer.*;
import com.jhola.proxy.local.util.CondLogger;
import com.jhola.proxy.local.util.LogWriter;
import com.jhola.proxy.model.*;
import com.jhola.proxy.service.*;
import okhttp3.OkHttpClient;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.util.Base64;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.io.IOException;

public class Main {
    public static final String VERSION = "0.0.1";

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String[] args) {
        CLIArgs cliArgs = CLIArgs.parse(args);

        if (cliArgs.showVersion) {
            System.out.println(VERSION);
            return 0;
        }

        LogWriter logWriter = new LogWriter(new PrintWriter(System.err));

        CondLogger mainLogger = new CondLogger(
            java.util.logging.Logger.getLogger("MAIN"), cliArgs.verbosity);
        CondLogger credLogger = new CondLogger(
            java.util.logging.Logger.getLogger("CRED"), cliArgs.verbosity);
        CondLogger proxyLogger = new CondLogger(
            java.util.logging.Logger.getLogger("PROXY"), cliArgs.verbosity);

        OkHttpClient versionCheckHttpClient = createBaseHttpClient(
            cliArgs, mainLogger, false);
        if (versionCheckHttpClient == null) return 15;

        if (cliArgs.listCountries) {
            return printCountries(cliArgs, mainLogger, versionCheckHttpClient);
        }

        mainLogger.info("jhola-proxy client version %s is starting...", VERSION);

        String userAgent = cliArgs.userAgent;
        if (userAgent == null) {
            try {
                String chromeVer = JholaVersionService.getChromeVer(versionCheckHttpClient);
                mainLogger.info("latest Chrome version is %s", chromeVer);
                int dotIdx = chromeVer.indexOf('.');
                if (dotIdx > 0) {
                    userAgent = String.format(
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/%s.0.0.0 Safari/537.36",
                        chromeVer.substring(0, dotIdx));
                }
                mainLogger.info("discovered latest Chrome User-Agent: %s", userAgent);
            } catch (Exception e) {
                mainLogger.critical("Can't detect latest Chrome version. " +
                    "Try to specify proper user agent with -user-agent parameter. Error: %s",
                    e.getMessage());
                return 8;
            }
        }
        JholaApiClient.setUserAgent(userAgent);

        if (cliArgs.extVer == null || cliArgs.extVer.isEmpty()) {
            try {
                String extVer = JholaVersionService.getExtVer(
                    versionCheckHttpClient, null, CLIArgs.HOLA_EXT_STORE_ID);
                mainLogger.info("discovered latest browser extension version: %s", extVer);
                cliArgs.extVer = extVer;
            } catch (Exception e) {
                mainLogger.critical("Can't detect latest browser extension version. " +
                    "Try to specify -ext-ver parameter. Error: %s", e.getMessage());
                return 8;
            }
            mainLogger.warning("Detected latest extension version: \"%s\". " +
                "Pass -ext-ver parameter to skip resolve and speedup startup", cliArgs.extVer);
        }

        if (cliArgs.listProxies) {
            return printProxies(cliArgs, mainLogger, versionCheckHttpClient);
        }

        // Create HTTP client that optionally routes through upstream proxy
        OkHttpClient baseHttpClient = createBaseHttpClient(
            cliArgs, mainLogger, true);
        if (baseHttpClient == null) return 15;

        mainLogger.info("Constructing fallback DNS upstream...");
        DnsResolver resolver;
        try {
            resolver = ParallelDnsResolver.fromURLs(baseHttpClient, cliArgs.resolver.toArray(new String[0]));
        } catch (Exception e) {
            mainLogger.critical("Unable to instantiate DNS resolver: %s", e.getMessage());
            return 6;
        }

        // Obtain credentials (uuid, session key) and tunnel list.
        JholaAuthManager.CredServiceResult credResult;
        try {
            credResult = JholaAuthManager.run(
                cliArgs.rotate, cliArgs.timeout, cliArgs.extVer, cliArgs.country,
                cliArgs.proxyType, credLogger, cliArgs.backoffInitial,
                cliArgs.backoffDeadline, baseHttpClient);
        } catch (Exception e) {
            mainLogger.critical("Credentials service failed: %s", e.getMessage());
            return 4;
        }

        NetworkDialer baseDialer = new DefaultContextDialer(baseHttpClient, credResult.authProvider());

        JholaTunnelEndpoint endpoint;
        try {
            endpoint = getEndpoint(credResult.tunnels(), cliArgs.proxyType,
                cliArgs.useTrial, cliArgs.forcePortField);
        } catch (Exception e) {
            mainLogger.critical("Unable to determine proxy endpoint: %s", e.getMessage());
            return 5;
        }

        X509TrustManager trustManager = extractTrustManager(baseHttpClient);

        System.out.println("DEBUG [Main]: Endpoint configuration:");
        System.out.println("DEBUG [Main]:   netAddr (proxy IP:port): " + endpoint.netAddr());
        System.out.println("DEBUG [Main]:   tlsName (SNI): " + endpoint.tlsName());
        System.out.println("DEBUG [Main]:   url: " + endpoint.uri());
        System.out.println("DEBUG [Main]:   cliArgs.hideSNI: " + cliArgs.hideSNI);
        System.out.println("DEBUG [Main]:   cliArgs.proxy (HTTP proxy for base client): " + cliArgs.upstreamProxy);
        System.out.println("DEBUG [Main]:   baseDialer class: " + baseDialer.getClass().getName());

        NetworkDialer handlerDialer = new UpstreamServiceDialer(
            endpoint.netAddr(), endpoint.tlsName(), trustManager,
            credResult.authProvider(), cliArgs.hideSNI, baseDialer);
        NetworkDialer requestDialer = new JholaPeerTlsDialer(
            endpoint.netAddr(), endpoint.tlsName(), trustManager, cliArgs.hideSNI, baseDialer);

        System.out.println("DEBUG [Main]: Dialer configuration:");
        System.out.println("DEBUG [Main]:   handlerDialer: " + handlerDialer.getClass().getName());
        System.out.println("DEBUG [Main]:   requestDialer: " + requestDialer.getClass().getName());

		mainLogger.info("Endpoint: %s", endpoint.uri());
		mainLogger.info("Starting proxy server...");

		// LocalGatewayHandler handler = new LocalGatewayHandler(
		//     handlerDialer, requestDialer, credResult.authProvider(), resolver, proxyLogger);

		// Parse bind address
		String[] bindParts = cliArgs.bindAddress.split(":");
		String bindHost = bindParts[0];
		int bindPort = bindParts.length > 1 ? Integer.parseInt(bindParts[1]) : 8080;

		// Start the new ProxyServer
		ProxyServer proxyServer = new ProxyServer(bindHost, bindPort);
		Thread serverThread = new Thread(() -> {
			try {
				proxyServer.start();
			} catch (IOException e) {
				mainLogger.critical("Failed to start proxy server: %s", e.getMessage());
			}
		}, "ProxyServer-Main");
		serverThread.start();

		mainLogger.info("Proxy server listening on %s:%d", bindHost, bindPort);
		mainLogger.info("Init complete.");

		// Wait for server thread
		try {
			serverThread.join();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}

		mainLogger.info("Shutting down...");
		proxyServer.shutdown();
		baseHttpClient.dispatcher().executorService().shutdown();
		baseHttpClient.connectionPool().evictAll();
		if (versionCheckHttpClient != baseHttpClient) {
			versionCheckHttpClient.dispatcher().executorService().shutdown();
			versionCheckHttpClient.connectionPool().evictAll();
		}

		/*
        mainLogger.info("Endpoint: %s", endpoint.uri());
        mainLogger.info("Starting proxy server...");

        LocalGatewayHandler handler = new LocalGatewayHandler(
            handlerDialer, requestDialer, credResult.authProvider(), resolver, proxyLogger);

        try {
            String[] bindParts = cliArgs.bindAddress.split(":");
            String bindHost = bindParts[0];
            int bindPort = bindParts.length > 1 ? Integer.parseInt(bindParts[1]) : 8080;

            HttpServer server = HttpServer.create(
                new InetSocketAddress(bindHost, bindPort), 0);
            server.createContext("/", handler);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            mainLogger.info("Init complete.");

            Thread.currentThread().join();
        } catch (Exception e) {
            mainLogger.critical("Server terminated: %s", e.getMessage());
        }

        mainLogger.info("Shutting down...");
        baseHttpClient.dispatcher().executorService().shutdown();
        baseHttpClient.connectionPool().evictAll();
        if (versionCheckHttpClient != baseHttpClient) {
            versionCheckHttpClient.dispatcher().executorService().shutdown();
            versionCheckHttpClient.connectionPool().evictAll();
        }
		*/

        return 0;
    }

    private static X509TrustManager extractTrustManager(OkHttpClient client) {
        try {
            return client.sslSocketFactory() != null ?
                (X509TrustManager) TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm()).getTrustManagers()[0] : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static OkHttpClient createBaseHttpClient(CLIArgs cliArgs, CondLogger logger) {
        return createBaseHttpClient(cliArgs, logger, true);
    }

    private static OkHttpClient createBaseHttpClient(CLIArgs cliArgs, CondLogger logger,
                                                      boolean applyProxy) {
        try {
            OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(cliArgs.timeout.toMillis(), TimeUnit.MILLISECONDS)
                .readTimeout(cliArgs.timeout.toMillis(), TimeUnit.MILLISECONDS)
                .writeTimeout(cliArgs.timeout.toMillis(), TimeUnit.MILLISECONDS);

            if (cliArgs.caFile != null && !cliArgs.caFile.isEmpty()) {
                System.out.println("DEBUG [createBaseHttpClient]: Loading CA file: " + cliArgs.caFile);
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                try (InputStream is = new FileInputStream(cliArgs.caFile)) {
                    Collection<? extends java.security.cert.Certificate> certs =
                        cf.generateCertificates(is);
                    KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
                    ks.load(null, null);
                    int i = 0;
                    for (java.security.cert.Certificate cert : certs) {
                        ks.setCertificateEntry("cert" + i++, cert);
                    }
                    TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                        TrustManagerFactory.getDefaultAlgorithm());
                    tmf.init(ks);
                    X509TrustManager tm = (X509TrustManager) tmf.getTrustManagers()[0];

                    SSLContext sslContext = SSLContext.getInstance("TLS");
                    sslContext.init(null, new TrustManager[]{tm}, new SecureRandom());
                    builder.sslSocketFactory(sslContext.getSocketFactory(), tm);
                    System.out.println("DEBUG [createBaseHttpClient]: Custom CA loaded, " +
                        certs.size() + " certificates");
                }
            } else {
                System.out.println("DEBUG [createBaseHttpClient]: No custom CA file, " +
                    "using system defaults");
            }

            boolean shouldApplyProxy = applyProxy || !cliArgs.unproxiedVersionCheck;

            if (cliArgs.upstreamProxy != null && !cliArgs.upstreamProxy.isEmpty() && shouldApplyProxy) {
                System.out.println("DEBUG [createBaseHttpClient]: Using HTTP proxy: " +
                    cliArgs.upstreamProxy);
                URL proxyUrl = new URL(cliArgs.upstreamProxy);
                int proxyPort = proxyUrl.getPort() > 0 ? proxyUrl.getPort() :
                    "https".equals(proxyUrl.getProtocol()) ? 443 : 80;
                builder.proxy(new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(proxyUrl.getHost(), proxyPort)));

                if (proxyUrl.getUserInfo() != null) {
                    String encoded = Base64.getEncoder().encodeToString(
                        proxyUrl.getUserInfo().getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
                    builder.proxyAuthenticator((route, response) -> {
                        return response.request().newBuilder()
                            .header("Proxy-Authorization", "Basic " + encoded)
                            .build();
                    });
                    System.out.println("DEBUG [createBaseHttpClient]: " +
                        "Proxy authentication configured");
                }
            } else {
                if (cliArgs.unproxiedVersionCheck && !applyProxy) {
                    System.out.println("DEBUG [createBaseHttpClient]: " +
                        "Skipping proxy for version check client");
                } else {
                    System.out.println("DEBUG [createBaseHttpClient]: " +
                        "No HTTP proxy configured for base client");
                }
            }

            return builder.build();
        } catch (Exception e) {
            logger.error("Can't load CA file or create HTTP client: %s", e.getMessage());
            return null;
        }
    }


    private static int printCountries(CLIArgs args, CondLogger logger, OkHttpClient client) {
        try {
            String[] countries = JholaApiClient.vpnCountries(client);
            for (String country : countries) {
                System.out.println(country);
            }
            return 0;
        } catch (Exception e) {
            logger.error("Failed to list countries: %s", e.getMessage());
            return 1;
        }
    }

    private static int printProxies(CLIArgs args, CondLogger logger, OkHttpClient client) {
        return 0;
    }

    private static JholaTunnelEndpoint getEndpoint(JholaTunnelInfo tunnels,
            String type, boolean trial, String forcePortField) throws Exception {

        Map<String, String> ipList = tunnels.getIpList();
        if (ipList == null || ipList.isEmpty()) {
            throw new Exception("No tunnels found in API response: ip_list is null or empty");
        }

        ///Map.Entry<String, String> firstEntry = ipList.entrySet().iterator().next();

        String hostname = null;
        String ip = null;

        Map<String, String> protocols = tunnels.getProtocol();

        for (Map.Entry<String, String> entry : ipList.entrySet()) {
            String hostCandidate = entry.getKey();
            String proto = (protocols != null) ? protocols.get(hostCandidate) : null;

            if (proto != null && (proto.equalsIgnoreCase("http"))) {
                hostname = hostCandidate;
                ip = entry.getValue();
                break;
            }
        }

        if (hostname == null) {
            Map.Entry<String, String> first = ipList.entrySet().iterator().next();
            hostname = first.getKey();
            ip = first.getValue();
        }

        int port;
        String effectiveType = type;

        if (forcePortField != null && !forcePortField.isEmpty()) {
            try {
                port = Integer.parseInt(forcePortField);
                effectiveType = "skip";
            } catch (NumberFormatException e) {
                effectiveType = forcePortField;
                port = 0;
            }
        } else {
            port = 0;
        }

        if (!"skip".equals(effectiveType)) {
            JholaPortMap portMap = tunnels.getPort();
            if (portMap == null) throw new Exception("No port map in response");

            switch (effectiveType) {
                case "direct":
                case "lum":
                case "pool":
                case "virt":
                    port = trial ? portMap.getDirect() : portMap.getTrial();
                    break;
                case "peer":
                    port = trial ? portMap.getPeer() : portMap.getTrialPeer();
                    break;
                default:
                    throw new Exception("Unsupported port type: " + effectiveType);
            }
        }

        System.out.println("DEBUG [getEndpoint]:");
        System.out.println("DEBUG [getEndpoint]:   hostname (from API): " + hostname);
        System.out.println("DEBUG [getEndpoint]:   ip (from API): " + ip);
        System.out.println("DEBUG [getEndpoint]:   port: " + port);
        System.out.println("DEBUG [getEndpoint]:   effectiveType: " + effectiveType);
        System.out.println("DEBUG [getEndpoint]:   trial: " + trial);
        System.out.println("DEBUG [getEndpoint]:   Creating Endpoint with ip=" + ip +
            ", port=" + port + ", tlsName=" + hostname);

        return new JholaTunnelEndpoint(ip, port, hostname);
    }

    private static class DefaultContextDialer implements NetworkDialer {
        private final OkHttpClient httpClient;
        private final AuthProvider authProvider;

        DefaultContextDialer(OkHttpClient httpClient, AuthProvider authProvider) {
            this.httpClient = httpClient;
            this.authProvider = authProvider;
        }

        @Override
        public java.net.Socket dial(String network, String address)
                throws java.io.IOException {
            return dialContext(Context.current(), network, address);
        }

        @Override
        public java.net.Socket dialContext(Context ctx, String network, String address)
                throws java.io.IOException {
            ctx.throwIfCancelled();

            System.out.println("DEBUG [DefaultContextDialer.dialContext]:");
            System.out.println("DEBUG [DefaultContextDialer.dialContext]:   network: " + network);
            System.out.println("DEBUG [DefaultContextDialer.dialContext]:   address: " + address);
            System.out.println("DEBUG [DefaultContextDialer.dialContext]:   " +
                "httpClient.proxy: " + httpClient.proxy());

            String[] hostPort = address.split(":");
            String host = hostPort[0];
            int port = hostPort.length > 1 ? Integer.parseInt(hostPort[1]) : 80;

            Proxy proxy = httpClient.proxy();
            if (proxy != null && proxy.type() == Proxy.Type.HTTP) {
                System.out.println("DEBUG [DefaultContextDialer.dialContext]:   " +
                    "Using HTTP proxy: " + proxy);

                java.net.InetSocketAddress proxyAddr =
                    (java.net.InetSocketAddress) proxy.address();
                java.net.Socket socket = new java.net.Socket();

                int connectTimeout = (int) Math.min(ctx.remainingTimeMillis(), 30000);
                socket.connect(proxyAddr, connectTimeout);

                java.io.OutputStream out = socket.getOutputStream();
                StringBuilder connectRequest = new StringBuilder();
                connectRequest.append("CONNECT ").append(host).append(":").append(port)
                    .append(" HTTP/1.1\r\n");
                connectRequest.append("Host: ").append(host).append(":").append(port)
                    .append("\r\n");
                connectRequest.append("Proxy-Connection: Keep-Alive\r\n");

                if (authProvider != null) {
                    String auth = authProvider.get();
                    if (auth != null && !auth.isEmpty()) {
                        connectRequest.append("Proxy-Authorization: ").append(auth)
                            .append("\r\n");
                        System.out.println("DEBUG [DefaultContextDialer.dialContext]:   " +
                            "Added Proxy-Authorization header");
                    }
                }

                connectRequest.append("\r\n");
                out.write(connectRequest.toString().getBytes(
                    java.nio.charset.StandardCharsets.UTF_8));
                out.flush();

                System.out.println("DEBUG [DefaultContextDialer.dialContext]:   " +
                    "Reading CONNECT response...");

                BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

                String statusLine = reader.readLine();
                if (statusLine == null || !statusLine.startsWith("HTTP/1.1 200")) {
                    socket.close();
                    throw new IOException("Proxy tunnel failed: " + statusLine);
                }

                while (true) {
                    String line = reader.readLine();
                    if (line == null || line.isEmpty()) break;
                }

                if (!statusLine.startsWith("HTTP/1.1 200")) {
                    socket.close();
                    throw new java.io.IOException("Proxy tunnel failed: " + statusLine);
                }

                System.out.println("DEBUG [DefaultContextDialer.dialContext]:   " +
                    "Tunnel established through proxy");
                return socket;
            } else {
                java.net.Socket socket = new java.net.Socket();
                int connectTimeout = (int) Math.min(ctx.remainingTimeMillis(), 30000);
                socket.connect(new InetSocketAddress(host, port), connectTimeout);
                return socket;
            }
        }
    }
}