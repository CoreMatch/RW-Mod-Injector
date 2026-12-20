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

/** A fully validated Gyllir directory response, ready for native list publication. */
final class LobbySnapshot {
    final Instant expiresAt;
    final List<Row> rows;

    private LobbySnapshot(Instant expiresAt, List<Row> rows) {
        this.expiresAt = expiresAt;
        this.rows = Collections.unmodifiableList(rows);
    }

    static LobbySnapshot directory(Instant expiresAt, List<Row> rows) {
        return new LobbySnapshot(expiresAt, new ArrayList<Row>(rows));
    }

    Row requireSameDestination(Row selection) throws IOException {
        for (Row row : rows) {
            if (row.sameDestination(selection)) {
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

    /** Strict decoder for one Gyllir /v1/directory/browse page. */
    static DirectoryPage parseDirectoryPage(Object data, Instant now, int maxAge, String expectedIssuer)
            throws IOException {
        try {
            Map<String, Object> page = Json.asObject(data);
            if (page.size() != 5 && page.size() != 6) {
                throw invalid();
            }
            for (String field : new String[]{"issuer", "observed_at", "expires_at", "snapshot_id", "rows"}) {
                if (!page.containsKey(field)) {
                    throw invalid();
                }
            }
            if (page.size() == 6 && !page.containsKey("next_cursor")) {
                throw invalid();
            }
            String issuer = Json.asString(page.get("issuer"));
            if (!issuer.equals(expectedIssuer)) {
                throw invalid();
            }
            Instant observed = readTime(page.get("observed_at"));
            Instant expires = readTime(page.get("expires_at"));
            if (observed.isAfter(now) || !expires.isAfter(now)
                    || Duration.between(observed, expires).compareTo(Duration.ofSeconds(maxAge)) > 0) {
                throw invalid();
            }
            String snapshotId = Json.asString(page.get("snapshot_id"));
            if (!LaunchChannel.isCanonicalOpaque(snapshotId)) {
                throw invalid();
            }
            List<Object> entries = Json.asArray(page.get("rows"));
            if (entries.size() > 64) {
                throw invalid();
            }
            List<Row> rows = new ArrayList<Row>(entries.size());
            Set<String> rowIds = new HashSet<String>();
            for (Object entry : entries) {
                Row row = Row.directory(Json.asObject(entry), snapshotId);
                if (row == null) {
                    // A v3 row without the required public_entry_id is an
                    // incompatible source; do not advertise it as joinable.
                    continue;
                }
                if (!rowIds.add(row.rowId)) {
                    throw invalid();
                }
                rows.add(row);
            }
            String cursor = null;
            if (page.containsKey("next_cursor")) {
                cursor = Json.asString(page.get("next_cursor"));
                if (cursor.isEmpty() || cursor.length() > 512) {
                    throw invalid();
                }
            }
            return new DirectoryPage(issuer, snapshotId, expires, cursor, rows);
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

    static final class DirectoryPage {
        final String issuer;
        final String snapshotId;
        final Instant expiresAt;
        final String nextCursor;
        final List<Row> rows;

        DirectoryPage(String issuer, String snapshotId, Instant expiresAt, String nextCursor, List<Row> rows) {
            this.issuer = issuer;
            this.snapshotId = snapshotId;
            this.expiresAt = expiresAt;
            this.nextCursor = nextCursor;
            this.rows = Collections.unmodifiableList(rows);
        }
    }

    static final class Row {
        final String id;
        final String rowId;
        final String kind;
        final String label;
        final String destinationLabel;
        final String generation;
        final String host;
        final int port;
        final int players;
        final int capacity;
        final String mode;
        final int transportRevision;
        final String publicEntry;
        final String snapshotId;
        final boolean directory;
        final boolean normal;
        final boolean alternateEnhanced;
        final boolean enhancedOption;

        private Row(Row primary) {
            id = primary.id;
            rowId = primary.rowId;
            kind = primary.kind;
            label = primary.label;
            destinationLabel = primary.destinationLabel;
            generation = primary.generation;
            host = primary.host;
            port = primary.port;
            players = primary.players;
            capacity = primary.capacity;
            mode = "enhanced";
            transportRevision = primary.transportRevision;
            publicEntry = primary.publicEntry;
            snapshotId = primary.snapshotId;
            directory = primary.directory;
            normal = false;
            alternateEnhanced = false;
            enhancedOption = true;
        }

        String nativeId() {
            if (directory) {
                return "gyllir:" + rowId;
            }
            return enhancedOption ? "gyllir-enhanced:" + id : id;
        }

        boolean sameDestination(Row other) {
            if (other == null || directory != other.directory) {
                return false;
            }
            if (directory) {
                return rowId.equals(other.rowId) && generation.equals(other.generation)
                        && host.equals(other.host) && port == other.port
                        && mode.equals(other.mode) && transportRevision == other.transportRevision
                        && publicEntry.equals(other.publicEntry);
            }
            return id.equals(other.id) && host.equals(other.host) && port == other.port
                    && normal == other.normal;
        }

        private Row(Map<String, Object> row, int verificationVersion, boolean includeNormal, boolean alternateLobbyModes)
                throws IOException {
            enhancedOption = false;
            alternateEnhanced = row.containsKey("alternate_verification_version");
            directory = false;
            rowId = "";
            kind = "";
            destinationLabel = "";
            generation = "";
            mode = "";
            transportRevision = 0;
            publicEntry = "";
            snapshotId = "";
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

        static Row directory(Map<String, Object> row, String snapshotId) throws IOException {
            Set<String> required = new HashSet<String>(Arrays.asList(
                    "row_id", "kind", "label", "destination_label", "generation", "host", "port",
                    "players", "capacity", "game_version", "mode", "transport_revision"));
            if (row.size() != required.size() && row.size() != required.size() + 1) {
                throw invalid();
            }
            if (!row.keySet().containsAll(required)) {
                throw invalid();
            }
            if (row.size() == required.size() + 1 && !row.containsKey("public_entry_id")) {
                throw invalid();
            }
            String rowId = Json.asString(row.get("row_id"));
            if (!LaunchChannel.isCanonicalOpaque(rowId)) {
                throw invalid();
            }
            String kind = Json.asString(row.get("kind"));
            if (!"public_lobby".equals(kind) && !"player_room".equals(kind) && !"delegated_room".equals(kind)) {
                throw invalid();
            }
            String label = Json.asString(row.get("label"));
            String destinationLabel = Json.asString(row.get("destination_label"));
            if (!validLabel(label) || !validLabel(destinationLabel)) {
                throw invalid();
            }
            String generation = Json.asString(row.get("generation"));
            if (!validOpaqueText(generation, 128)) {
                throw invalid();
            }
            LaunchChannel.requireHost(row.get("host"));
            LaunchChannel.requirePort(row.get("port"));
            String host = Json.asString(row.get("host"));
            int port = (int) Json.asLong(row.get("port"));
            long count = Json.asLong(row.get("players"));
            long max = Json.asLong(row.get("capacity"));
            if (Json.asLong(row.get("game_version")) != 176 || count < 0 || max <= 0 || count > max
                    || max > Integer.MAX_VALUE) {
                throw invalid();
            }
            String mode = Json.asString(row.get("mode"));
            if (!"normal".equals(mode) && !"enhanced".equals(mode)) {
                throw invalid();
            }
            long revision = Json.asLong(row.get("transport_revision"));
            if (revision != 2 && revision != 3) {
                throw invalid();
            }
            String publicEntry = "";
            if (row.containsKey("public_entry_id")) {
                publicEntry = Json.asString(row.get("public_entry_id"));
                if (!validOpaqueText(publicEntry, 64)) {
                    throw invalid();
                }
            } else if (revision == 3) {
                return null;
            }
            if (revision == 3 && publicEntry.isEmpty()) {
                return null;
            }
            return new Row(rowId, kind, label, destinationLabel, generation, host, port, (int) count,
                    (int) max, mode, (int) revision, publicEntry, snapshotId);
        }

        private Row(String rowId, String kind, String label, String destinationLabel, String generation,
                    String host, int port, int players, int capacity, String mode, int transportRevision,
                    String publicEntry, String snapshotId) {
            id = rowId;
            this.rowId = rowId;
            this.kind = kind;
            this.label = label;
            this.destinationLabel = destinationLabel;
            this.generation = generation;
            this.host = host;
            this.port = port;
            this.players = players;
            this.capacity = capacity;
            this.mode = mode;
            this.transportRevision = transportRevision;
            this.publicEntry = publicEntry;
            this.snapshotId = snapshotId;
            directory = true;
            normal = "normal".equals(mode);
            alternateEnhanced = false;
            enhancedOption = false;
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
