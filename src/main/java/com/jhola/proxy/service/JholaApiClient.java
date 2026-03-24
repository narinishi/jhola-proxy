package com.jhola.proxy.service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import okhttp3.*;
import java.io.*;
import java.util.*;

import com.jhola.proxy.model.JholaSessionInit;
import com.jhola.proxy.model.JholaTunnelInfo;

import com.jhola.proxy.fallback.FallbackConfig;
import com.jhola.proxy.fallback.FallbackConfigService;


public class JholaApiClient {
    public static final String EXT_BROWSER = "chrome";
    public static final String PRODUCT = "cws";
    public static final String CCGI_URL = "https://client.hola.org/client_cgi/";

    private static String userAgent = "Mozilla/5.0 (Linux; Android 11; Pixel 3) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36";
    private static final ObjectMapper objectMapper = new ObjectMapper();

    public static class TemporaryBanException extends Exception {
        private final FallbackConfig fallbackConfig;

        public TemporaryBanException() {
            super("Temporary ban detected");
            this.fallbackConfig = null;
        }
        public TemporaryBanException(String message) {
            super(message);
            this.fallbackConfig = null;
        }
        public TemporaryBanException(String message, FallbackConfig fallbackConfig) {
            super(message);
            this.fallbackConfig = fallbackConfig;
        }

        public FallbackConfig getFallbackConfig() {
            return fallbackConfig;
        }
    }

    public static class PermanentBanException extends Exception {
        public PermanentBanException() {
            super("Permanent ban detected");
        }
        public PermanentBanException(String message) {
            super(message);
        }
    }

    // Wrapper method that auto-switches to fallback on temporary ban
    public static SessionInitResult backgroundInitWithFallback(OkHttpClient client, String extVer,
                                                                String userUUID) throws Exception {
        System.out.println("DEBUG [JholaApiClient.backgroundInitWithFallback]: === BEGIN ===");

        try {
            JholaSessionInit sessionInit = backgroundInit(client, extVer, userUUID);
            System.out.println("DEBUG [JholaApiClient.backgroundInitWithFallback]: Normal init successful");
            System.out.println("DEBUG [JholaApiClient.backgroundInitWithFallback]: === END ===");
            return new SessionInitResult(sessionInit, null);

        } catch (TemporaryBanException e) {
            System.out.println("DEBUG [JholaApiClient.backgroundInitWithFallback]: Temporary ban detected!");
            System.out.println("DEBUG [JholaApiClient.backgroundInitWithFallback]: Switching to fallback configuration...");

            FallbackConfig fallbackConfig = FallbackConfigService.refreshFallbackConfig(client);
            System.out.println("DEBUG [JholaApiClient.backgroundInitWithFallback]: Fallback config loaded with " +
                (fallbackConfig.getAgents() != null ? fallbackConfig.getAgents().size() : 0) + " agents");
            System.out.println("DEBUG [JholaApiClient.backgroundInitWithFallback]: === END ===");

            return new SessionInitResult(null, fallbackConfig);
        }
    }

    // Wrapper method that auto-switches to fallback on temporary ban
    public static TunnelResult zgetTunnelsWithFallback(OkHttpClient client,
                                                         String userUUID,
                                                         long sessionKey,
                                                         String extVer,
                                                         String country,
                                                         String proxyType,
                                                         int limit) throws Exception {
        System.out.println("DEBUG [JholaApiClient.zgetTunnelsWithFallback]: === BEGIN ===");

        try {
            JholaTunnelInfo tunnelInfo = zgetTunnels(client, userUUID, sessionKey, extVer, country, proxyType, limit);
            System.out.println("DEBUG [JholaApiClient.zgetTunnelsWithFallback]: Normal tunnel fetch successful");
            System.out.println("DEBUG [JholaApiClient.zgetTunnelsWithFallback]: === END ===");
            return new TunnelResult(tunnelInfo, null);

        } catch (TemporaryBanException e) {
            System.out.println("DEBUG [JholaApiClient.zgetTunnelsWithFallback]: Temporary ban detected!");
            System.out.println("DEBUG [JholaApiClient.zgetTunnelsWithFallback]: Switching to fallback configuration...");

            FallbackConfig fallbackConfig = FallbackConfigService.refreshFallbackConfig(client);
            System.out.println("DEBUG [JholaApiClient.zgetTunnelsWithFallback]: Fallback config loaded with " +
                (fallbackConfig.getAgents() != null ? fallbackConfig.getAgents().size() : 0) + " agents");
            System.out.println("DEBUG [JholaApiClient.zgetTunnelsWithFallback]: === END ===");

            return new TunnelResult(null, fallbackConfig);
        }
    }

    // Result holder for backgroundInit with fallback support
    public static class SessionInitResult {
        private final JholaSessionInit sessionInit;
        private final FallbackConfig fallbackConfig;

