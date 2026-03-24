package com.jhola.proxy.fallback;

import okhttp3.OkHttpClient;
import tools.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Service to fetch and cache fallback proxy configuration from backup URLs.
 * This replicates the Go fallback mechanism from holaapi.go.
 */
public class FallbackConfigService {
    // Fallback URLs - the S3 URL is the primary one we need to add
    private static final String[] FALLBACK_CONF_URLS = {
        "https://vdkd6nz8qr.s3.amazonaws.com/cloud_failover.conf"
    };

    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final Random random = new Random();

    private static final AtomicReference<FallbackConfig> cachedConfig = new AtomicReference<>();
    private static final Object lock = new Object();

    /**
     * Fetch fallback configuration, optionally using a cached non-expired config.
     */
    public static FallbackConfig getFallbackConfig(OkHttpClient client) throws Exception {
        FallbackConfig cached = cachedConfig.get();
        if (cached != null && !cached.expired()) {
            return cached.shuffled();
        }

        synchronized (lock) {
            // Double-check after acquiring lock
            cached = cachedConfig.get();
            if (cached != null && !cached.expired()) {
                return cached.shuffled();
            }

            FallbackConfig newConfig = fetchFallbackConfig(client);
            cachedConfig.set(newConfig);
            return newConfig.shuffled();
        }
    }

    /**
     * Force refresh the cached config.
     */
    public static FallbackConfig refreshFallbackConfig(OkHttpClient client) throws Exception {
        synchronized (lock) {
            FallbackConfig newConfig = fetchFallbackConfig(client);
            cachedConfig.set(newConfig);
            return newConfig.shuffled();
        }
    }

    private static FallbackConfig fetchFallbackConfig(OkHttpClient client) throws Exception {
        // Select a random fallback URL
        String fallbackUrl = FALLBACK_CONF_URLS[random.nextInt(FALLBACK_CONF_URLS.length)];
        System.out.println("DEBUG [FallbackConfigService.fetchFallbackConfig]: Fetching from: " + fallbackUrl);

        okhttp3.Request request = new okhttp3.Request.Builder()
            .url(fallbackUrl)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .build();

        try (okhttp3.Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new Exception("Fallback config request failed: " + response.code());
            }

            byte[] confRaw = response.body().bytes();
            if (confRaw == null || confRaw.length < 4) {
                throw new Exception("Bad response length from fallback conf URL");
            }

            // The Go code does a byte rotation: take last 3 bytes, prepend them
            int len = confRaw.length;
            byte[] rotated = new byte[len];
            System.arraycopy(confRaw, len - 3, rotated, 0, 3);
            System.arraycopy(confRaw, 0, rotated, 3, len - 3);

            // Decode base64
            byte[] decoded = Base64.getDecoder().decode(rotated);

            // Parse JSON
            FallbackConfig config = objectMapper.readValue(decoded, FallbackConfig.class);

            System.out.println("DEBUG [FallbackConfigService.fetchFallbackConfig]: Fetched config:");
            System.out.println("DEBUG [FallbackConfigService.fetchFallbackConfig]:   agents count: " +
                (config.getAgents() != null ? config.getAgents().size() : 0));
            System.out.println("DEBUG [FallbackConfigService.fetchFallbackConfig]:   updated at: " + config.updatedAt());
            System.out.println("DEBUG [FallbackConfigService.fetchFallbackConfig]:   TTL: " + config.ttl());

            if (config.expired()) {
                throw new Exception("Fetched expired fallback config");
            }

            return config;
        }
    }
}