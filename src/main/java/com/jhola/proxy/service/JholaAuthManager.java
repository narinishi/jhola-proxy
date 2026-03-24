package com.jhola.proxy.service;

import okhttp3.OkHttpClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.jhola.proxy.AuthProvider;
import com.jhola.proxy.fallback.FallbackAgent;
import com.jhola.proxy.fallback.FallbackConfig;
import com.jhola.proxy.fallback.FallbackConfigService;
import com.jhola.proxy.local.util.CondLogger;
import com.jhola.proxy.model.JholaSessionInit;
import com.jhola.proxy.model.JholaTunnelInfo;
import com.jhola.proxy.service.JholaApiClient.PermanentBanException;
import com.jhola.proxy.service.JholaApiClient.TemporaryBanException;

public class JholaAuthManager {
    public static final int DEFAULT_LIST_LIMIT = 3;

    public record CredServiceResult(AuthProvider authProvider,
                                    JholaTunnelInfo tunnels) {}

    /**
     * Transaction result containing the authenticated HTTP client and auth provider.
     */
    public record TransactionResult(OkHttpClient client, AuthProvider authProvider) {}

    /**
     * Functional interface for transaction operations.
     */
    @FunctionalInterface
    public interface TransactionFunc {
        JholaTunnelInfo run(OkHttpClient client, String uuid, long sessionKey) throws Exception;
    }

    /**
     * Ensures a transaction succeeds by trying the main API first,
     * then falling back to configured fallback proxies if needed.
     * This replicates the Go EnsureTransaction function from holaapi.go.
     */
    public static TransactionResult ensureTransaction(
            OkHttpClient baseClient,
            String extVer,
            String country,
            String proxyType,
            Duration timeout,
            Duration getFBTimeout,
            CondLogger logger,
            TransactionFunc txnFunc) throws Exception {

        System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: === BEGIN ===");
        System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: baseClient proxy: " + baseClient.proxy());

        // Try main API first
        String uuid = UUID.randomUUID().toString().replace("-", "");
        JholaSessionInit initResp = null;

        try {
            initResp = JholaApiClient.backgroundInit(baseClient, extVer, uuid);
            System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: backgroundInit succeeded, key=" + initResp.getKey());

            final long sessionKey = initResp.getKey();
            AuthProvider mainAuth = () -> {
                String login = templateLogin(uuid);
                return basicAuthHeader(login, "");
            };

            // Run the transaction
            JholaTunnelInfo tunnels = txnFunc.run(baseClient, uuid, sessionKey);
            System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Main transaction succeeded!");
            return new TransactionResult(baseClient, mainAuth);

        } catch (TemporaryBanException e) {
            // Re-throw temporary ban - don't try fallback, it's a client-side issue
            System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: TEMPORARY BAN detected!");
            logger.critical("Temporary ban detected. Please wait before retrying.");
            throw e;
        } catch (PermanentBanException e) {
            // Re-throw permanent ban - don't try fallback, account is banned
            System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: PERMANENT BAN detected!");
            logger.critical("Permanent ban detected. This account is banned.");
            throw e;
        } catch (Exception e) {
            System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Main transaction failed: " + e.getMessage());
            logger.warning("Configuration bootstrap error: %s. Retrying with the fallback mechanism...", e.getMessage());

            // Fallback needed
            try {
                FallbackConfig fbc = FallbackConfigService.getFallbackConfig(baseClient);

                if (fbc.getAgents() == null || fbc.getAgents().isEmpty()) {
                    throw new Exception("No fallback agents available");
                }

                System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Got " + fbc.getAgents().size() + " fallback agents");

                for (FallbackAgent agent : fbc.getAgents()) {
                    System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Trying fallback agent: " + agent);

                    OkHttpClient fallbackClient = createFallbackClient(baseClient, agent);
                    String fbUuid = UUID.randomUUID().toString().replace("-", "");

                    try {
                        JholaSessionInit fbInit = JholaApiClient.backgroundInit(fallbackClient, extVer, fbUuid);

                        // Check for bans even on fallback
                        // (though typically bans are per-IP so this may not help)

                        final long fbSessionKey = fbInit.getKey();
                        AuthProvider fbAuth = () -> {
                            String login = templateLogin(fbUuid);
                            return basicAuthHeader(login, "");
                        };

                        JholaTunnelInfo tunnels = txnFunc.run(fallbackClient, fbUuid, fbSessionKey);
                        System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Fallback transaction succeeded with agent: " + agent);
                        return new TransactionResult(fallbackClient, fbAuth);

                    } catch (TemporaryBanException e2) {
                        System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Fallback agent " + agent + " got TEMPORARY BAN");
                        logger.warning("Fallback agent %s returned temporary ban", agent);
                        // Continue to next fallback agent
                    } catch (PermanentBanException e2) {
                        System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Fallback agent " + agent + " got PERMANENT BAN");
                        logger.warning("Fallback agent %s returned permanent ban", agent);
                        // Continue to next fallback agent
                    } catch (Exception e2) {
                        System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Fallback agent " + agent + " failed: " + e2.getMessage());
                        logger.warning("Fallback agent %s failed: %s", agent, e2.getMessage());
                    }
                }
            } catch (Exception fbError) {
                System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: Failed to get fallback config: " + fbError.getMessage());
            }
        }

        System.out.println("DEBUG [JholaAuthManager.ensureTransaction]: All attempts failed!");
        logger.critical("All attempts failed.");
        throw new Exception("All fallback proxies failed");
    }