        public SessionInitResult(JholaSessionInit sessionInit, FallbackConfig fallbackConfig) {
            this.sessionInit = sessionInit;
            this.fallbackConfig = fallbackConfig;
        }

        public boolean usingFallback() {
            return fallbackConfig != null;
        }

        public JholaSessionInit getSessionInit() {
            return sessionInit;
        }

        public FallbackConfig getFallbackConfig() {
            return fallbackConfig;
        }
    }

    // Result holder for zgetTunnels with fallback support
    public static class TunnelResult {
        private final JholaTunnelInfo tunnelInfo;
        private final FallbackConfig fallbackConfig;

        public TunnelResult(JholaTunnelInfo tunnelInfo, FallbackConfig fallbackConfig) {
            this.tunnelInfo = tunnelInfo;
            this.fallbackConfig = fallbackConfig;
        }

        public boolean usingFallback() {
            return fallbackConfig != null;
        }

        public JholaTunnelInfo getTunnelInfo() {
            return tunnelInfo;
        }

        public FallbackConfig getFallbackConfig() {
            return fallbackConfig;
        }
    }

    public static String[] vpnCountries(OkHttpClient client) throws Exception {
        String targetUrl = CCGI_URL + "vpn_countries.json";
        System.out.println("DEBUG [JholaApiClient.vpnCountries]: === BEGIN ===");
        System.out.println("DEBUG [JholaApiClient.vpnCountries]: URL: " + targetUrl);
        System.out.println("DEBUG [JholaApiClient.vpnCountries]: User-Agent: " + userAgent);
        System.out.println("DEBUG [JholaApiClient.vpnCountries]: Client proxy: " + client.proxy());

        Request request = new Request.Builder()
            .url(targetUrl)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .build();

        System.out.println("DEBUG [JholaApiClient.vpnCountries]: Request headers:");
        Headers headers = request.headers();
        for (int i = 0; i < headers.size(); i++) {
            System.out.println("DEBUG [JholaApiClient.vpnCountries]:   " +
                headers.name(i) + ": " + headers.value(i));
        }

        try (Response response = client.newCall(request).execute()) {
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: Response code: " + response.code());
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: Response message: " + response.message());
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: Response headers:");
            Headers respHeaders = response.headers();
            for (int i = 0; i < respHeaders.size(); i++) {
                System.out.println("DEBUG [JholaApiClient.vpnCountries]:   " +
                    respHeaders.name(i) + ": " + respHeaders.value(i));
            }

            if (!response.isSuccessful()) {
                String errBody = "";
                try { errBody = response.body().string(); } catch (Exception ignored) {}
                System.out.println("DEBUG [JholaApiClient.vpnCountries]: ERROR body: " + errBody);
                throw new IOException("Bad HTTP response: " + response.code());
            }
            String body = response.body().string();
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: Response body length: " +
                (body != null ? body.length() : "null"));
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: Response body (first 500 chars): " +
                (body != null && body.length() > 500 ? body.substring(0, 500) + "..." : body));

