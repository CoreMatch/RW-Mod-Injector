package com.corematch.rwmodinjector;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A fully validated Arena directory response, ready for native list publication. */
final class LobbySnapshot {
    final Instant expiresAt;
    final List<Row> rows;

    private LobbySnapshot(Instant expiresAt, List<Row> rows) {
        this.expiresAt = expiresAt;
        this.rows = Collections.unmodifiableList(rows);
    }

    Row requireSameDestination(Row selection) throws IOException {
        for (Row row : rows) {
            if (row.id.equals(selection.id) && row.host.equals(selection.host) && row.port == selection.port
                    && row.normal == selection.normal) {
                return row;
            }
        }
        throw new IOException("Gyllir destination changed");
    }

    static LobbySnapshot request(LaunchChannelClient client) throws IOException {
        Map<String, Object> request = new java.util.LinkedHashMap<String, Object>();
        request.put("v", 1L);
        request.put("type", "lobbies.read");
        Map<String, Object> result = client.request(request);
        if (result.containsKey("error")) {
            throw new IOException("Arena lobby directory is unavailable");
        }
        return parse(result.get("data"), Instant.now());
    }

    static LobbySnapshot parse(Object data, Instant now) throws IOException {
        return parse(data, now, 0, 15);
    }

    static LobbySnapshot parse(Object data, Instant now, int verificationVersion, int maxAge) throws IOException {
        return parse(data, now, verificationVersion, maxAge, false);
    }

    static LobbySnapshot parse(Object data, Instant now, int verificationVersion, int maxAge, boolean includeNormal)
            throws IOException {
        return parse(data, now, verificationVersion, maxAge, includeNormal, false);
    }

    static LobbySnapshot parse(Object data, Instant now, int verificationVersion, int maxAge, boolean includeNormal,
                               boolean alternateLobbyModes) throws IOException {
        try {
            Map<String, Object> snapshot = Json.asObject(data);
            if (verificationVersion == 0) {
                requireFields(snapshot, "observed_at", "expires_at", "lobbies");
            } else {
                requireFields(snapshot, "schema_version", "observed_at", "expires_at", "lobbies");
                if (!Long.valueOf(1).equals(snapshot.get("schema_version"))) {
                    throw invalid();
                }
            }
            Instant observed = readTime(snapshot.get("observed_at"));
            Instant expires = readTime(snapshot.get("expires_at"));
            if (observed.isAfter(now) || !expires.isAfter(now)
                    || Duration.between(observed, expires).compareTo(Duration.ofSeconds(maxAge)) > 0) {
                throw invalid();
            }
            List<Object> entries = Json.asArray(snapshot.get("lobbies"));
            if (entries.size() > 64) {
                throw invalid();
            }
            List<Row> rows = new ArrayList<Row>(entries.size());
            Set<String> ids = new HashSet<String>();
            Set<String> labels = new HashSet<String>();
            Set<String> endpoints = new HashSet<String>();
            for (Object entry : entries) {
                Row row = new Row(Json.asObject(entry), verificationVersion, includeNormal, alternateLobbyModes);
                if (!ids.add(row.id) || !labels.add(row.label.toLowerCase(Locale.ROOT))
                        || !endpoints.add(row.host + ":" + row.port)) {
                    throw invalid();
                }
                rows.add(row);
                if (row.alternateEnhanced) {
                    rows.add(new Row(row));
                }
            }
            return new LobbySnapshot(expires, rows);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw invalid();
        }
    }

    private static Instant readTime(Object value) throws IOException {
        String text = Json.asString(value);
        if (!text.endsWith("Z")) {
            throw invalid();
        }
        return Instant.parse(text);
    }

    private static void requireFields(Map<String, Object> fields, String... expected) throws IOException {
        if (fields.size() != expected.length || !fields.keySet().containsAll(Arrays.asList(expected))) {
            throw invalid();
        }
    }

    private static IOException invalid() {
        return new IOException("invalid Arena lobby snapshot");
    }

    static final class Row {
        final String id;
        final String label;
        final String host;
        final int port;
        final int players;
        final int capacity;
        final boolean normal;
        final boolean alternateEnhanced;
        final boolean enhancedOption;

        private Row(Row primary) {
            id = primary.id;
            label = primary.label;
            host = primary.host;
            port = primary.port;
            players = primary.players;
            capacity = primary.capacity;
            normal = false;
            alternateEnhanced = false;
            enhancedOption = true;
        }

        String nativeId() {
            return enhancedOption ? "gyllir-enhanced:" + id : id;
        }

        private Row(Map<String, Object> row, int verificationVersion, boolean includeNormal, boolean alternateLobbyModes)
                throws IOException {
            enhancedOption = false;
            alternateEnhanced = row.containsKey("alternate_verification_version");
            if (verificationVersion == 0) {
                requireFields(row, "id", "label", "host", "port", "players", "capacity", "game_version");
                normal = false;
            } else {
                if (alternateEnhanced) {
                    requireFields(row, "id", "label", "host", "port", "players", "capacity", "game_version",
                            "verification_version", "alternate_verification_version");
                    if (!alternateLobbyModes || !includeNormal || !Long.valueOf(0).equals(row.get("verification_version"))
                            || !Long.valueOf(verificationVersion).equals(row.get("alternate_verification_version"))) {
                        throw invalid();
                    }
                } else {
                    requireFields(row, "id", "label", "host", "port", "players", "capacity", "game_version",
                            "verification_version");
                }
                Object version = row.get("verification_version");
                normal = includeNormal && Long.valueOf(0).equals(version);
                if (!normal && !Long.valueOf(verificationVersion).equals(version)) {
                    throw invalid();
                }
            }
            LaunchChannel.requireLobbyID(row.get("id"));
            LaunchChannel.requireHost(row.get("host"));
            LaunchChannel.requirePort(row.get("port"));
            id = Json.asString(row.get("id"));
            host = Json.asString(row.get("host"));
            port = (int) Json.asLong(row.get("port"));
            label = Json.asString(row.get("label"));
            long count = Json.asLong(row.get("players"));
            long max = Json.asLong(row.get("capacity"));
            if (Json.asLong(row.get("game_version")) != 176 || !validLabel(label)
                    || count < 0 || max <= count || max > Integer.MAX_VALUE) {
                throw invalid();
            }
            players = (int) count;
            capacity = (int) max;
        }
    }

    private static boolean validLabel(String label) {
        if (label.isEmpty() || label.length() > 15
                || whitespace(label.codePointAt(0)) || whitespace(label.codePointBefore(label.length()))) {
            return false;
        }
        return label.codePoints().noneMatch(c -> Character.isISOControl(c) || ",<>:/\\&".indexOf(c) >= 0);
    }

    private static boolean whitespace(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85;
    }
}
