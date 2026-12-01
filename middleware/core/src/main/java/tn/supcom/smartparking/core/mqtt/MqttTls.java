package tn.supcom.smartparking.core.mqtt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * TLS of the MQTT connection: certificate checked against the JVM authorities plus an optional local CA,
 * and name checked against a configured name instead of the Docker host name ("mqtt").
 */
final class MqttTls {

    private static final int SAN_DNS = 2;
    private static final int SAN_IP = 7;

    private MqttTls() {
    }

    /** Socket factory trusting the JVM authorities (Let's Encrypt…) and, if the file exists, the CA of {@code caFile}. */
    static SSLSocketFactory socketFactory(Path caFile) throws GeneralSecurityException, IOException {
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        int i = 0;
        for (X509Certificate ca : defaultTrustManager().getAcceptedIssuers()) {
            trusted.setCertificateEntry("jvm-" + i++, ca);
        }
        if (caFile != null && Files.isRegularFile(caFile)) {
            for (Certificate ca : readPem(caFile)) {
                trusted.setCertificateEntry("local-" + i++, ca);
            }
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context.getSocketFactory();
    }

    /** Checks that the broker certificate names {@code expected}, whatever host name was used to connect. */
    static HostnameVerifier verifier(String expected) {
        return (host, session) -> matches(peerCertificate(session), expected);
    }

    private static X509Certificate peerCertificate(SSLSession session) {
        try {
            Certificate[] chain = session.getPeerCertificates();
            return chain.length > 0 && chain[0] instanceof X509Certificate x ? x : null;
        } catch (SSLPeerUnverifiedException e) {
            return null;
        }
    }

    /** true if a DNS or IP subject alternative name of the certificate matches {@code name} ("*.x" allowed). */
    static boolean matches(X509Certificate certificate, String name) {
        if (certificate == null || name == null || name.isBlank()) {
            return false;
        }
        Collection<List<?>> names;
        try {
            names = certificate.getSubjectAlternativeNames();
        } catch (CertificateParsingException e) {
            return false;
        }
        return names != null && names.stream().anyMatch(san -> sanMatches(san, name));
    }

    private static boolean sanMatches(List<?> san, String name) {
        int type = (Integer) san.get(0);
        String value = String.valueOf(san.get(1)).toLowerCase(Locale.ROOT);
        String wanted = name.toLowerCase(Locale.ROOT);
        return (type == SAN_IP && value.equals(wanted)) || (type == SAN_DNS && dnsMatches(value, wanted));
    }

    /** Exact name, or wildcard on the first label only ("*.example.org" matches "a.example.org"). */
    static boolean dnsMatches(String pattern, String name) {
        if (pattern.startsWith("*.")) {
            int dot = name.indexOf('.');
            return dot > 0 && name.substring(dot).equals(pattern.substring(1));
        }
        return pattern.equals(name);
    }

    private static X509TrustManager defaultTrustManager() throws GeneralSecurityException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x) {
                return x;
            }
        }
        throw new GeneralSecurityException("No default X509 trust manager");
    }

    private static List<Certificate> readPem(Path file) throws IOException, GeneralSecurityException {
        try (InputStream in = Files.newInputStream(file)) {
            return new ArrayList<>(CertificateFactory.getInstance("X.509").generateCertificates(in));
        }
    }
}
