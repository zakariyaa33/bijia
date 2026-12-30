import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.conscrypt.Conscrypt;

/** Standalone Windows JDK 17 interoperability test. No Android or application credentials. */
public final class TlsClientProbe {
    private static final String TLS = "TLSv1.3";
    private static final int TIMEOUT_MS = 20_000;
    private static final Provider JSSE = Security.getProvider("SunJSSE");

    private record Identity(PrivateKey key, X509Certificate cert) {}

    private static Identity temporary(String role) throws Exception {
        String password = UUID.randomUUID().toString();
        Path directory = Files.createTempDirectory("tls-probe-");
        Path store = directory.resolve("identity.p12");
        try {
            Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool.exe");
            ProcessBuilder command = new ProcessBuilder(keytool.toString(),
                    "-genkeypair", "-alias", "temp", "-keyalg", "RSA", "-keysize", "2048",
                    "-validity", "1", "-dname", "CN=" + role, "-ext", "SAN=IP:127.0.0.1",
                    "-ext", "EKU=" + role + "Auth", "-storetype", "PKCS12",
                    "-keystore", store.toString(), "-storepass:env", "TEMP_STORE_PASS");
            command.environment().put("TEMP_STORE_PASS", password);
            Process process = command.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
                throw new TimeoutException("keytool");
            }
            if (process.exitValue() != 0) throw new IllegalStateException("keytool");
            KeyStore keys = KeyStore.getInstance(store.toFile(), password.toCharArray());
            return new Identity((PrivateKey) keys.getKey("temp", password.toCharArray()),
                    (X509Certificate) keys.getCertificate("temp"));
        } finally {
            Files.deleteIfExists(store);
            Files.deleteIfExists(directory);
        }
    }

    // Give the TLS implementation only the key selected for this test case.
    private static final class SingleIdentity extends X509ExtendedKeyManager {
        private final Identity self;

        SingleIdentity(Identity self) { this.self = self; }

        public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) {
            return Arrays.asList(types).contains("RSA") ? "temp" : null;
        }

        public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) {
            return chooseClientAlias(types, issuers, null);
        }

        public String chooseServerAlias(String type, Principal[] issuers, Socket socket) {
            return "RSA".equals(type) ? "temp" : null;
        }

        public String[] getClientAliases(String type, Principal[] issuers) {
            return "RSA".equals(type) ? new String[]{"temp"} : null;
        }

        public String[] getServerAliases(String type, Principal[] issuers) {
            return getClientAliases(type, issuers);
        }

        public PrivateKey getPrivateKey(String alias) {
            return "temp".equals(alias) ? self.key() : null;
        }

        public X509Certificate[] getCertificateChain(String alias) {
            return "temp".equals(alias) ? new X509Certificate[]{self.cert()} : null;
        }
    }

    private static SSLContext context(Provider tls, Identity self, X509Certificate peer) throws Exception {
        KeyStore anchors = KeyStore.getInstance("PKCS12");
        anchors.load(null, null);
        anchors.setCertificateEntry("peer", peer);
        TrustManagerFactory trust = TrustManagerFactory.getInstance("PKIX", JSSE);
        trust.init(anchors);
        SSLContext context = SSLContext.getInstance(TLS, tls);
        KeyManager[] keys = self == null ? new KeyManager[0] : new KeyManager[]{new SingleIdentity(self)};
        context.init(keys, trust.getTrustManagers(), null);
        return context;
    }

    private static void verify(SSLSession session, X509Certificate expected) throws Exception {
        expected.checkValidity();
        if (!TLS.equals(session.getProtocol()) || !expected.equals(session.getPeerCertificates()[0])) {
            throw new SSLPeerUnverifiedException("Unexpected peer or protocol");
        }
    }

    private static void accept(SSLServerSocket listener, X509Certificate expected, boolean missingClient)
            throws Exception {
        try (SSLSocket peer = (SSLSocket) listener.accept()) {
            peer.setSoTimeout(TIMEOUT_MS);
            if (!peer.getInetAddress().isLoopbackAddress() || !peer.getNeedClientAuth()) {
                throw new AssertionError("Expected loopback and mandatory client authentication");
            }
            try {
                peer.startHandshake();
            } catch (SSLHandshakeException rejected) {
                // A timeout, aborted socket, unrelated TLS error, or client-side
                // failure alone must never satisfy this SunJSSE negative control.
                if (missingClient && String.valueOf(rejected.getMessage())
                        .endsWith("Empty client certificate chain")) return;
                throw rejected;
            }
            if (missingClient) throw new AssertionError("Accepted a client without a certificate");
            verify(peer.getSession(), expected);
        }
    }

    private static void run(Provider provider, Identity client, Identity server, String expected)
            throws Exception {
        boolean missingClient = expected == null;
        OpaqueTestKey handle = new OpaqueTestKey(client.key());
        Identity offered = missingClient ? null : new Identity(handle, client.cert());
        SSLContext clientContext = context(provider, offered, server.cert());
        SSLContext serverContext = context(JSSE, server, client.cert());
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (SSLServerSocket listener = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0, 1, loopback)) {
            listener.setEnabledProtocols(new String[]{TLS});
            listener.setNeedClientAuth(true);
            listener.setSoTimeout(TIMEOUT_MS);
            Future<Void> result = executor.submit(() -> {
                accept(listener, client.cert(), missingClient);
                return null;
            });
            try (SSLSocket socket = (SSLSocket) clientContext.getSocketFactory()
                    .createSocket(loopback, listener.getLocalPort())) {
                socket.setSoTimeout(TIMEOUT_MS);
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setProtocols(new String[]{TLS});
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
                try {
                    socket.startHandshake();
                    verify(socket.getSession(), server.cert());
                } catch (SSLHandshakeException rejected) {
                    if (!missingClient) throw rejected;
                }
                // A TLS 1.3 client can finish before the server verifies its certificate.
                result.get(TIMEOUT_MS + 1000, TimeUnit.MILLISECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        List<String> calls = handle.operations();
        if (!calls.equals(missingClient ? List.of() : List.of(expected))) {
            System.err.println("Unexpected JCA calls " + calls);
            throw new AssertionError("Unexpected client service");
        }
        String result = missingClient ? "missing client certificate rejected" : "mutual auth " + calls;
        System.out.println("PASS " + provider.getName() + " " + TLS + " " + result);
    }

    public static void main(String[] args) {
        java.util.logging.LogManager.getLogManager().reset();
        try {
            Identity client = temporary("client");
            Identity server = temporary("server");
            if (Security.insertProviderAt(new OpaqueTestKey.TestProvider(), 1) != 1) {
                throw new IllegalStateException("Provider not installed");
            }
            Conscrypt.setUseEngineSocketByDefault(true);
            Provider conscrypt = Conscrypt.newProvider();
            run(conscrypt, client, server, "Cipher.RSA/ECB/NoPadding (ENCRYPT_MODE)");
            run(JSSE, client, server, "Signature.RSASSA-PSS");
            run(conscrypt, client, server, null);
        } catch (Throwable failure) {
            // Do not print exception text, TLS contents, or credential material.
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                System.err.println("FAIL " + cause.getClass().getName());
                for (StackTraceElement frame : cause.getStackTrace()) {
                    if (frame.getClassName().startsWith("TlsClientProbe")
                            || frame.getClassName().startsWith("OpaqueTestKey")) {
                        System.err.println("  at " + frame);
                        break;
                    }
                }
            }
            System.exit(1);
        }
    }
}