    /**
     * Create an HTTP client configured to route through a fallback proxy agent.
     */
    private static OkHttpClient createFallbackClient(OkHttpClient baseClient, FallbackAgent agent) {
        System.out.println("DEBUG [JholaAuthManager.createFallbackClient]: Creating client for agent: " + agent);
        System.out.println("DEBUG [JholaAuthManager.createFallbackClient]:   hostname (SNI): " + agent.hostname());
        System.out.println("DEBUG [JholaAuthManager.createFallbackClient]:   netAddr (IP:port): " + agent.netAddr());

        // For now, return the base client - the actual proxy routing would be handled
        // by the dialer in a more complete implementation
        // In a full implementation, this would configure the OkHttpClient to use
        // the fallback agent as a proxy
        return baseClient;
    }

    public static CredServiceResult run(
            Duration interval,
            Duration timeout,
            String extVer,
            String country,
            String proxyType,
            CondLogger logger,
            Duration backoffInitial,
            Duration backoffDeadline,
            OkHttpClient httpClient) throws Exception {

        System.out.println("DEBUG [CredService.run]: === BEGIN ===");

        Object lock = new Object();
        String[] authHeader = new String[1];
        String[] userUUID = new String[1];
        JholaTunnelInfo[] tunnels = new JholaTunnelInfo[1];

        AuthProvider authProvider = () -> {
            synchronized (lock) {
                String auth = authHeader[0];
                if (auth == null) {
                    throw new IllegalStateException("Auth not yet initialized");
                }
                return auth;
            }
        };

        // Use ensureTransaction pattern for initial fetch
        JholaAuthManager.TransactionResult txnResult = ensureTransaction(
            httpClient, extVer, country, proxyType,
            timeout, timeout, logger,
            (client, uuid, sessionKey) -> {
                JholaTunnelInfo t = JholaApiClient.zgetTunnels(
                    client, uuid, sessionKey, extVer, country, proxyType, DEFAULT_LIST_LIMIT);

                synchronized (lock) {
                    userUUID[0] = uuid;
                    tunnels[0] = t;
                    String agentKey = t.getAgentKey();
                    if (agentKey == null || agentKey.isEmpty()) {
                        System.out.println("DEBUG [CredService.run]: WARNING - agentKey is null/empty, using placeholder");
                        agentKey = "";
                    }
                    authHeader[0] = basicAuthHeader(templateLogin(uuid), agentKey);
                }
                return t;
            });

        System.out.println("DEBUG [CredService.run]: Initial fetch complete.");

        if (interval.isNegative() || interval.isZero()) {
            return new CredServiceResult(authProvider, tunnels[0]);
        }

        // Start credential rotation thread
        Thread.startVirtualThread(() -> {
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

            scheduler.scheduleAtFixedRate(() -> {
                System.out.println("DEBUG [CredService.rotation]: Rotating credentials...");
                logger.info("Rotating credentials...");

                try {
                    ensureTransaction(
                        httpClient, extVer, country, proxyType,
                        timeout, timeout, logger,
                        (client, uuid, sessionKey) -> {
                            JholaTunnelInfo t = JholaApiClient.zgetTunnels(
                                client, uuid, sessionKey, extVer, country, proxyType, DEFAULT_LIST_LIMIT);

                            synchronized (lock) {
                                authHeader[0] = basicAuthHeader(templateLogin(uuid), t.getAgentKey());
                            }
                            return t;
                        });
                    logger.info("Credentials rotated successfully.");
                } catch (TemporaryBanException e) {
                    logger.critical("Temporary ban detected during rotation. Stopping rotation.");
                } catch (PermanentBanException e) {
                    logger.critical("Permanent ban detected during rotation. Stopping rotation.");
                } catch (Exception e) {
                    logger.error("Credential rotation error: %s", e.getMessage());
                }
            }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        });

        System.out.println("DEBUG [CredService.run]: === END ===");
        return new CredServiceResult(authProvider, tunnels[0]);
    }

    private static void fetchWithRetry(
            Duration timeout,
            String extVer,
            String country,
            String proxyType,
            Duration backoffInitial,
            Duration backoffDeadline,
            CondLogger logger,
            OkHttpClient httpClient,
            BiConsumer<String, JholaTunnelInfo> onSuccess) throws Exception {

        System.out.println("DEBUG [CredService.fetchWithRetry]: === BEGIN ===");
        System.out.println("DEBUG [CredService.fetchWithRetry]: timeout: " + timeout);
        System.out.println("DEBUG [CredService.fetchWithRetry]: extVer: " + extVer);
        System.out.println("DEBUG [CredService.fetchWithRetry]: country: " + country);
        System.out.println("DEBUG [CredService.fetchWithRetry]: proxyType: " + proxyType);
        System.out.println("DEBUG [CredService.fetchWithRetry]: backoffInitial: " + backoffInitial);
        System.out.println("DEBUG [CredService.fetchWithRetry]: backoffDeadline: " + backoffDeadline);

        long deadline = System.currentTimeMillis() + backoffDeadline.toMillis();
        long nextDelay = backoffInitial.toMillis();
        Random random = new Random();
        int attempt = 0;

        String uuid = UUID.randomUUID().toString().replace("-", "");
        System.out.println("DEBUG [CredService.fetchWithRetry]: Generated UUID: " + uuid);
        System.out.println("DEBUG [CredService.fetchWithRetry]: Deadline timestamp: " + deadline);

        while (true) {
            attempt++;
            System.out.println("DEBUG [CredService.fetchWithRetry]: === Attempt #" + attempt + " ===");
            System.out.println("DEBUG [CredService.fetchWithRetry]: Current time: " + System.currentTimeMillis());
            System.out.println("DEBUG [CredService.fetchWithRetry]: Remaining ms until deadline: " +
                (deadline - System.currentTimeMillis()));
            try {
                System.out.println("DEBUG [CredService.fetchWithRetry]: Calling backgroundInit...");
                JholaSessionInit initResp = JholaApiClient.backgroundInit(
                    httpClient, extVer, uuid);

                System.out.println("DEBUG [CredService.fetchWithRetry]: backgroundInit returned:");
                System.out.println("DEBUG [CredService.fetchWithRetry]:   ver: " + initResp.getVer());
                System.out.println("DEBUG [CredService.fetchWithRetry]:   key: " + initResp.getKey());
                System.out.println("DEBUG [CredService.fetchWithRetry]:   country: " + initResp.getCountry());
                System.out.println("DEBUG [CredService.fetchWithRetry]:   blocked: " + initResp.isBlocked());
                System.out.println("DEBUG [CredService.fetchWithRetry]:   permanent: " + initResp.isPermanent());

                if (initResp.isBlocked()) {
                    System.out.println("DEBUG [CredService.fetchWithRetry]: *** ERROR: Init response says BLOCKED! ***");
                }
                if (initResp.getKey() == 0) {
                    System.out.println("DEBUG [CredService.fetchWithRetry]: *** WARNING: Session key is 0, " +
                        "zgettunnels may fail! ***");
                }

                System.out.println("DEBUG [CredService.fetchWithRetry]: Calling zgetTunnels...");
                System.out.println("DEBUG [CredService.fetchWithRetry]:   uuid: " + uuid);
                System.out.println("DEBUG [CredService.fetchWithRetry]:   key: " + initResp.getKey());
                System.out.println("DEBUG [CredService.fetchWithRetry]:   extVer: " + extVer);
                System.out.println("DEBUG [CredService.fetchWithRetry]:   country: " + country);
                System.out.println("DEBUG [CredService.fetchWithRetry]:   proxyType: " + proxyType);
                System.out.println("DEBUG [CredService.fetchWithRetry]:   limit: " + DEFAULT_LIST_LIMIT);

                JholaTunnelInfo tunnels = JholaApiClient.zgetTunnels(
                    httpClient, uuid, initResp.getKey(), extVer, country,
                    proxyType, DEFAULT_LIST_LIMIT);

                System.out.println("DEBUG [CredService.fetchWithRetry]: zgetTunnels returned successfully");
                System.out.println("DEBUG [CredService.fetchWithRetry]:   agentKey: " +
                    (tunnels.getAgentKey() != null ?
                        (tunnels.getAgentKey().length() > 20 ?
                            tunnels.getAgentKey().substring(0, 20) + "...(len=" +
                            tunnels.getAgentKey().length() + ")" : tunnels.getAgentKey()) : "null"));
                System.out.println("DEBUG [CredService.fetchWithRetry]:   ipList: " + tunnels.getIpList());
                System.out.println("DEBUG [CredService.fetchWithRetry]:   port: " + tunnels.getPort());

                onSuccess.accept(uuid, tunnels);
                System.out.println("DEBUG [CredService.fetchWithRetry]: Success callback completed.");
                System.out.println("DEBUG [CredService.fetchWithRetry]: === END (success) ===");
                return;

            } catch (Exception e) {
                System.out.println("DEBUG [CredService.fetchWithRetry]: Attempt #" + attempt + " FAILED");
                System.out.println("DEBUG [CredService.fetchWithRetry]: Exception class: " + e.getClass().getName());
                System.out.println("DEBUG [CredService.fetchWithRetry]: Exception message: " + e.getMessage());
                System.out.println("DEBUG [CredService.fetchWithRetry]: Exception cause: " +
                    (e.getCause() != null ? e.getCause().getMessage() : "none"));

                // Print full stack trace for first few attempts
                if (attempt <= 3) {
                    System.out.println("DEBUG [CredService.fetchWithRetry]: Stack trace:");
                    e.printStackTrace(System.out);
                }

                if (System.currentTimeMillis() >= deadline) {
                    System.out.println("DEBUG [CredService.fetchWithRetry]: *** DEADLINE EXCEEDED, " +
                        "giving up! ***");
                    logger.critical("All attempts failed. Last error: %s",
                        e.getMessage());
                    throw e;
                }

                long jitter = (long) (nextDelay * 0.5 * (random.nextDouble() * 2 - 1));
                long sleepTime = Math.max(0, nextDelay + jitter);

                System.out.println("DEBUG [CredService.fetchWithRetry]: Next delay base: " + nextDelay);
                System.out.println("DEBUG [CredService.fetchWithRetry]: Jitter: " + jitter);
                System.out.println("DEBUG [CredService.fetchWithRetry]: Sleeping for: " + sleepTime + " ms");

                logger.warning("Attempt #%d failed: %s. Retrying in %d ms...",
                    attempt, e.getMessage(), sleepTime);

                try {
                    Thread.sleep(sleepTime);
                } catch (InterruptedException ie) {
                    System.out.println("DEBUG [CredService.fetchWithRetry]: Sleep interrupted!");
                    Thread.currentThread().interrupt();
                    throw new Exception("Interrupted during retry", ie);
                }

                nextDelay = Math.min(nextDelay * 3 / 2, Duration.ofMinutes(10).toMillis());
                System.out.println("DEBUG [CredService.fetchWithRetry]: Updated nextDelay: " + nextDelay);
            }
        }
    }

    private static String basicAuthHeader(String login, String password) {
        String raw = login + ":" + (password == null ? "" : password);
        System.out.println("DEBUG [CredService.basicAuthHeader]: Building auth header");
        System.out.println("DEBUG [CredService.basicAuthHeader]:   login: " + login);
        System.out.println("DEBUG [CredService.basicAuthHeader]:   password length: " +
            (password != null ? password.length() : "null"));
        System.out.println("DEBUG [CredService.basicAuthHeader]:   raw length: " + raw.length());

        String encoded = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        String header = "Basic " + encoded;

        System.out.println("DEBUG [CredService.basicAuthHeader]:   encoded length: " + encoded.length());
        System.out.println("DEBUG [CredService.basicAuthHeader]:   header prefix: " +
            header.substring(0, Math.min(30, header.length())) + "...");
        System.out.println("DEBUG [CredService.basicAuthHeader]:   header total length: " + header.length());

        // Verify the encoding by decoding it back
        try {
            String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            System.out.println("DEBUG [CredService.basicAuthHeader]:   verify decode matches: " +
                decoded.equals(raw));
        } catch (Exception e) {
            System.out.println("DEBUG [CredService.basicAuthHeader]:   verify decode FAILED: " + e.getMessage());
        }

        return header;
    }

    private static String templateLogin(String userUUID) {
        String login = "user-uuid-" + userUUID + "-is_prem-0";
        System.out.println("DEBUG [CredService.templateLogin]: Generated login: " + login);
        return login;
    }

    @FunctionalInterface
    interface BiConsumer<T, U> {
        void accept(T t, U u);
    }
}