package com.jhola.proxy.dialer;

import org.bouncycastle.tls.CertificateStatusType;
import org.bouncycastle.tls.NameType;
import org.bouncycastle.tls.TlsUtils;

import org.bouncycastle.tls.CipherSuite;
import org.bouncycastle.tls.DefaultTlsClient;
import org.bouncycastle.tls.ExtensionType;
import org.bouncycastle.tls.NamedGroup;
import org.bouncycastle.tls.ProtocolVersion;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.TlsAuthentication;
import org.bouncycastle.tls.TlsClientProtocol;
import org.bouncycastle.tls.CertificateRequest;
import org.bouncycastle.tls.TlsCredentials;
import org.bouncycastle.tls.TlsServerCertificate;
import org.bouncycastle.tls.crypto.TlsCrypto;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

import com.jhola.proxy.Context;

import org.bouncycastle.asn1.x509.GeneralName;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertStore;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.List;
import java.util.Set;
import java.util.Vector;

import javax.net.ssl.X509TrustManager;

import okio.*;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * Java port of Go PlaintextDialer that replicates the Android 11 OkHttp TLS
 * fingerprint via Bouncy Castle's TLS API.
 */
public class JholaPeerTlsDialer implements NetworkDialer {

    private static final int[] CIPHER_SUITES = new int[]{
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
        0xcca9, // TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
        0xcca8, // TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA,
        CipherSuite.TLS_RSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_RSA_WITH_AES_256_GCM_SHA384,
        CipherSuite.TLS_RSA_WITH_AES_128_CBC_SHA,
        CipherSuite.TLS_RSA_WITH_AES_256_CBC_SHA,
    };

    private static final SignatureAndHashAlgorithm[] SIGNATURE_ALGORITHMS = new SignatureAndHashAlgorithm[]{
        SignatureAndHashAlgorithm.getInstance((short)0x04, (short)0x03),
        SignatureAndHashAlgorithm.getInstance((short)0x04, (short)0x08),
        SignatureAndHashAlgorithm.getInstance((short)0x04, (short)0x01),
        SignatureAndHashAlgorithm.getInstance((short)0x05, (short)0x03),
        SignatureAndHashAlgorithm.getInstance((short)0x05, (short)0x08),
        SignatureAndHashAlgorithm.getInstance((short)0x05, (short)0x01),
        SignatureAndHashAlgorithm.getInstance((short)0x06, (short)0x08),
        SignatureAndHashAlgorithm.getInstance((short)0x06, (short)0x01),
        SignatureAndHashAlgorithm.getInstance((short)0x02, (short)0x01),
    };

    private static final int[] NAMED_GROUPS = new int[]{
        NamedGroup.x25519, NamedGroup.secp256r1, NamedGroup.secp384r1,
    };

    private final String fixedAddress;
    private final String tlsServerName;
    private final NetworkDialer next;
    private final X509TrustManager caPool;
    private final boolean hideSNI;

    public JholaPeerTlsDialer(String address, String tlsServerName,
                           X509TrustManager caPool, boolean hideSNI,
                           NetworkDialer next) {
        this.fixedAddress = address;
        this.tlsServerName = tlsServerName;
        this.caPool = caPool;
        this.hideSNI = hideSNI;
        this.next = next;

        System.out.println("DEBUG [PlaintextDialer.ctor]: Created PlaintextDialer:");
        System.out.println("DEBUG [PlaintextDialer.ctor]:   fixedAddress: " + address);
        System.out.println("DEBUG [PlaintextDialer.ctor]:   tlsServerName: " + tlsServerName);
        System.out.println("DEBUG [PlaintextDialer.ctor]:   hideSNI: " + hideSNI);
        System.out.println("DEBUG [PlaintextDialer.ctor]:   caPool null? " + (caPool == null));
        System.out.println("DEBUG [PlaintextDialer.ctor]:   next null? " + (next == null));
    }

