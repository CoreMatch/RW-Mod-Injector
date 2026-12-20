package com.corematch.rwmodinjector;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.Base64;

/**
 * Strict length-prefixed JSON framing for the per-launch desktop channel.
 */
public final class LaunchChannel {

    public static final int MAX_FRAME_BYTES = 4096;
    public static final int MAX_LOBBIES_RESULT_BYTES = 65536;
    private static final Pattern LOBBY_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern ERROR_CODE = Pattern.compile("rw_[a-z0-9_]+");

    private LaunchChannel() {
    }

    public static Map<String, Object> readFrame(InputStream input) throws IOException {
        return readFrame(input, false, 1);
    }

    static Map<String, Object> readGameFrame(InputStream input) throws IOException {
        return readGameFrame(input, 1);
    }

    static Map<String, Object> readGameFrame(InputStream input, long version) throws IOException {
        return readFrame(input, true, version);
    }

    private static Map<String, Object> readFrame(InputStream input, boolean game, long version) throws IOException {
        byte[] header = new byte[4];
        readFully(input, header, "frame header");
        long length = ((long) (header[0] & 0xff) << 24)
                | ((long) (header[1] & 0xff) << 16)
                | ((long) (header[2] & 0xff) << 8)
                | (long) (header[3] & 0xff);
        if (length == 0 || length > (game ? MAX_FRAME_BYTES : MAX_LOBBIES_RESULT_BYTES)) {
            throw new IOException("invalid launch channel frame length");
        }

        byte[] payload = new byte[(int) length];
        readFully(input, payload, "frame payload");
        String text = decodeUtf8(payload);
        Map<String, Object> frame;
        try {
            frame = Json.asObject(Json.parse(text));
            validateEnvelope(frame, game, version);
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            // Parser errors can contain input from the bootstrap, including the secret.
            throw new IOException("invalid launch channel JSON frame");
        }
        if (length > MAX_FRAME_BYTES && !"lobbies.result".equals(frame.get("type"))) {
            throw new IOException("launch channel frame exceeds limit");
        }
        return frame;
    }

    public static void writeFrame(OutputStream output, Map<String, Object> frame) throws IOException {
        writeFrame(output, frame, false, 1);
    }

    static void writeGameFrame(OutputStream output, Map<String, Object> frame) throws IOException {
        writeGameFrame(output, frame, 1);
    }

    static void writeGameFrame(OutputStream output, Map<String, Object> frame, long version) throws IOException {
        writeFrame(output, frame, true, version);
    }

    private static void writeFrame(OutputStream output, Map<String, Object> frame, boolean game, long version) throws IOException {
        byte[] payload;
        try {
            validateEnvelope(frame, game, version);
            CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer encoded = encoder.encode(java.nio.CharBuffer.wrap(Json.stringify(frame)));
            payload = new byte[encoded.remaining()];
            encoded.get(payload);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid launch channel frame", e);
        } catch (CharacterCodingException e) {
            throw new IOException("launch channel frame is not valid Unicode", e);
        }

        int limit = "lobbies.result".equals(frame.get("type"))
                ? MAX_LOBBIES_RESULT_BYTES : MAX_FRAME_BYTES;
        if (payload.length == 0 || payload.length > limit) {
            throw new IOException("launch channel frame exceeds limit");
        }
        int length = payload.length;
        output.write((length >>> 24) & 0xff);
        output.write((length >>> 16) & 0xff);
        output.write((length >>> 8) & 0xff);
        output.write(length & 0xff);
        output.write(payload);
        output.flush();
    }

    public static Bootstrap readBootstrap(InputStream input) throws IOException {
        Map<String, Object> frame = readFrame(input);
        if (!"bootstrap".equals(frame.get("type"))) {
            throw new IOException("expected launch bootstrap frame");
        }
        return new Bootstrap(
                ((Long) frame.get("port")).intValue(),
                (String) frame.get("launch_id"),
                (String) frame.get("secret"));
    }

    public static final class Bootstrap {
        final int port;
        final String launchId;
        final String secret;

        private Bootstrap(int port, String launchId, String secret) {
            this.port = port;
            this.launchId = launchId;
            this.secret = secret;
        }
    }

    private static void validateEnvelope(Map<String, Object> frame, boolean game, long expectedVersion) throws IOException {
        Object version = frame.get("v");
        Object type = frame.get("type");
        if (!(version instanceof Long) || ((Long) version).longValue() != expectedVersion
                || !(type instanceof String) || ((String) type).isEmpty()) {
            throw new IOException("invalid launch channel envelope");
        }
        if (game) {
            validateGameMessage(frame, (String) type, expectedVersion);
        } else {
            validateMessage(frame, (String) type);
        }
    }

