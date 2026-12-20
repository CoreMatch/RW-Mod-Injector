package com.corematch.rwmodinjector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;

/** Requests stay under the HTTPS root explicitly selected for this game. */
final class ArmorialClient {
    static final int VERIFICATION_VERSION = 2;
    private static final int DESTINATION_VERSION = 3;
    private static final Pattern DESTINATION_ID = Pattern.compile("^[A-Z2-7]{26}$");
    private static final Pattern INVITATION_CODE = Pattern.compile("^[A-Z][0-9]{4}$");
    private final URI apiRoot;
    private final int build;
    private final String issuer;
    private final int directoryMaxAge;
    private final boolean includeNormalLobbies;
    private final boolean alternateLobbyModes;
    private final boolean lobbyCodes;
    private final boolean directoryBrowse;
    private final boolean destinationV3;

    ArmorialClient(URI apiRoot, int build) throws IOException {
        this.apiRoot = apiRoot;
        this.build = build;
        Map<String, Object> metadata = request("v1/metadata", null, null, 4096);
        try {
            issuer = Json.asString(metadata.get("issuer"));
            long maxAge = Json.asLong(metadata.get("directory_max_age_seconds"));
            if (!LaunchCredential.validIssuer(issuer) || maxAge < 1 || maxAge > 15
                    || !Json.asArray(metadata.get("game_versions")).contains((long) build)
                    || !Json.asArray(metadata.get("verification_versions")).contains((long) VERIFICATION_VERSION)) {
                throw new IOException("Gyllir server is incompatible");
            }
            directoryMaxAge = (int) maxAge;
            java.util.List<Object> capabilities = Json.asArray(metadata.get("capabilities"));
            includeNormalLobbies = capabilities.contains("normal_lobbies_v1");
            alternateLobbyModes = includeNormalLobbies && capabilities.contains("lobby_modes_v1");
            lobbyCodes = capabilities.contains("lobby_codes_v1");
            directoryBrowse = capabilities.contains("directory_browse_v1")
                    && capabilities.contains("directory_selection_v1");
            destinationV3 = capabilities.contains("destination_verification_v3")
                    && capabilities.contains("selection_binding_v1");
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid Gyllir metadata");
        }
    }