    @Override
    public Socket dialContext(Context ctx, String network, String address)
            throws IOException {
        System.out.println("DEBUG [PlaintextDialer.dialContext]: === BEGIN ===");
        System.out.println("DEBUG [PlaintextDialer.dialContext]: network: " + network);
        System.out.println("DEBUG [PlaintextDialer.dialContext]: address: " + address);
        System.out.println("DEBUG [PlaintextDialer.dialContext]: fixedAddress: " + fixedAddress);

        if (!network.startsWith("tcp")) {
            throw new IOException(
                "Bad network specified for DialContext: only tcp is supported");
        }

        if (next == null) {
            System.out.println("DEBUG [PlaintextDialer.dialContext]: next is null, " +
                "cannot dial base connection");
            throw new IOException("PlaintextDialer: next dialer is null");
        }

        System.out.println("DEBUG [PlaintextDialer.dialContext]: Calling next.dialContext...");
        Socket conn = next.dialContext(ctx, "tcp", fixedAddress);
        System.out.println("DEBUG [PlaintextDialer.dialContext]: Base connection established.");
        System.out.println("DEBUG [PlaintextDialer.dialContext]:   conn class: " + conn.getClass().getName());
        System.out.println("DEBUG [PlaintextDialer.dialContext]:   conn connected: " + conn.isConnected());

        if (tlsServerName != null && !tlsServerName.isEmpty()) {
            System.out.println("DEBUG [PlaintextDialer.dialContext]: Performing TLS handshake " +
                "with serverName=" + tlsServerName + "...");
            try {
                Socket tlsSocket = performTLSHandshake(conn, tlsServerName);
                System.out.println("DEBUG [PlaintextDialer.dialContext]: TLS handshake SUCCEEDED.");
                System.out.println("DEBUG [PlaintextDialer.dialContext]:   result class: " +
                    tlsSocket.getClass().getName());
                System.out.println("DEBUG [PlaintextDialer.dialContext]: === END (success) ===");
                return tlsSocket;
            } catch (IOException e) {
                System.out.println("DEBUG [PlaintextDialer.dialContext]: TLS handshake FAILED: " +
                    e.getMessage());
                System.out.println("DEBUG [PlaintextDialer.dialContext]:   exception: " +
                    e.getClass().getName());
                e.printStackTrace(System.out);
                conn.close();
                throw e;
            }
        }

        System.out.println("DEBUG [PlaintextDialer.dialContext]: No TLS server name, " +
            "returning raw connection.");
        System.out.println("DEBUG [PlaintextDialer.dialContext]: === END (no TLS) ===");
        return conn;
    }

    @Override
    public Socket dial(String network, String address) throws IOException {
        return dialContext(Context.current(), network, address);
    }

