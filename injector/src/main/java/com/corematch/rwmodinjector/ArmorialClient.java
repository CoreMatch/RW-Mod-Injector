package com.corematch.rwmodinjector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

/** Requests stay under the HTTPS root explicitly selected for this game. */
final class ArmorialClient {
    static final int VERIFICATION_VERSION = 2;
    private final URI apiRoot;
    private final int build;
    private final String issuer;
    private final int directoryMaxAge;
    private final boolean includeNormalLobbies;
    private final boolean alternateLobbyModes;
    private final boolean lobbyCodes;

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
        String route = "v1/lobbies";
        if (alternateLobbyModes) {
            route += "?view=modes";
        } else if (includeNormalLobbies) {
            route += "?view=all";
        }
        return LobbySnapshot.parse(request(route, null, null, 65536), Instant.now(),
                VERIFICATION_VERSION, directoryMaxAge, includeNormalLobbies, alternateLobbyModes);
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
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
}