    private static void validateGameMessage(Map<String, Object> frame, String type, long version) throws IOException {
        switch (type) {
            case "hello":
                if (version == 3) {
                    requireV3Hello(frame);
                    break;
                }
                requireGameFields(frame, frame.containsKey("previous_attempt_id")
                        ? new String[] {"lobby_id", "host", "port", "previous_attempt_id"}
                        : new String[] {"lobby_id", "host", "port"});
                requireLobbyID(frame.get("lobby_id"));
                requireHost(frame.get("host"));
                requirePort(frame.get("port"));
                if (frame.containsKey("previous_attempt_id")) {
                    requireOpaque(frame, "previous_attempt_id");
                }
                break;
            case "challenge":
                requireGameFields(frame, "attempt_id", "challenge", "expires_at");
                requireOpaque(frame, "attempt_id");
                requireOpaque(frame, "challenge");
                if (!(frame.get("expires_at") instanceof String)) {
                    throw new IOException("invalid challenge expiration");
                }
                break;
            case "ready":
                requireGameFields(frame, "attempt_id", "transfer_ports");
                requireOpaque(frame, "attempt_id");
                java.util.List<Object> ports = Json.asArray(frame.get("transfer_ports"));
                if (ports.size() > 64 || new HashSet<Object>(ports).size() != ports.size()) {
                    throw new IOException("invalid transfer ports");
                }
                for (Object port : ports) {
                    requirePort(port);
                }
                break;
            case "error":
                requireGameFields(frame, "code");
                if (!(frame.get("code") instanceof String) || !ERROR_CODE.matcher((String) frame.get("code")).matches()) {
                    throw new IOException("invalid game control error");
                }
                break;
            default:
                throw new IOException("unknown game control message type");
        }
    }

    private static void requireGameFields(Map<String, Object> frame, String... fields) throws IOException {
        if (frame.size() != fields.length + 2 || !frame.keySet().containsAll(Arrays.asList(fields))) {
            throw new IOException("invalid game control message fields");
        }
    }

    private static void requireV3Hello(Map<String, Object> frame) throws IOException {
        boolean selection = frame.containsKey("selection");
        boolean transfer = frame.containsKey("transfer_reference");
        boolean previous = frame.containsKey("previous_attempt_id");
        if ((selection && (transfer || previous)) || (!selection && !(transfer && previous))
                || (!selection && previous && !transfer)) {
            throw new IOException("invalid v3 hello authorization");
        }
        Set<String> allowed = new HashSet<String>(Arrays.asList("v", "type", "host", "port", "public_entry_id"));
        if (selection) {
            allowed.add("selection");
        } else {
            allowed.add("transfer_reference");
            allowed.add("previous_attempt_id");
        }
        if (frame.size() != allowed.size() || !frame.keySet().containsAll(allowed)) {
            throw new IOException("invalid v3 hello fields");
        }
        requireHost(frame.get("host"));
        requirePort(frame.get("port"));
        Object entry = frame.get("public_entry_id");
        if (!(entry instanceof String) || !validOpaqueText((String) entry, 64)) {
            throw new IOException("invalid v3 public entry");
        }
        if (selection) {
            requireOpaque(frame, "selection");
        } else {
            requireOpaque(frame, "transfer_reference");
            requireOpaque(frame, "previous_attempt_id");
        }
    }