    protected Socket performTLSHandshake(Socket conn, String serverName)
            throws IOException {
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: === BEGIN ===");
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: serverName: " + serverName);
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: conn class: " + conn.getClass().getName());
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: conn connected: " + conn.isConnected());
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: conn remote: " +
            conn.getInetAddress() + ":" + conn.getPort());

        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Creating BcTlsCrypto...");
        BcTlsCrypto crypto;
        try {
            crypto = new BcTlsCrypto(new SecureRandom());
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: BcTlsCrypto created.");
        } catch (Exception e) {
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: BcTlsCrypto FAILED: " +
                e.getMessage());
            throw new IOException("Failed to create BcTlsCrypto", e);
        }

        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Creating AndroidOkHttpTlsClient...");
        AndroidOkHttpTlsClient tlsClient = new AndroidOkHttpTlsClient(crypto, serverName);
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: TLS client created.");
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]:   cipher suites count: " +
            tlsClient.getCipherSuites().length);

        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Creating TlsClientProtocol...");
        TlsClientProtocol protocol;
        try {
            protocol = new TlsClientProtocol(
                conn.getInputStream(), conn.getOutputStream());
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: TlsClientProtocol created.");
        } catch (IOException e) {
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Failed to create " +
                "TlsClientProtocol: " + e.getMessage());
            throw e;
        }

        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Calling protocol.connect...");
        try {
            protocol.connect(tlsClient);
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: protocol.connect " +
                "returned successfully.");
        } catch (IOException e) {
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: protocol.connect " +
                "FAILED: " + e.getMessage());
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]:   exception class: " +
                e.getClass().getName());
            e.printStackTrace(System.out);
            try { protocol.close(); } catch (Exception ignored) {}
            throw e;
        }

        TlsServerCertificate serverCert = tlsClient.getServerCertificate();
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Server certificate: " +
            (serverCert != null ? "present" : "null"));
        if (serverCert != null) {
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]:   cert chain length: " +
                (serverCert.getCertificate() != null ?
                    serverCert.getCertificate().getLength() : "null cert object"));
        }

        if (serverCert == null || serverCert.getCertificate() == null
                || serverCert.getCertificate().getLength() == 0) {
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: *** No valid " +
                "server certificate! ***");
            protocol.close();
            throw new IOException("Server did not present a certificate");
        }

        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Verifying certificate " +
            "chain...");
        try {
            verifyCertificateChain(serverCert, serverName);
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Certificate " +
                "verification PASSED.");
        } catch (IOException e) {
            System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Certificate " +
                "verification FAILED: " + e.getMessage());
            e.printStackTrace(System.out);
            throw e;
        }

        OkioTlsSocket result = new OkioTlsSocket(conn, protocol);
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: Returning OkioTlsSocket.");
        System.out.println("DEBUG [PlaintextDialer.performTLSHandshake]: === END (success) ===");
        return result;
    }

    private class AndroidOkHttpTlsClient extends DefaultTlsClient {
        private final String sniHost;
        private TlsServerCertificate serverCertificate;

        AndroidOkHttpTlsClient(TlsCrypto crypto, String sniHost) {
            super(crypto);
            this.sniHost = sniHost;
            System.out.println("DEBUG [AndroidOkHttpTlsClient.ctor]: sniHost: " + sniHost);
        }

        @Override
        protected ProtocolVersion[] getSupportedVersions() {
            return ProtocolVersion.TLSv12.only();
        }

        @Override
        public Vector getSupportedGroups(Vector namedGroupRoles) {
            Vector<Integer> result = new Vector<>();
            result.add(NamedGroup.x25519);
            result.add(NamedGroup.secp256r1);
            result.add(NamedGroup.secp384r1);
            return result;
        }

        @Override
        public int[] getCipherSuites() {
            return CIPHER_SUITES;
        }

        @Override
        protected Vector<SignatureAndHashAlgorithm> getSupportedSignatureAlgorithms() {
            Vector<SignatureAndHashAlgorithm> result = new Vector<>();
            for (SignatureAndHashAlgorithm sa : SIGNATURE_ALGORITHMS) {
                result.addElement(sa);
            }
            return result;
        }

        @Override
        public Hashtable<Integer, byte[]> getClientExtensions() throws IOException {
            System.out.println("DEBUG [AndroidOkHttpTlsClient.getClientExtensions]: Building " +
                "client extensions...");
            Hashtable<Integer, byte[]> extensions = new Hashtable<>();

            if (!hideSNI && sniHost != null && !sniHost.isEmpty()) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                TlsUtils.writeUint16(3 + sniHost.length(), data);
                data.write(NameType.host_name);
                TlsUtils.writeUint16(sniHost.length(), data);
                data.write(sniHost.getBytes(StandardCharsets.UTF_8));
                extensions.put(ExtensionType.server_name, data.toByteArray());
                System.out.println("DEBUG [AndroidOkHttpTlsClient.getClientExtensions]:   " +
                    "SNI extension added for: " + sniHost);
            } else {
                System.out.println("DEBUG [AndroidOkHttpTlsClient.getClientExtensions]:   " +
                    "SNI extension SKIPPED (hideSNI=" + hideSNI + ", sniHost=" + sniHost + ")");
            }

            extensions.put(ExtensionType.extended_master_secret, new byte[0]);
            extensions.put(ExtensionType.renegotiation_info, new byte[] { 0x00 });

            ByteArrayOutputStream groupsData = new ByteArrayOutputStream();
            TlsUtils.writeUint16(NAMED_GROUPS.length * 2, groupsData);
            for (int group : NAMED_GROUPS) {
                TlsUtils.writeUint16(group, groupsData);
            }
            extensions.put(ExtensionType.supported_groups, groupsData.toByteArray());

            ByteArrayOutputStream pointsData = new ByteArrayOutputStream();
            pointsData.write(1);
            pointsData.write(0);
            extensions.put(ExtensionType.ec_point_formats, pointsData.toByteArray());

            ByteArrayOutputStream statusData = new ByteArrayOutputStream();
            statusData.write(CertificateStatusType.ocsp);
            TlsUtils.writeUint16(0, statusData);
            TlsUtils.writeUint16(0, statusData);
            extensions.put(ExtensionType.status_request, statusData.toByteArray());

            ByteArrayOutputStream sigData = new ByteArrayOutputStream();
            int sigListLen = SIGNATURE_ALGORITHMS.length * 2;
            TlsUtils.writeUint16(sigListLen, sigData);
            for (SignatureAndHashAlgorithm alg : SIGNATURE_ALGORITHMS) {
                sigData.write(alg.getHash());
                sigData.write(alg.getSignature());
            }
            extensions.put(ExtensionType.signature_algorithms, sigData.toByteArray());

            System.out.println("DEBUG [AndroidOkHttpTlsClient.getClientExtensions]:   " +
                "Total extensions: " + extensions.size());
            System.out.println("DEBUG [AndroidOkHttpTlsClient.getClientExtensions]:   " +
                "Extension types: " + extensions.keySet());
            return extensions;
        }

        @Override
        public TlsAuthentication getAuthentication() throws IOException {
            System.out.println("DEBUG [AndroidOkHttpTlsClient.getAuthentication]: " +
                "Returning TlsAuthentication");
            return new TlsAuthentication() {
                @Override
                public TlsCredentials getClientCredentials(
                        CertificateRequest certificateRequest) {
                    System.out.println("DEBUG [AndroidOkHttpTlsClient.TlsAuthentication." +
                        "getClientCredentials]: Returning null (no client cert)");
                    return null;
                }

                @Override
                public void notifyServerCertificate(
                        TlsServerCertificate serverCertificate) {
                    System.out.println("DEBUG [AndroidOkHttpTlsClient.TlsAuthentication." +
                        "notifyServerCertificate]: Received server certificate");
                    if (serverCertificate != null && serverCertificate.getCertificate() != null) {
                        System.out.println("DEBUG [AndroidOkHttpTlsClient.TlsAuthentication." +
                            "notifyServerCertificate]:   chain length: " +
                            serverCertificate.getCertificate().getLength());
                    }
                    AndroidOkHttpTlsClient.this.serverCertificate = serverCertificate;
                }
            };
        }

        public TlsServerCertificate getServerCertificate() {
            return serverCertificate;
        }
    }

    private void verifyCertificateChain(
            TlsServerCertificate serverCert, String serverName)
            throws IOException {
        System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: === BEGIN ===");
        System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: serverName: " + serverName);
        System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: caPool null? " + (caPool == null));

        try {
            org.bouncycastle.tls.Certificate bcCerts = serverCert.getCertificate();
            int chainLen = bcCerts.getLength();
            
            System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: BC cert chain length: " + chainLen);

            X509Certificate[] javaCerts = new X509Certificate[chainLen];
            for (int i = 0; i < chainLen; i++) {
                org.bouncycastle.tls.crypto.TlsCertificate bcCert = bcCerts.getCertificateAt(i);
                javaCerts[i] = (X509Certificate)
                    java.security.cert.CertificateFactory.getInstance("X.509")
                        .generateCertificate(
                            new java.io.ByteArrayInputStream(bcCert.getEncoded()));

                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]:   cert[" + i + "]:");
                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]:     subject: " +
                    javaCerts[i].getSubjectX500Principal().getName());
                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]:     issuer: " +
                    javaCerts[i].getIssuerX500Principal().getName());
                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]:     notBefore: " +
                    javaCerts[i].getNotBefore());
                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]:     notAfter: " +
                    javaCerts[i].getNotAfter());
            }

            if (caPool != null) {
                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: Using custom CA pool...");

                caPool.checkServerTrusted(javaCerts, "ECDHE_RSA");

                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: Custom CA check PASSED.");
            } else {
                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: No custom CA, " +
                    "using system trust store...");

                verifyWithSystemTrustStore(javaCerts);

                System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: System trust " +
                    "store check PASSED.");
            }

            System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: Verifying hostname " +
                "match for: " + serverName);
            verifyHostname(javaCerts[0], serverName);
            System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: Hostname verification PASSED.");

        } catch (IOException e) {
            System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: IOException: " + e.getMessage());
            throw e;
        } catch (Exception e) {
            System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: Verification FAILED: " +
                e.getMessage());
            System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]:   exception class: " +
                e.getClass().getName());

            e.printStackTrace(System.out);
            throw new IOException(
                "Certificate verification failed: " + e.getMessage(), e);
        }

        System.out.println("DEBUG [PlaintextDialer.verifyCertificateChain]: === END (success) ===");
    }

    private void verifyWithSystemTrustStore(X509Certificate[] chain)
            throws Exception {
        System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: === BEGIN ===");

        X509TrustManager sysTM = getSystemTrustManager();

        System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: System TM " +
            "accepted issuers count: " + sysTM.getAcceptedIssuers().length);

        Set<TrustAnchor> anchors = new HashSet<>();
        for (X509Certificate ca : sysTM.getAcceptedIssuers()) {
            anchors.add(new TrustAnchor(ca, null));
        }

        System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: Trust anchors: " +
            anchors.size());

        X509CertSelector selector = new X509CertSelector();
        selector.setCertificate(chain[0]);

        PKIXBuilderParameters params =
            new PKIXBuilderParameters(anchors, selector);
        params.setRevocationEnabled(false);

        if (chain.length > 1) {
            List<X509Certificate> intermediates =
                Arrays.asList(chain).subList(1, chain.length);
            params.addCertStore(CertStore.getInstance("Collection",
                new CollectionCertStoreParameters(intermediates)));

            System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: Added " +
                intermediates.size() + " intermediate certs");
        }

        System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: Building PKIX path...");

        CertPathBuilder builder = CertPathBuilder.getInstance("PKIX");
        PKIXCertPathBuilderResult result =
            (PKIXCertPathBuilderResult) builder.build(params);

        System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: PKIX path built.");

        X509Certificate builtLeaf = (X509Certificate)
            result.getCertPath().getCertificates().get(0);
        if (!builtLeaf.equals(chain[0])) {
            System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: " +
                "*** Built leaf doesn't match input leaf! ***");

            throw new CertPathBuilderException(
                "Certificate chain validation failed");
        }
        System.out.println("DEBUG [PlaintextDialer.verifyWithSystemTrustStore]: === END ===");
    }

    private X509TrustManager getSystemTrustManager() throws Exception {
        System.out.println("DEBUG [PlaintextDialer.getSystemTrustManager]: Getting system TM...");
        javax.net.ssl.TrustManagerFactory tmf =
            javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((java.security.KeyStore) null);

        System.out.println("DEBUG [PlaintextDialer.getSystemTrustManager]: TMF algorithm: " +
            tmf.getAlgorithm());

        System.out.println("DEBUG [PlaintextDialer.getSystemTrustManager]: TrustManagers count: " +
            tmf.getTrustManagers().length);

        for (javax.net.ssl.TrustManager tm : tmf.getTrustManagers()) {
            System.out.println("DEBUG [PlaintextDialer.getSystemTrustManager]:   TM class: " +
                tm.getClass().getName());
            if (tm instanceof X509TrustManager) {
                System.out.println("DEBUG [PlaintextDialer.getSystemTrustManager]: Found X509TrustManager, " +
                    "accepted issuers: " + ((X509TrustManager) tm).getAcceptedIssuers().length);

                return (X509TrustManager) tm;
            }
        }
        throw new IOException("No system X509TrustManager found");
    }

    private void verifyHostname(X509Certificate cert, String hostname)
            throws IOException {
        System.out.println("DEBUG [PlaintextDialer.verifyHostname]: hostname: " + hostname);
        if (isIPAddress(hostname)) {
            System.out.println("DEBUG [PlaintextDialer.verifyHostname]: hostname is IP, " +
                "checking IP SANs...");

            if (!matchesIPAddress(cert, hostname)) {
                throw new IOException(
                    "Certificate does not match IP: " + hostname);
            }

            System.out.println("DEBUG [PlaintextDialer.verifyHostname]: IP match OK.");

            return;
        }

        System.out.println("DEBUG [PlaintextDialer.verifyHostname]: hostname is DNS name, " +
            "checking DNS SANs and CN...");

        if (!matchesDNSName(cert, hostname)) {
            throw new IOException(
                "Certificate does not match hostname: " + hostname);
        }

        System.out.println("DEBUG [PlaintextDialer.verifyHostname]: DNS name match OK.");
    }

    private boolean matchesDNSName(X509Certificate cert, String hostname)
            throws IOException {
        System.out.println("DEBUG [PlaintextDialer.matchesDNSName]: Checking: " + hostname);

        Collection<List<?>> sans;
        try {
            sans = cert.getSubjectAlternativeNames();
        } catch (java.security.cert.CertificateParsingException cpe) {
            throw new IOException(cpe);
        }

        System.out.println("DEBUG [PlaintextDialer.matchesDNSName]: SANs: " + sans);

        if (sans != null) {
            for (List<?> san : sans) {
                int type = ((Integer) san.get(0)).intValue();
                if (type == GeneralName.dNSName) {
                    String dnsName = (String) san.get(1);

                    System.out.println("DEBUG [PlaintextDialer.matchesDNSName]:   DNS SAN: " + dnsName);

                    if (matchHost(dnsName, hostname)) {

                        System.out.println("DEBUG [PlaintextDialer.matchesDNSName]:   Matched!");
                        return true;
                    }
                }
            }
        }

        String cn = extractCN(cert);

        System.out.println("DEBUG [PlaintextDialer.matchesDNSName]: CN: " + cn);

        boolean cnMatch = cn != null && matchHost(cn, hostname);

        System.out.println("DEBUG [PlaintextDialer.matchesDNSName]: CN match: " + cnMatch);
        return cnMatch;
    }

    private boolean matchesIPAddress(X509Certificate cert, String ip)
            throws IOException {
        Collection<List<?>> sans;
        try {
            sans = cert.getSubjectAlternativeNames();
        } catch (java.security.cert.CertificateParsingException cpe) {
            throw new IOException(cpe);
        }
        if (sans == null) return false;

        for (List<?> san : sans) {
            int type = ((Integer) san.get(0)).intValue();
            if (type == GeneralName.iPAddress) {
                byte[] addr = (byte[]) san.get(1);
                String sanIP = InetAddress.getByAddress(addr).getHostAddress();
                if (sanIP.equals(ip)) return true;
            }
        }
        return false;
    }

    private String extractCN(X509Certificate cert) {
        String dn = cert.getSubjectX500Principal().getName("RFC2253");
        for (String part : dn.split(",")) {
            String trimmed = part.trim();
            if (trimmed.toUpperCase().startsWith("CN=")) {
                return trimmed.substring(3);
            }
        }
        return null;
    }

    private boolean matchHost(String pattern, String host) {
        if (pattern.equalsIgnoreCase(host)) return true;

        if (pattern.startsWith("*.")) {
            String suffix = pattern.substring(1);
            int dot = host.indexOf('.');
            if (dot > 0) {
                String hostSuffix = host.substring(dot);
                if (hostSuffix.equalsIgnoreCase(suffix)) {
                    return !host.substring(0, dot).contains(".");
                }
            }
        }
        return false;
    }

    private boolean isIPAddress(String s) {
        return s.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") || s.contains(":");
    }

    public static class OkioTlsSocket extends Socket {
        private final Socket underlying;
        private final TlsClientProtocol protocol;
        private BufferedSource source;
        private BufferedSink sink;

        OkioTlsSocket(Socket underlying, TlsClientProtocol protocol) {
            this.underlying = underlying;
            this.protocol = protocol;
            System.out.println("DEBUG [OkioTlsSocket.ctor]: Created OkioTlsSocket wrapping " +
                underlying.getClass().getName());
        }

        public BufferedSource source() throws IOException {
            if (source == null) {
                source = Okio.buffer(Okio.source(protocol.getInputStream()));
                source.timeout().timeout(30, TimeUnit.SECONDS);
                System.out.println("DEBUG [OkioTlsSocket.source]: Created BufferedSource with " +
                    "30s timeout");
            }
            return source;
        }

        public BufferedSink sink() throws IOException {
            if (sink == null) {
                sink = Okio.buffer(Okio.sink(protocol.getOutputStream()));
                sink.timeout().timeout(30, TimeUnit.SECONDS);
                System.out.println("DEBUG [OkioTlsSocket.sink]: Created BufferedSink with " +
                    "30s timeout");
            }
            return sink;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return source().inputStream();
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return sink().outputStream();
        }

        @Override
        public void close() throws IOException {
            IOException ex = null;
            try { if (sink != null) sink.close(); } catch (IOException e) { ex = e; }
            try { if (source != null) source.close(); } catch (IOException e) { if (ex == null) ex = e; }
            try { protocol.close(); } catch (IOException e) { if (ex == null) ex = e; }
            try { underlying.close(); } catch (IOException e) { if (ex == null) ex = e; }
            if (ex != null) throw ex;
        }

        @Override public boolean isConnected() { return underlying.isConnected(); }
        @Override public InetAddress getInetAddress() { return underlying.getInetAddress(); }
        @Override public int getPort() { return underlying.getPort(); }
        @Override public int getLocalPort() { return underlying.getLocalPort(); }
        @Override public InetAddress getLocalAddress() { return underlying.getLocalAddress(); }
    }
}