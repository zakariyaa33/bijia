import java.math.BigInteger;
import java.security.*;
import java.security.interfaces.RSAKey;
import java.security.spec.AlgorithmParameterSpec;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.*;

/**
 * Only this test key has no exportable encoding. Its two JCA adapters simply
 * record which service TLS requested, then delegate to the stock JDK providers.
 * No handshake bytes or key material are recorded.
 */
public final class OpaqueTestKey implements PrivateKey, RSAKey {
    private final transient PrivateKey testKey;
    private final List<String> operations = new CopyOnWriteArrayList<>();

    OpaqueTestKey(PrivateKey testKey) {
        this.testKey = testKey;
    }

    public String getAlgorithm() { return "RSA"; }
    public String getFormat() { return null; }
    public byte[] getEncoded() { return null; }
    public BigInteger getModulus() { return ((RSAKey) testKey).getModulus(); }

    List<String> operations() {
        return List.copyOf(operations);
    }

    private static OpaqueTestKey requireTestKey(Key key) throws InvalidKeyException {
        if (key instanceof OpaqueTestKey opaque) return opaque;
        throw new InvalidKeyException();
    }

    static final class TestProvider extends Provider {
        TestProvider() {
            super("TestClientOnly", "1.0", "Loopback client certificate test");
            register("Cipher", "RSA/ECB/NoPadding", ClientCipher.class);
            register("Signature", "RSASSA-PSS", ClientSignature.class);
        }

        private void register(String type, String algorithm, Class<?> adapter) {
            putService(new Service(this, type, algorithm, adapter.getName(), List.of(),
                    Map.of("SupportedKeyClasses", OpaqueTestKey.class.getName())));
        }
    }

    // Conscrypt 2.5.2 handles TLS CertificateVerify in the TLS stack. This is
    // the JCA operation requested by that stack for an opaque RSA key.
    public static final class ClientCipher extends CipherSpi {
        private final Cipher delegate;
        private OpaqueTestKey client;

        public ClientCipher() throws GeneralSecurityException {
            delegate = Cipher.getInstance("RSA/ECB/NoPadding", "SunJCE");
        }

        protected void engineSetMode(String mode) throws NoSuchAlgorithmException {
            if (!"ECB".equalsIgnoreCase(mode)) throw new NoSuchAlgorithmException();
        }

        protected void engineSetPadding(String padding) throws NoSuchPaddingException {
            if (!"NoPadding".equalsIgnoreCase(padding)) throw new NoSuchPaddingException();
        }

        protected int engineGetBlockSize() { return delegate.getBlockSize(); }
        protected int engineGetOutputSize(int n) { return delegate.getOutputSize(n); }
        protected byte[] engineGetIV() { return delegate.getIV(); }
        protected AlgorithmParameters engineGetParameters() { return delegate.getParameters(); }

        protected void engineInit(int mode, Key key, SecureRandom random) throws InvalidKeyException {
            if (mode != Cipher.ENCRYPT_MODE) throw new InvalidKeyException();
            client = requireTestKey(key);
            delegate.init(mode, client.testKey, random);
        }

        protected void engineInit(int mode, Key key, AlgorithmParameters params, SecureRandom random)
                throws InvalidKeyException, InvalidAlgorithmParameterException {
            if (params != null) throw new InvalidAlgorithmParameterException();
            engineInit(mode, key, random);
        }

        protected void engineInit(int mode, Key key, AlgorithmParameterSpec params, SecureRandom random)
                throws InvalidKeyException, InvalidAlgorithmParameterException {
            if (params != null) throw new InvalidAlgorithmParameterException();
            engineInit(mode, key, random);
        }

        protected byte[] engineUpdate(byte[] input, int start, int length) {
            return delegate.update(input, start, length);
        }

        protected int engineUpdate(byte[] input, int start, int length, byte[] output, int offset)
                throws ShortBufferException {
            return delegate.update(input, start, length, output, offset);
        }

        protected byte[] engineDoFinal(byte[] input, int start, int length)
                throws IllegalBlockSizeException, BadPaddingException {
            client.operations.add("Cipher." + delegate.getAlgorithm() + " (ENCRYPT_MODE)");
            return delegate.doFinal(input, start, length);
        }

        protected int engineDoFinal(byte[] input, int start, int length, byte[] output, int offset)
                throws ShortBufferException, IllegalBlockSizeException, BadPaddingException {
            client.operations.add("Cipher." + delegate.getAlgorithm() + " (ENCRYPT_MODE)");
            return delegate.doFinal(input, start, length, output, offset);
        }
    }

    // SunJSSE uses JCA Signature for the same test, providing a distinct control.
    @SuppressWarnings("deprecation")
    public static final class ClientSignature extends SignatureSpi {
        private final Signature delegate;
        private OpaqueTestKey client;

        public ClientSignature() throws GeneralSecurityException {
            delegate = Signature.getInstance("RSASSA-PSS", "SunRsaSign");
        }

        protected void engineSetParameter(AlgorithmParameterSpec params)
                throws InvalidAlgorithmParameterException {
            delegate.setParameter(params);
        }

        protected AlgorithmParameters engineGetParameters() { return delegate.getParameters(); }
        protected void engineSetParameter(String name, Object value) { throw new UnsupportedOperationException(); }
        protected Object engineGetParameter(String name) { throw new UnsupportedOperationException(); }
        protected void engineInitVerify(PublicKey key) throws InvalidKeyException { throw new InvalidKeyException(); }
        protected boolean engineVerify(byte[] bytes) { throw new UnsupportedOperationException(); }

        protected void engineInitSign(PrivateKey key) throws InvalidKeyException {
            client = requireTestKey(key);
            delegate.initSign(client.testKey);
        }

        protected void engineUpdate(byte b) throws SignatureException { delegate.update(b); }
        protected void engineUpdate(byte[] bytes, int start, int length) throws SignatureException {
            delegate.update(bytes, start, length);
        }

        protected byte[] engineSign() throws SignatureException {
            client.operations.add("Signature." + delegate.getAlgorithm());
            return delegate.sign();
        }
    }
}
