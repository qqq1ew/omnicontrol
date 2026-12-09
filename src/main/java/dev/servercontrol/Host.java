package dev.servercontrol;

import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * The little bit of the plugin the HTTP layer needs. Lets the API run (and be
 * tested) without a full Minecraft server.
 */
public interface Host {

    String version();

    Logger logger();

    String serverName();

    void reload();

    /** {@code plugins/ServerControl}, where the HTTPS keystore is made. */
    Path dataFolder();

    /** Whether HTTPS is running and has a certificate. */
    boolean tlsEnabled();

    int tlsPort();

    /** The certificate's SHA-256, {@code AB:CD:…}, or null when HTTPS is off. */
    String tlsFingerprint();

    String tlsFingerprintPlain();
}
