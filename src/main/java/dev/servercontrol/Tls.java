package dev.servercontrol;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Logger;

/**
 * HTTPS for the API with a certificate the plugin makes itself.
 *
 * <p>Paper servers rarely have a domain and a certificate of their own, and the omalauncher
 * widget can only send its token over HTTPS. So on first start the plugin creates a self-signed
 * certificate (10 years, RSA 2048), keeps it in {@code plugins/ServerControl/keystore.p12}, prints
 * its SHA-256 and writes it beside the keystore. The phone trusts exactly that certificate by
 * its fingerprint ({@code pin:} in the widget).</p>
 */
public final class Tls {

    private static final String ALIAS = "omnicontrol";
    private static final int YEARS = 10;
    private static final String KEYSTORE_PASSWORD_HINT = "http.tls.keystore-password in config.yml";

    private final Path keystore;
    private final SSLContext context;
    private final X509Certificate certificate;
    private final String fingerprint;      // AB:CD:… (openssl form)
    private final String fingerprintPlain; // abcdef…  (64 hex digits)
    private final String publicKeyPin;     // sha256//… of the public key, for curl --pinnedpubkey

    private Tls(Path keystore, SSLContext context, X509Certificate certificate) {
        this.keystore = keystore;
        this.context = context;
        this.certificate = certificate;
        this.fingerprint = withColons(sha256(certificate));
        this.fingerprintPlain = sha256(certificate);
        this.publicKeyPin = "sha256//" + java.util.Base64.getEncoder()
                .encodeToString(sha256Bytes(certificate.getPublicKey().getEncoded()));
    }