    CredentialSource.LaunchContext context() {
        return new CredentialSource.LaunchContext(apiRoot, issuer, build,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
    }

    Validated validate(LaunchCredential credential) throws IOException {
        if (!issuer.equals(credential.issuer)) {
            throw new IOException("Gyllir credential issuer mismatch");
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("issuer", issuer);
        input.put("profile_id", credential.profileId);
        input.put("launch_id", credential.launchId);
        input.put("game_version", (long) build);
        Map<String, Object> launch = request("v1/auth/validate", credential, input, 4096);
        try {
            Map<String, Object> profile = Json.asObject(launch.get("selected_profile"));
            String profileId = Json.asString(profile.get("id"));
            String profileName = Json.asString(profile.get("name"));
            String timestamp = Json.asString(launch.get("expires_at"));
            Instant expiry = Instant.parse(timestamp);
            if (launch.size() != 5 || profile.size() != 2 || !issuer.equals(launch.get("issuer"))
                    || !credential.launchId.equals(launch.get("launch_id")) || !Long.valueOf(build).equals(launch.get("game_version"))
                    || !ProfileNames.validProfileId(profileId) || !credential.profileId.equals(profileId)
                    || profileName.isEmpty() || !timestamp.endsWith("Z") || !expiry.isAfter(Instant.now())) {
                throw new IOException("invalid Gyllir validation response");
            }
            return new Validated(issuer, profileId, profileName, expiry);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new IOException("invalid Gyllir validation response");
        }
    }

    static final class Validated {
        final String issuer;
        final String profileId;
        final String profileName;
        final Instant expiresAt;

        Validated(String issuer, String profileId, String profileName, Instant expiresAt) {
            this.issuer = issuer;
            this.profileId = profileId;
            this.profileName = profileName;
            this.expiresAt = expiresAt;
        }
    }

    LobbySnapshot lobbies() throws IOException {
        if (directoryBrowse) {
            return browseDirectory();
        }
        String route = "v1/lobbies";
        if (alternateLobbyModes) {
            route += "?view=modes";
        } else if (includeNormalLobbies) {
            route += "?view=all";
        }
        return LobbySnapshot.parse(request(route, null, null, 65536), Instant.now(),
                VERIFICATION_VERSION, directoryMaxAge, includeNormalLobbies, alternateLobbyModes);
    }

    private LobbySnapshot browseDirectory() throws IOException {
        String cursor = null;
        String snapshotId = null;
        Instant expires = null;
        List<LobbySnapshot.Row> rows = new ArrayList<>();
        Set<String> rowIds = new HashSet<>();
        Set<String> cursors = new LinkedHashSet<>();
        for (int page = 0; page < 256; page++) {
            Instant now = Instant.now();
            StringBuilder route = new StringBuilder("v1/directory/browse?build=").append(build)
                    .append("&capabilities=transport_v2,transport_v3");
            if (cursor != null) {
                route.append("&cursor=").append(URLEncoder.encode(cursor, "UTF-8"));
            }
            LobbySnapshot.DirectoryPage parsed = LobbySnapshot.parseDirectoryPage(
                    request(route.toString(), null, null, 65536), now, directoryMaxAge, issuer);
            if (snapshotId == null) {
                snapshotId = parsed.snapshotId;
                expires = parsed.expiresAt;
            } else if (!snapshotId.equals(parsed.snapshotId)) {
                throw new IOException("Gyllir directory snapshot changed during paging");
            }
            if (parsed.expiresAt.isBefore(expires)) {
                expires = parsed.expiresAt;
            }
            for (LobbySnapshot.Row row : parsed.rows) {
                if (rowIds.add(row.rowId)) {
                    rows.add(row);
                }
            }
            if (parsed.nextCursor == null) {
                return LobbySnapshot.directory(expires, rows);
            }
            if (!cursors.add(parsed.nextCursor)) {
                throw new IOException("Gyllir directory repeated a cursor");
            }
            cursor = parsed.nextCursor;
        }
        throw new IOException("Gyllir directory exceeds the supported page bound");
    }

    boolean usesDirectory() {
        return directoryBrowse;
    }

    LobbySnapshot resolveLobbyCode(String code) throws IOException {
        if (!lobbyCodes) {
            throw new IOException("This Gyllir server cannot resolve lobby codes.");
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("code", code);
        input.put("game_version", (long) build);
        LobbySnapshot snapshot = LobbySnapshot.parse(request("v1/lobbies/resolve", null, input, 4096),
                Instant.now(), VERIFICATION_VERSION, directoryMaxAge, includeNormalLobbies);
        if (snapshot.rows.size() != 1) {
            throw new IOException("Gyllir returned an invalid lobby code destination.");
        }
        return snapshot;
    }

    SelectionResult selectDirectoryRow(LobbySnapshot snapshot, LobbySnapshot.Row row) throws IOException {
        if (!directoryBrowse || snapshot == null || row == null || !row.directory || row.snapshotId.isEmpty()) {
            throw new IOException("Gyllir directory selection is unavailable");
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("snapshot_id", row.snapshotId);
        input.put("row_id", row.rowId);
        input.put("generation", row.generation);
        input.put("mode", row.mode);
        input.put("host", row.host);
        input.put("port", (long) row.port);
        input.put("build", (long) build);
        SelectionResult result = SelectionResult.parse(request("v1/directory/select", null, input, 4096), Instant.now());
        if (!result.host.equals(row.host) || result.port != row.port
                || !result.generation.equals(row.generation) || !result.mode.equals(row.mode)
                || result.build != build || result.transportRevision != row.transportRevision
                || (!row.publicEntry.isEmpty() && !row.publicEntry.equals(result.publicEntry))) {
            throw new IOException("Gyllir selected a different destination");
        }
        return result;
    }

    SelectionResult resolveInvitation(String code) throws IOException {
        if (!directoryBrowse || code == null || !INVITATION_CODE.matcher(code).matches()) {
            throw new IOException("This invitation code is unavailable.");
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("code", code);
        input.put("build", (long) build);
        SelectionResult result = SelectionResult.parse(request("v1/invitations/resolve", null, input, 4096), Instant.now());
        if (result.mode.equals("enhanced") && result.transportRevision == 3 && result.publicEntry.isEmpty()) {
            throw new IOException("This Gyllir server did not identify the public entry");
        }
        return result;
    }

    void approveDestination(LaunchCredential credential, Map<String, Object> request) throws IOException {
        if (!destinationV3) {
            throw new IOException("This Gyllir server does not support v3 destination proof");
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("request_id", opaque());
        input.put("verification_version", (long) DESTINATION_VERSION);
        input.put("launch_id", credential.launchId);
        for (String key : Arrays.asList("attempt_id", "challenge", "public_entry_id", "host", "port",
                "selection", "transfer_reference", "previous_attempt_id")) {
            if (request.containsKey(key)) {
                input.put(key, request.get(key));
            }
        }
        IOException failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (!request("v1/session/destinations/join", credential, input, 4096).isEmpty()) {
                    throw new IOException("invalid Gyllir destination acknowledgement");
                }
                return;
            } catch (IOException e) {
                failure = e;
            }
        }
        throw failure;
    }

    void approve(LaunchCredential credential, Map<String, Object> challenge) throws IOException {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("launch_id", credential.launchId);
        for (String key : Arrays.asList("attempt_id", "challenge", "lobby_id", "host", "port", "previous_attempt_id")) {
            if (challenge.containsKey(key)) {
                input.put(key, challenge.get(key));
            }
        }
        if (!request("v1/session/join", credential, input, 4096).isEmpty()) {
            throw new IOException("invalid Gyllir join acknowledgement");
        }
    }

    private Map<String, Object> request(String route, LaunchCredential credential, Map<String, Object> input,
                                       int limit) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        HttpsURLConnection connection = (HttpsURLConnection) apiRoot.resolve(route).toURL().openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(remainingMillis(deadline));
            connection.setReadTimeout(remainingMillis(deadline));
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "Gyllir/1.0");
            if (input != null) {
                byte[] body = Json.stringify(input).getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type", "application/json");
                if (credential != null) {
                    connection.setRequestProperty("Authorization", credential.authorization());
                }
                try (OutputStream writer = connection.getOutputStream()) {
                    writer.write(body);
                }
            }
            connection.setReadTimeout(remainingMillis(deadline));
            if (connection.getResponseCode() != 200) {
                throw new IOException("Gyllir request was refused");
            }
            if (connection.getContentLengthLong() > limit) {
                throw new IOException("Gyllir response exceeds limit");
            }
            try (InputStream reader = connection.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (;;) {
                    connection.setReadTimeout(remainingMillis(deadline));
                    int count = reader.read(buffer);
                    if (count == -1) {
                        break;
                    }
                    if (count > limit - body.size()) {
                        throw new IOException("Gyllir response exceeds limit");
                    }
                    body.write(buffer, 0, count);
                }
                remainingMillis(deadline);
                Map<String, Object> envelope = Json.asObject(Json.parse(LaunchChannel.decodeUtf8(body.toByteArray())));
                Map<String, Object> meta = Json.asObject(envelope.get("meta"));
                if (envelope.size() != 4 || !Boolean.TRUE.equals(envelope.get("success"))
                        || !(envelope.get("message") instanceof String)
                        || Json.asString(meta.get("request_id")).isEmpty()) {
                    throw new IOException("invalid Gyllir response");
                }
                return Json.asObject(envelope.get("data"));
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid Gyllir response");
        } finally {
            connection.disconnect();
        }
    }

    private static int remainingMillis(long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new IOException("Gyllir request deadline exceeded");
        }
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static String opaque() throws IOException {
        byte[] raw = new byte[32];
        new java.security.SecureRandom().nextBytes(raw);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static final class SelectionResult {
        final String destination;
        final String generation;
        final String host;
        final int port;
        final String mode;
        final int build;
        final String selection;
        final Instant expiresAt;
        final int transportRevision;
        final String publicEntry;

        private SelectionResult(String destination, String generation, String host, int port, String mode, int build,
                                String selection, Instant expiresAt, int transportRevision, String publicEntry) {
            this.destination = destination;
            this.generation = generation;
            this.host = host;
            this.port = port;
            this.mode = mode;
            this.build = build;
            this.selection = selection;
            this.expiresAt = expiresAt;
            this.transportRevision = transportRevision;
            this.publicEntry = publicEntry;
        }

        static SelectionResult parse(Object data, Instant now) throws IOException {
            try {
                Map<String, Object> value = Json.asObject(data);
                Set<String> required = new HashSet<>(Arrays.asList(
                        "destination_id", "generation", "host", "port", "mode", "build", "selection", "expires_at"));
                if (value.size() < required.size() || value.size() > required.size() + 2
                        || !value.keySet().containsAll(required)) {
                    throw new IOException("invalid Gyllir destination selection");
                }
                for (String key : value.keySet()) {
                    if (!required.contains(key) && !"transport_revision".equals(key) && !"public_entry_id".equals(key)) {
                        throw new IOException("unknown Gyllir destination selection field");
                    }
                }
                String destination = Json.asString(value.get("destination_id"));
                String generation = Json.asString(value.get("generation"));
                if (!DESTINATION_ID.matcher(destination).matches() || !validOpaqueText(generation, 128)) {
                    throw new IOException("invalid Gyllir destination identity");
                }
                LaunchChannel.requireHost(value.get("host"));
                LaunchChannel.requirePort(value.get("port"));
                String host = Json.asString(value.get("host"));
                int port = (int) Json.asLong(value.get("port"));
                String mode = Json.asString(value.get("mode"));
                long build = Json.asLong(value.get("build"));
                String selection = Json.asString(value.get("selection"));
                if (!("normal".equals(mode) || "enhanced".equals(mode)) || build != 176
                        || !LaunchChannel.isCanonicalOpaque(selection)) {
                    throw new IOException("invalid Gyllir destination selection");
                }
                String timestamp = Json.asString(value.get("expires_at"));
                Instant expires = Instant.parse(timestamp);
                if (!timestamp.endsWith("Z") || !expires.isAfter(now)
                        || expires.isAfter(now.plusSeconds(60))) {
                    throw new IOException("invalid Gyllir selection deadline");
                }
                int transportRevision = 0;
                if (value.containsKey("transport_revision")) {
                    long revision = Json.asLong(value.get("transport_revision"));
                    if (revision != 2 && revision != 3) {
                        throw new IOException("invalid Gyllir transport revision");
                    }
                    transportRevision = (int) revision;
                }
                String publicEntry = "";
                if (value.containsKey("public_entry_id")) {
                    publicEntry = Json.asString(value.get("public_entry_id"));
                    if (!validOpaqueText(publicEntry, 64)) {
                        throw new IOException("invalid Gyllir public entry");
                    }
                }
                if (transportRevision == 3 && publicEntry.isEmpty()) {
                    throw new IOException("Gyllir v3 destination has no public entry identity");
                }
                return new SelectionResult(destination, generation, host, port, mode, (int) build, selection,
                        expires, transportRevision, publicEntry);
            } catch (IllegalArgumentException | DateTimeParseException e) {
                throw new IOException("invalid Gyllir destination selection");
            }
        }
    }

    private static boolean validOpaqueText(String value, int limit) {
        if (value.isEmpty() || value.length() > limit) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }
}
