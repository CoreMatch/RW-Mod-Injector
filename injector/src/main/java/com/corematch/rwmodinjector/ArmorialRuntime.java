package com.corematch.rwmodinjector;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;
import java.util.Properties;
import javax.net.ssl.SSLSocketFactory;

/** Online game state for one independently verified Gyllir launch. */
final class ArmorialRuntime implements NativeLobbyJoin.Connector {
    private static final String BUILD_176_SHA256 =
            "8a550a37e2d8a5430866090d4e7d5892f9010b47f52a5a09350fc66c620deec9";

    private final ArenaGameConnection game;
    private final ArmorialClient authority;
    private final Instant expiresAt;
    private ArenaGameConnection.Admitted current;
    private boolean registered;

    private ArmorialRuntime(ArmorialClient authority, LaunchCredential credential, Instant expiresAt) {
        this.authority = authority;
        this.expiresAt = expiresAt;
        game = new ArenaGameConnection((SSLSocketFactory) SSLSocketFactory.getDefault(),
                request -> authority.approve(credential, request), ArmorialClient.VERIFICATION_VERSION);
    }

    static void start(String configPath, Instrumentation instrumentation, CredentialSource source) throws Exception {
        Properties config = new Properties();
        try (InputStream file = Files.newInputStream(Paths.get(configPath))) {
            config.load(file);
        }
        if (config.size() != 2 || !"stdin".equals(config.getProperty("credential_input"))) {
            throw new IOException("Gyllir requires public api_root and credential_input settings");
        }
        URI root = canonicalRoot(config.getProperty("api_root", ""));
        try {
            RwPreferences.installHooks(instrumentation);
        } catch (IOException | RuntimeException e) {
            RwPreferences.release();
            throw e;
        }
        int build = detectBuild();
        ArmorialClient authority = new ArmorialClient(root, build);
        LaunchCredential credential = source.acquire(authority.context());
        ArmorialClient.Validated validated = authority.validate(credential);
        ArmorialRuntime runtime = new ArmorialRuntime(authority, credential, validated.expiresAt);
        try {
            ProfileNames.require(validated.profileName);
            RwPreferences.prepare(validated.issuer, validated.profileId, validated.profileName);
        } catch (IOException | RuntimeException e) {
            RwPreferences.release();
            throw e;
        }
        NativeLobbyJoin.install(instrumentation, runtime);
        NativeLobbyRefresh.install(instrumentation, authority::lobbies, true);
    }

    static URI canonicalRoot(String value) throws IOException {
        URI uri = URI.create(value);
        String path = uri.getRawPath();
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535))
                || !path.matches("(/[A-Za-z0-9_-]+)*/?")) {
            throw new IOException("invalid Gyllir API root");
        }
        return path.endsWith("/") ? uri : URI.create(value + "/");
    }

    private static int detectBuild() throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        Class<?> game = Class.forName("com.corrodinggames.rts.gameFramework.l", false,
                ArmorialRuntime.class.getClassLoader());
        URI jar = game.getProtectionDomain().getCodeSource().getLocation().toURI();
        try (InputStream reader = Files.newInputStream(Paths.get(jar))) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                hash.update(buffer, 0, count);
            }
        }
        StringBuilder fingerprint = new StringBuilder(64);
        for (byte value : hash.digest()) {
            fingerprint.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        if (!BUILD_176_SHA256.contentEquals(fingerprint)) {
            throw new IOException("unsupported Gyllir game build");
        }
        return 176;
    }

    @Override
    public boolean revalidatesExpiredSelection() {
        return true;
    }

    @Override
    public boolean usesGyllirCodes() {
        return true;
    }

    @Override
    public synchronized Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row selection) throws IOException {
        requireAvailableConnection();
        LobbySnapshot fresh = authority.lobbies();
        return dial(fresh, fresh.requireSameDestination(selection));
    }

    @Override
    public synchronized Socket connectCode(String code) throws IOException {
        requireAvailableConnection();
        LobbySnapshot fresh = authority.resolveLobbyCode(code);
        return dial(fresh, fresh.rows.get(0));
    }

    private void requireAvailableConnection() throws IOException {
        if (!canTransfer() || (current != null && !current.socket.isClosed())) {
            throw new IOException("Gyllir selection is no longer current");
        }
    }

    private Socket dial(LobbySnapshot fresh, LobbySnapshot.Row destination) throws IOException {
        if (destination.normal) {
            return NativeLobbyJoin.connectNormal(destination);
        }
        return admit(game.connect(fresh, destination));
    }

    @Override
    public boolean canTransfer() {
        return expiresAt.isAfter(Instant.now());
    }

    @Override
    public synchronized Socket transfer(Socket source, String host, int port) throws IOException {
        checkPrevious(source);
        return admit(game.transfer(current, host, port));
    }

    @Override
    public synchronized Socket reconnect(Socket source) throws IOException {
        checkPrevious(source);
        return admit(game.reconnect(current));
    }

    private void checkPrevious(Socket source) throws IOException {
        if (!canTransfer() || current == null || current.socket != source || !registered) {
            throw new IOException("Gyllir connection is no longer current");
        }
    }

    private Socket admit(ArenaGameConnection.Admitted next) {
        current = next;
        registered = false;
        return next.socket;
    }

    @Override
    public synchronized boolean registerIdentity(Socket socket, String identity) {
        if (current == null || current.socket != socket || registered || !identity.matches("[0-9A-Fa-f]{64}")) {
            return false;
        }
        registered = true;
        return true;
    }

    @Override
    public String connectionFailure() {
        return "Gyllir connection failed. Refresh the lobby list and try again.";
    }
}
