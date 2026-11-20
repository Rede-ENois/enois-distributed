package internal.application;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;

/** A trusted operator pins the replica listener's certificate separately from the application JAR. */
final class JavaReplicaTls {
    private JavaReplicaTls() {}

    static String configuredPin() {
        String value = System.getenv("WORKER_JAVA_TLS_CERT_SHA256");
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("APP001: invalid WORKER_JAVA_TLS_CERT_SHA256");
        }
        return value;
    }

    static SSLContext create(String pin) {
        try {
            var context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new PinnedCertificate(HexFormat.of().parseHex(pin))}, null);
            return context;
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("APP001: cannot initialize the Java replica TLS client", failure);
        }
    }

    private record PinnedCertificate(byte[] expected) implements X509TrustManager {
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String algorithm) throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("missing Java replica certificate");
            try {
                var leaf = chain[0];
                leaf.checkValidity();
                if (!MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded()))) {
                    throw new CertificateException("Java replica certificate pin mismatch");
                }
            } catch (GeneralSecurityException failure) {
                throw new CertificateException("Java replica certificate rejected", failure);
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] certificates, String algorithm) throws CertificateException {
            throw new CertificateException("Java replica pin is valid only for the server");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
