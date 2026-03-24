package com.jhola.proxy.upstream;

import okhttp3.OkHttpClient;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import com.jhola.proxy.local.util.CondLogger;

import java.io.FileInputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.util.Collection;

public class UpstreamProxyConfigurator {

    public static OkHttpClient configureHttpClient(
            OkHttpClient.Builder builder,
            String proxyUrl,
            String caFile,
            long timeoutMs,
            CondLogger logger) {

        builder.connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
               .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
               .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS);

        try {
            configureCA(builder, caFile);
        } catch (Exception e) {
            logger.error("Can't load CA file: %s", e.getMessage());
            return null;
        }

        configureProxy(builder, proxyUrl);

        return builder.build();
    }

    private static void configureCA(OkHttpClient.Builder builder, String caFile) throws Exception {
        if (caFile == null || caFile.isEmpty()) {
            return;
        }

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        try (InputStream is = new FileInputStream(caFile)) {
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
        }
    }

    private static void configureProxy(OkHttpClient.Builder builder, String proxyUrl) {
        if (proxyUrl == null || proxyUrl.isEmpty()) {
            return;
        }

        try {
            URL url = new URL(proxyUrl);
            int proxyPort = url.getPort() > 0 ? url.getPort() : 
                "https".equals(url.getProtocol()) ? 443 : 80;
            
            builder.proxy(new Proxy(Proxy.Type.HTTP, 
                new InetSocketAddress(url.getHost(), proxyPort)));

            if (url.getUserInfo() != null) {
                String encoded = Base64.getEncoder().encodeToString(
                    url.getUserInfo().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                builder.proxyAuthenticator((route, response) -> {
                    return response.request().newBuilder()
                        .header("Proxy-Authorization", "Basic " + encoded)
                        .build();
                });
            }
        } catch (Exception e) {
            System.err.println("Failed to configure proxy: " + e.getMessage());
        }
    }
}