            String[] countries = parseJsonArray(body);
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: Parsed countries count: " +
                (countries != null ? countries.length : "null"));

            List<String> result = new ArrayList<>(Arrays.asList(countries));
            if (result.contains("uk")) {
                result.add("gb");
                System.out.println("DEBUG [JholaApiClient.vpnCountries]: Added 'gb' for 'uk'");
            }

            Set<String> unique = new TreeSet<>(String::compareToIgnoreCase);
            unique.addAll(result);
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: Final unique countries count: " + unique.size());
            System.out.println("DEBUG [JholaApiClient.vpnCountries]: === END ===");

            return unique.toArray(new String[0]);
        }
    }

    public static JholaSessionInit backgroundInit(OkHttpClient client, String extVer,
                                                String userUUID) throws Exception {
        System.out.println("DEBUG [JholaApiClient.backgroundInit]: === BEGIN ===");
        System.out.println("DEBUG [JholaApiClient.backgroundInit]: extVer: " + extVer);
        System.out.println("DEBUG [JholaApiClient.backgroundInit]: userUUID: " + userUUID);
        System.out.println("DEBUG [JholaApiClient.backgroundInit]: Client proxy: " + client.proxy());

        HttpUrl.Builder urlBuilder = HttpUrl.parse(CCGI_URL + "background_init").newBuilder();
        if (userUUID != null && !userUUID.isEmpty()) {
            urlBuilder.addQueryParameter("uuid", userUUID);
            System.out.println("DEBUG [JholaApiClient.backgroundInit]: Added UUID query param");
        }

        String builtUrl = urlBuilder.build().toString();
        System.out.println("DEBUG [JholaApiClient.backgroundInit]: Full URL: " + builtUrl);

        RequestBody formBody = new FormBody.Builder()
            .add("login", "1")
            .add("ver", extVer)
            .build();

        System.out.println("DEBUG [JholaApiClient.backgroundInit]: Form body:");
        FormBody fb = (FormBody) formBody;
        for (int i = 0; i < fb.size(); i++) {
            System.out.println("DEBUG [JholaApiClient.backgroundInit]:   " +
                fb.name(i) + " = " + fb.value(i));
        }

        Request request = new Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .post(formBody)
            .build();

        System.out.println("DEBUG [JholaApiClient.backgroundInit]: Request headers:");
        Headers headers = request.headers();
        for (int i = 0; i < headers.size(); i++) {
            System.out.println("DEBUG [JholaApiClient.backgroundInit]:   " +
                headers.name(i) + ": " + headers.value(i));
        }

        try (Response response = client.newCall(request).execute()) {
            System.out.println("DEBUG [JholaApiClient.backgroundInit]: Response code: " + response.code());
            System.out.println("DEBUG [JholaApiClient.backgroundInit]: Response message: " + response.message());
            System.out.println("DEBUG [JholaApiClient.backgroundInit]: Response headers:");
            Headers respHeaders = response.headers();
            for (int i = 0; i < respHeaders.size(); i++) {
                System.out.println("DEBUG [JholaApiClient.backgroundInit]:   " +
                    respHeaders.name(i) + ": " + respHeaders.value(i));
            }

            if (!response.isSuccessful()) {
                String errBody = "";
                try { errBody = response.body().string(); } catch (Exception ignored) {}
                System.out.println("DEBUG [JholaApiClient.backgroundInit]: ERROR body: " + errBody);
                throw new IOException("Bad HTTP response: " + response.code());
            }

            String responseBody = response.body().string();
            System.out.println("DEBUG [JholaApiClient.backgroundInit]: Response body length: " +
                (responseBody != null ? responseBody.length() : "null"));
            System.out.println("DEBUG [JholaApiClient.backgroundInit]: Response body: " + responseBody);

            JholaSessionInit result = objectMapper.readValue(responseBody, JholaSessionInit.class);

            System.out.println("DEBUG [JholaApiClient.backgroundInit]: Parsed response:");
            System.out.println("DEBUG [JholaApiClient.backgroundInit]:   ver: " + result.getVer());
            System.out.println("DEBUG [JholaApiClient.backgroundInit]:   key: " + result.getKey());
            System.out.println("DEBUG [JholaApiClient.backgroundInit]:   country: " + result.getCountry());
            System.out.println("DEBUG [JholaApiClient.backgroundInit]:   blocked: " + result.isBlocked());
            System.out.println("DEBUG [JholaApiClient.backgroundInit]:   permanent: " + result.isPermanent());

            // Check for ban status BEFORE returning
            if (result.isBlocked()) {
                System.out.println("DEBUG [JholaApiClient.backgroundInit]: *** USER IS BLOCKED! ***");
                if (result.isPermanent()) {
                    System.out.println("DEBUG [JholaApiClient.backgroundInit]:   Ban type: PERMANENT");
                    throw new PermanentBanException("Permanent ban detected");
                } else {
                    System.out.println("DEBUG [JholaApiClient.backgroundInit]:   Ban type: TEMPORARY");
					FallbackConfig fallback = null;
					try {
						fallback = FallbackConfigService.getFallbackConfig(client);
					} catch (Exception fallbackErr) {
						System.out.println("DEBUG: Failed to prefetch fallback config: " + fallbackErr.getMessage());
					}
					throw new TemporaryBanException("Temporary ban detected", fallback);
                }
            }

            if (result.getKey() == 0) {
                System.out.println("DEBUG [JholaApiClient.backgroundInit]: *** WARNING: Session key is 0! ***");
            }

            System.out.println("DEBUG [JholaApiClient.backgroundInit]: === END ===");
            return result;
        }
    }

    public static JholaTunnelInfo zgetTunnels(OkHttpClient client,
                                                  String userUUID,
                                                  long sessionKey,
                                                  String extVer,
                                                  String country,
                                                  String proxyType,
                                                  int limit) throws Exception {
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: === BEGIN ===");
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: userUUID: " + userUUID);
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: sessionKey: " + sessionKey);
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: extVer: " + extVer);
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: country: " + country);
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: proxyType: " + proxyType);
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: limit: " + limit);
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Client proxy: " + client.proxy());

        String countryParam = mapCountry(country, proxyType);
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Mapped country param: " + countryParam);

        HttpUrl.Builder urlBuilder = HttpUrl.parse(CCGI_URL + "zgettunnels").newBuilder();
        urlBuilder.addQueryParameter("country", countryParam);
        urlBuilder.addQueryParameter("limit", String.valueOf(limit));
        urlBuilder.addQueryParameter("ping_id", String.valueOf(Math.random()));
        urlBuilder.addQueryParameter("ext_ver", extVer);
        urlBuilder.addQueryParameter("browser", EXT_BROWSER);
        urlBuilder.addQueryParameter("product", PRODUCT);
        urlBuilder.addQueryParameter("uuid", userUUID);
        urlBuilder.addQueryParameter("session_key", String.valueOf(sessionKey));
        urlBuilder.addQueryParameter("is_premium", "0");

        String builtUrl = urlBuilder.build().toString();
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Full URL: " + builtUrl);

        HttpUrl parsedUrl = urlBuilder.build();
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Query parameters:");
        for (String name : parsedUrl.queryParameterNames()) {
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   " + name +
                " = " + parsedUrl.queryParameter(name));
        }

        // TODO: find non-deprecated alternative to create
        RequestBody emptyBody = RequestBody.create(null, new byte[0]);

        Request request = new Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .post(emptyBody)
            .build();

        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Request headers:");
        Headers headers = request.headers();
        for (int i = 0; i < headers.size(); i++) {
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   " +
                headers.name(i) + ": " + headers.value(i));
        }
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Request method: " + request.method());
        System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Request body content-length: " +
            (request.body() != null ? request.body().contentLength() : "null"));

        try (Response response = client.newCall(request).execute()) {
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Response code: " + response.code());
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Response message: " + response.message());
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Response headers:");
            Headers respHeaders = response.headers();
            for (int i = 0; i < respHeaders.size(); i++) {
                System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   " +
                    respHeaders.name(i) + ": " + respHeaders.value(i));
            }

            if (!response.isSuccessful()) {
                String errBody = "";
                try { errBody = response.body().string(); } catch (Exception ignored) {}
                System.out.println("DEBUG [JholaApiClient.zgetTunnels]: ERROR body: " + errBody);
                throw new IOException("Bad HTTP response: " + response.code());
            }

            String body = response.body().string();
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Response body length: " +
                (body != null ? body.length() : "null"));

            if (body == null || body.isEmpty()) {
                System.out.println("DEBUG [JholaApiClient.zgetTunnels]: *** EMPTY RESPONSE ***");
                throw new IOException("Empty response");
            }

            System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Response body: " + body);

            JholaTunnelInfo result = objectMapper.readValue(body, JholaTunnelInfo.class);

            System.out.println("DEBUG [JholaApiClient.zgetTunnels]: Parsed response:");
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   agentKey: " +
                (result.getAgentKey() != null ?
                    (result.getAgentKey().length() > 20 ?
                        result.getAgentKey().substring(0, 20) + "...(len=" +
                        result.getAgentKey().length() + ")" : result.getAgentKey()) : "null"));
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   ipList: " + result.getIpList());
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   port: " + result.getPort());
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   protocol: " + result.getProtocol());
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   agentTypes: " + result.getAgentTypes());
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   vendor: " + result.getVendor());
            System.out.println("DEBUG [JholaApiClient.zgetTunnels]:   ztun: " + result.getZtun());

            if (result.getIpList() == null || result.getIpList().isEmpty()) {
                System.out.println("DEBUG [JholaApiClient.zgetTunnels]: *** WARNING: ip_list is null or empty! ***");
            }
            if (result.getAgentKey() == null || result.getAgentKey().isEmpty()) {
                System.out.println("DEBUG [JholaApiClient.zgetTunnels]: *** WARNING: agent_key is null or empty! ***");
            }
            if (result.getPort() == null) {
                System.out.println("DEBUG [JholaApiClient.zgetTunnels]: *** WARNING: port map is null! ***");
            }

            System.out.println("DEBUG [JholaApiClient.zgetTunnels]: === END ===");
            return result;
        }
    }

    private static String mapCountry(String country, String proxyType) {
        String mapped = switch (proxyType) {
            case "lum" -> country + ".pool_lum_" + country + "_shared";
            case "virt" -> country + ".pool_virt_pool_" + country;
            case "peer" -> country;
            case "pool" -> country + ".pool";
            default -> country;
        };
        System.out.println("DEBUG [JholaApiClient.mapCountry]: country=" + country +
            ", proxyType=" + proxyType + " -> " + mapped);
        return mapped;
    }

    private static String[] parseJsonArray(String json) throws IOException {
        System.out.println("DEBUG [JholaApiClient.parseJsonArray]: Parsing JSON length: " +
            (json != null ? json.length() : "null"));
        String[] result = objectMapper.readValue(json, new TypeReference<String[]>() {});
        System.out.println("DEBUG [JholaApiClient.parseJsonArray]: Parsed " +
            (result != null ? result.length : 0) + " elements");
        return result;
    }

    public static void setUserAgent(String ua) {
        System.out.println("DEBUG [JholaApiClient.setUserAgent]: Setting User-Agent: " + ua);
        userAgent = ua;
    }
}