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
    private static final String INVITATION_CAPABILITY = "~ext~session_invitation_state_v1";

    private final ArenaGameConnection gameV2;
    private final DestinationConnection gameV3;
    private final ArmorialClient authority;
    private final LaunchCredential credential;
    private final Instant expiresAt;
    private ArenaGameConnection.Admitted currentV2;
    private DestinationConnection.Admitted currentV3;
    private Socket currentSocket;
    private String routeQuery;
    private boolean registered;

    private ArmorialRuntime(ArmorialClient authority, LaunchCredential credential, Instant expiresAt) {
        this.authority = authority;
        this.credential = credential;
        this.expiresAt = expiresAt;
        gameV2 = new ArenaGameConnection((SSLSocketFactory) SSLSocketFactory.getDefault(),
                request -> authority.approve(credential, request), ArmorialClient.VERIFICATION_VERSION);
        gameV3 = new DestinationConnection((SSLSocketFactory) SSLSocketFactory.getDefault(),
                request -> authority.approveDestination(credential, request));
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
        NativeLobbyRefresh.install(instrumentation, authority::lobbies, true, true);
        SessionInvitationState.install(instrumentation);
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
    public String routeQuery() {
        return routeQuery;
    }

    @Override
    public synchronized Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row selection) throws IOException {
        requireAvailableConnection();
        if (authority.usesDirectory()) {
            return dialSelection(authority.selectDirectoryRow(snapshot, selection));
        }
        LobbySnapshot fresh = authority.lobbies();
        return dialLegacy(fresh, fresh.requireSameDestination(selection));
    }

    @Override
    public synchronized Socket connectCode(String code) throws IOException {
        requireAvailableConnection();
        if (authority.usesDirectory()) {
            return dialSelection(authority.resolveInvitation(code));
        }
        LobbySnapshot fresh = authority.resolveLobbyCode(code);
        return dialLegacy(fresh, fresh.rows.get(0));
    }

    private void requireAvailableConnection() throws IOException {
        if (!canTransfer() || (currentSocket != null && !currentSocket.isClosed())) {
            throw new IOException(Localized.message("invitation.unavailable"));
        }
    }

    private Socket dialLegacy(LobbySnapshot fresh, LobbySnapshot.Row destination) throws IOException {
        SessionInvitationState.clear();
        routeQuery = null;
        if (destination.normal) {
            Socket socket = NativeLobbyJoin.connectNormal(destination);
            adoptNormal(socket);
            return socket;
        }
        ArenaGameConnection.Admitted admitted = gameV2.connect(fresh, destination);
        adoptV2(admitted);
        return admitted.socket;
    }

    private Socket dialSelection(ArmorialClient.SelectionResult selected) throws IOException {
        SessionInvitationState.clear();
        if ("normal".equals(selected.mode)) {
            if (selected.transportRevision != 2 && selected.transportRevision != 0) {
                throw new IOException(Localized.message("invitation.incompatibleBuild"));
            }
            routeQuery = INVITATION_CAPABILITY + " ~sel~" + selected.selection;
            Socket socket = NativeLobbyJoin.connectNormal(selected.host, selected.port);
            adoptNormal(socket);
            return socket;
        }
        if (selected.transportRevision == 3) {
            if (selected.publicEntry.isEmpty()) {
                throw new IOException(Localized.message("invitation.incompatibleBuild"));
            }
            routeQuery = INVITATION_CAPABILITY;
            DestinationConnection.Admitted admitted = gameV3.connect(selected);
            adoptV3(admitted);
            return admitted.socket;
        }
        if (selected.publicEntry.isEmpty()) {
            throw new IOException(Localized.message("invitation.incompatibleBuild"));
        }
        routeQuery = INVITATION_CAPABILITY;
        ArenaGameConnection.Admitted admitted = gameV2.connectLobby(
                selected.publicEntry, selected.host, selected.port);
        adoptV2(admitted);
        return admitted.socket;
    }

    private void adoptNormal(Socket socket) {
        currentSocket = socket;
        currentV2 = null;
        currentV3 = null;
        registered = false;
    }

    private void adoptV2(ArenaGameConnection.Admitted admitted) {
        currentSocket = admitted.socket;
        currentV2 = admitted;
        currentV3 = null;
        registered = false;
    }

    private void adoptV3(DestinationConnection.Admitted admitted) {
        currentSocket = admitted.socket;
        currentV3 = admitted;
        currentV2 = null;
        registered = false;
    }

    @Override
    public boolean canTransfer() {
        return expiresAt.isAfter(Instant.now());
    }

    @Override
    public synchronized Socket transfer(Socket source, String host, int port) throws IOException {
        checkPrevious(source);
        SessionInvitationState.clear();
        if (currentV3 != null) {
            DestinationConnection.Admitted admitted = gameV3.transfer(currentV3, host, port);
            adoptV3(admitted);
            return admitted.socket;
        }
        if (currentV2 != null) {
            ArenaGameConnection.Admitted admitted = gameV2.transfer(currentV2, host, port);
            adoptV2(admitted);
            return admitted.socket;
        }
        throw new IOException(Localized.message("invitation.unavailable"));
    }

    @Override
    public synchronized Socket reconnect(Socket source) throws IOException {
        checkPrevious(source);
        SessionInvitationState.clear();
        if (currentV3 != null) {
            DestinationConnection.Admitted admitted = gameV3.reconnect(currentV3);
            adoptV3(admitted);
            return admitted.socket;
        }
        if (currentV2 != null) {
            ArenaGameConnection.Admitted admitted = gameV2.reconnect(currentV2);
            adoptV2(admitted);
            return admitted.socket;
        }
        throw new IOException(Localized.message("invitation.unavailable"));
    }

    private void checkPrevious(Socket source) throws IOException {
        if (!canTransfer() || currentSocket == null || currentSocket != source || !registered) {
            throw new IOException(Localized.message("invitation.unavailable"));
        }
    }

    @Override
    public synchronized boolean registerIdentity(Socket socket, String identity) {
        if (currentSocket == null || currentSocket != socket || registered || !identity.matches("[0-9A-Fa-f]{64}")) {
            return false;
        }
        registered = true;
        return true;
    }

    @Override
    public String connectionFailure() {
        return Localized.message("invitation.verificationFailed");
    }
}