    /**
     * Loads the keystore, or makes a new one when the file is missing.
     *
     * @param keystore    where the PKCS12 keystore lives (made, with its folder)
     * @param password    its password; also used for the key itself
     * @param extraNames  more host names and IPs to put in the certificate besides the
     *                    machine's own; a name may be a DNS name or an IP address
     */
    public static Tls loadOrCreate(Path keystore, String password, List<String> extraNames, Logger logger)
            throws Exception {
        if (password == null || password.isEmpty()) {
            throw new IllegalStateException("The keystore password is empty; set "
                    + KEYSTORE_PASSWORD_HINT + " or delete it to have one made");
        }
        char[] chars = password.toCharArray();
        boolean created = false;
        if (!Files.isRegularFile(keystore)) {
            Files.createDirectories(keystore.toAbsolutePath().getParent());
            create(keystore, chars, names(extraNames), logger);
            created = true;
        }
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            keyStore.load(in, chars);
        } catch (IOException e) {
            throw new IOException("Cannot open the HTTPS keystore " + keystore
                    + " (is " + KEYSTORE_PASSWORD_HINT + " the one it was made with?): " + e.getMessage(), e);
        }
        if (!keyStore.isKeyEntry(ALIAS)) {
            throw new IOException("The HTTPS keystore " + keystore + " has no '" + ALIAS
                    + "' key; delete the file to have a new certificate made");
        }
        Certificate certificate = keyStore.getCertificate(ALIAS);
        if (!(certificate instanceof X509Certificate x509)) {
            throw new IOException("The HTTPS keystore " + keystore + " has no X.509 certificate");
        }
        try {
            x509.checkValidity();
        } catch (Exception e) {
            logger.warning("The HTTPS certificate in " + keystore + " is out of date: " + e.getMessage()
                    + "; delete the file to have a new one made");
            throw e;
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keyStore, chars);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, new SecureRandom());
        Tls tls = new Tls(keystore, context, x509);
        writePublicParts(keystore, x509, tls.fingerprint, tls.fingerprintPlain);
        if (created) {
            logger.info("Made a self-signed HTTPS certificate in " + keystore);
        }
        return tls;
    }

    // ------------------------------------------------------------- making one

    private static void create(Path path, char[] password, List<String> names, Logger logger) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, new SecureRandom());
        KeyPair keyPair = generator.generateKeyPair();

        String commonName = names.isEmpty() ? "Server Control" : names.get(0);
        X500Name subject = new X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.CN, commonName)
                .addRDN(BCStyle.O, "Server Control")
                .build();

        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject,
                new BigInteger(96, new SecureRandom()).abs(),
                Date.from(now.minus(1, ChronoUnit.DAYS)),
                Date.from(now.plus(YEARS * 365L, ChronoUnit.DAYS)),
                subject,
                keyPair.getPublic());

        List<GeneralName> alternativeNames = new ArrayList<>();
        for (String name : names) {
            if (isIp(name)) {
                alternativeNames.add(new GeneralName(GeneralName.iPAddress, name));
            } else {
                alternativeNames.add(new GeneralName(GeneralName.dNSName, name));
            }
        }
        if (!alternativeNames.isEmpty()) {
            builder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(alternativeNames.toArray(new GeneralName[0])));
        }
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        builder.addExtension(Extension.extendedKeyUsage, false,
                new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
        builder.addExtension(Extension.subjectKeyIdentifier, false,
                new JcaX509ExtensionUtils().createSubjectKeyIdentifier(keyPair.getPublic()));

        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate());
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(builder.build(signer));
        certificate.verify(keyPair.getPublic());

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry(ALIAS, keyPair.getPrivate(), password, new Certificate[]{certificate});
        try (OutputStream out = Files.newOutputStream(path)) {
            keyStore.store(out, password);
        }
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Not a POSIX filesystem (Windows): the folder's own permissions apply.
        }
        logger.info("Certificate names: " + String.join(", ", names));
    }

    /** The machine's own addresses first, so the certificate names a browser can check too. */
    private static List<String> names(List<String> extraNames) {
        Set<String> names = new LinkedHashSet<>();
        String host = null;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
        }
        if (host != null && !host.isBlank()) {
            names.add(host);
        }
        names.add("localhost");
        names.addAll(Util.localAddresses());
        names.add("127.0.0.1");
        if (extraNames != null) {
            for (String name : extraNames) {
                if (name != null && !name.isBlank()) {
                    names.add(name.trim());
                }
            }
        }
        return new ArrayList<>(names);
    }

    private static boolean isIp(String name) {
        if (name.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            return true;
        }
        return name.indexOf(':') >= 2 && name.matches("[0-9a-fA-F:.]+");
    }

    // --------------------------------------------------------------- public

    public SSLContext context() {
        return context;
    }

    public X509Certificate certificate() {
        return certificate;
    }

    /** {@code AB:CD:…}, the form openssl prints and the widget's {@code pin:} takes. */
    public String fingerprint() {
        return fingerprint;
    }

    /** The same, 64 lowercase hex digits, as the launcher compares it. */
    public String fingerprintPlain() {
        return fingerprintPlain;
    }

    /** {@code sha256//…}, the pin curl's {@code --pinnedpubkey} understands. */
    public String publicKeyPin() {
        return publicKeyPin;
    }

    public Path keystore() {
        return keystore;
    }

    /** Writes {@code certificate.pem} and {@code certificate-sha256.txt} beside the keystore. */
    private static void writePublicParts(Path keystore, X509Certificate certificate,
                                         String fingerprint, String plain) {
        Path folder = keystore.toAbsolutePath().getParent();
        try {
            String pem = "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(certificate.getEncoded())
                    + "\n-----END CERTIFICATE-----\n";
            Files.writeString(folder.resolve("certificate.pem"), pem, StandardCharsets.US_ASCII);
            Files.writeString(folder.resolve("certificate-sha256.txt"),
                    fingerprint + "\n" + plain + "\n", StandardCharsets.US_ASCII);
        } catch (Exception ignored) {
            // Only a convenience for the user; the API works without it.
        }
    }

    private static byte[] sha256Bytes(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(X509Certificate certificate) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String withColons(String plain) {
        StringBuilder sb = new StringBuilder(plain.length() * 3 / 2);
        for (int i = 0; i < plain.length(); i += 2) {
            if (i > 0) {
                sb.append(':');
            }
            sb.append(plain, i, Math.min(plain.length(), i + 2));
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }
}
