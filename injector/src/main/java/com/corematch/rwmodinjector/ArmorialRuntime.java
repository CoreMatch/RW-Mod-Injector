package com.corematch.rwmodinjector;

import com.corrodinggames.rts.gameFramework.l;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Properties;
import javax.net.ssl.SSLSocketFactory;

/** Online game state for one independently verified Armorial RW launch. */
final class ArmorialRuntime implements NativeLobbyJoin.Connector {
    private static final byte[] BUILD_176 = {
        (byte) 0x8a, 0x55, 0x0a, 0x37, (byte) 0xe2, (byte) 0xd8, (byte) 0xa5, 0x43,
        0x08, 0x66, 0x09, 0x0d, 0x4e, 0x7d, 0x58, (byte) 0x92,
        (byte) 0xf9, 0x01, 0x0b, 0x47, (byte) 0xf5, 0x2a, 0x09, 0x35,
        0x0f, (byte) 0xc6, 0x6c, 0x62, 0x0d, (byte) 0xee, (byte) 0xc9
    };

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
            throw new IOException("Armorial RW requires public api_root and credential_input settings");
        }
        URI root = canonicalRoot(config.getProperty("api_root", ""));
        int build = detectBuild();
        ArmorialClient authority = new ArmorialClient(root, build);
        LaunchCredential credential = source.acquire(authority.context());
        Instant expiry = authority.validate(credential);
        ArmorialRuntime runtime = new ArmorialRuntime(authority, credential, expiry);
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
            throw new IOException("invalid Armorial RW API root");
        }
        return path.endsWith("/") ? uri : URI.create(value + "/");
    }

    private static int detectBuild() throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        URI jar = l.class.getProtectionDomain().getCodeSource().getLocation().toURI();
        try (InputStream reader = Files.newInputStream(Paths.get(jar))) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                hash.update(buffer, 0, count);
            }
        }
        if (!Arrays.equals(BUILD_176, hash.digest())) {
            throw new IOException("unsupported Armorial RW game build");
        }
        return 176;
    }

    @Override
    public synchronized Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row selection) throws IOException {
        if (!canTransfer() || !snapshot.expiresAt.isAfter(Instant.now())
                || (current != null && !current.socket.isClosed())) {
            throw new IOException("Armorial RW selection is no longer current");
        }
        LobbySnapshot fresh = authority.lobbies();
        for (LobbySnapshot.Row row : fresh.rows) {
            if (row.id.equals(selection.id) && row.host.equals(selection.host) && row.port == selection.port) {
                return admit(game.connect(fresh, row));
            }
        }
        throw new IOException("Armorial RW destination changed");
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
            throw new IOException("Armorial RW connection is no longer current");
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
        return "Armorial RW connection failed. Refresh the lobby list and try again.";
    }
}