    static boolean validOpaqueText(String value, int limit) {
        if (value == null || value.isEmpty() || value.length() > limit) {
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

    private static void validateMessage(Map<String, Object> frame, String type) throws IOException {
        Set<String> required = new HashSet<String>(Arrays.asList("v", "type"));
        Set<String> optional = new HashSet<String>();
        switch (type) {
            case "bootstrap":
                required.addAll(Arrays.asList("port", "launch_id", "secret"));
                break;
            case "launch.authenticate":
                required.addAll(Arrays.asList("launch_id", "secret"));
                break;
            case "launch.ready":
                break;
            case "lobbies.read":
                required.add("request_id");
                break;
            case "lobbies.result":
                required.add("request_id");
                optional.addAll(Arrays.asList("data", "error"));
                break;
            case "connection.approve":
                required.addAll(Arrays.asList(
                        "request_id", "attempt_id", "challenge", "lobby_id", "host", "port"));
                optional.add("previous_attempt_id");
                break;
            case "connection.result":
                required.add("request_id");
                optional.add("error");
                break;
            case "game.status":
                required.addAll(Arrays.asList("request_id", "state"));
                optional.add("attempt_id");
                break;
            case "game.status.result":
                required.add("request_id");
                optional.add("error");
                break;
            case "connection.retry":
                required.addAll(Arrays.asList("attempt_id", "lobby_id", "host", "port"));
                break;
            default:
                throw new IOException("unknown launch channel message type");
        }

        for (String key : frame.keySet()) {
            if (!required.contains(key) && !optional.contains(key)) {
                throw new IOException("unknown launch channel property");
            }
        }
        for (String key : required) {
            if (!frame.containsKey(key)) {
                throw new IOException("missing launch channel property");
            }
        }
        if (frame.containsKey("data") == frame.containsKey("error")
                && "lobbies.result".equals(type)) {
            throw new IOException("lobbies.result requires exactly one of data or error");
        }
        if (frame.containsKey("error") && (!(frame.get("error") instanceof String)
                || !ERROR_CODE.matcher((String) frame.get("error")).matches())) {
            throw new IOException("invalid launch channel error code");
        }
        if (frame.containsKey("data") && !(frame.get("data") instanceof Map)) {
            throw new IOException("invalid lobby result data");
        }

        switch (type) {
            case "bootstrap":
                requirePort(frame.get("port"));
                requireOpaque(frame, "launch_id");
                requireOpaque(frame, "secret");
                break;
            case "launch.authenticate":
                requireOpaque(frame, "launch_id");
                requireOpaque(frame, "secret");
                break;
            case "lobbies.read":
            case "lobbies.result":
            case "connection.result":
            case "game.status.result":
                requireOpaque(frame, "request_id");
                break;
            case "connection.approve":
                requireOpaque(frame, "request_id");
                requireOpaque(frame, "attempt_id");
                requireOpaque(frame, "challenge");
                requireLobbyID(frame.get("lobby_id"));
                requireHost(frame.get("host"));
                requirePort(frame.get("port"));
                if (frame.containsKey("previous_attempt_id")) {
                    requireOpaque(frame, "previous_attempt_id");
                }
                break;
            case "game.status":
                requireOpaque(frame, "request_id");
                Object state = frame.get("state");
                if (!("connected".equals(state) || "disconnected".equals(state)
                        || "failed".equals(state))) {
                    throw new IOException("invalid game status state");
                }
                if (frame.containsKey("attempt_id")) {
                    requireOpaque(frame, "attempt_id");
                }
                break;
            case "connection.retry":
                requireOpaque(frame, "attempt_id");
                requireLobbyID(frame.get("lobby_id"));
                requireHost(frame.get("host"));
                requirePort(frame.get("port"));
                break;
            default:
                break;
        }
    }

    private static void requireOpaque(Map<String, Object> frame, String key) throws IOException {
        Object value = frame.get(key);
        if (!(value instanceof String) || !isCanonicalOpaque((String) value)) {
            throw new IOException("invalid launch channel correlation");
        }
    }

    static boolean isCanonicalOpaque(String value) {
        if (value.length() != 43) {
            return false;
        }
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(value);
            return decoded.length == 32
                    && Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static void requirePort(Object value) throws IOException {
        if (!(value instanceof Long) || ((Long) value).longValue() < 1L
                || ((Long) value).longValue() > 65535L) {
            throw new IOException("invalid launch channel port");
        }
    }

    static void requireLobbyID(Object value) throws IOException {
        if (!(value instanceof String) || !LOBBY_ID.matcher((String) value).matches()) {
            throw new IOException("invalid launch channel lobby id");
        }
    }

    static void requireHost(Object value) throws IOException {
        if (!(value instanceof String)) {
            throw new IOException("invalid launch channel host");
        }
        String host = (String) value;
        if (host.length() > 253 || !host.equals(host.toLowerCase(java.util.Locale.ROOT))
                || host.indexOf('.') < 1 || host.endsWith(".")
                || host.endsWith(".local") || host.endsWith(".localhost")) {
            throw new IOException("invalid launch channel host");
        }
        String[] labels = host.split("\\.", -1);
        for (String label : labels) {
            if (!DNS_LABEL.matcher(label).matches()) {
                throw new IOException("invalid launch channel host");
            }
        }
        String tld = labels[labels.length - 1];
        if (!tld.matches(".*[a-z].*") || "localhost".equals(tld)) {
            throw new IOException("invalid launch channel host");
        }
    }

    static String decodeUtf8(byte[] payload) throws IOException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("launch channel frame is not valid UTF-8", e);
        }
    }

    private static void readFully(InputStream input, byte[] bytes, String part) throws IOException {
        int offset = 0;
        while (offset < bytes.length) {
            int count = input.read(bytes, offset, bytes.length - offset);
            if (count < 0) {
                throw new EOFException("truncated launch channel " + part);
            }
            if (count == 0) {
                int one = input.read();
                if (one < 0) {
                    throw new EOFException("truncated launch channel " + part);
                }
                bytes[offset++] = (byte) one;
            } else {
                offset += count;
            }
        }
    }
}
