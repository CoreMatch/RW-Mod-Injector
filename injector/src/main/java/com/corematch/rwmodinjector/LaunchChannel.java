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
import java.util.Map;

/**
 * Strict length-prefixed JSON framing for the per-launch desktop channel.
 */
public final class LaunchChannel {

    public static final int MAX_FRAME_BYTES = 4096;
    public static final int MAX_LOBBIES_RESULT_BYTES = 65536;

    private LaunchChannel() {
    }

    public static Map<String, Object> readFrame(InputStream input) throws IOException {
        byte[] header = new byte[4];
        readFully(input, header, "frame header");
        long length = ((long) (header[0] & 0xff) << 24)
                | ((long) (header[1] & 0xff) << 16)
                | ((long) (header[2] & 0xff) << 8)
                | (long) (header[3] & 0xff);
        if (length == 0 || length > MAX_LOBBIES_RESULT_BYTES) {
            throw new IOException("invalid launch channel frame length");
        }

        byte[] payload = new byte[(int) length];
        readFully(input, payload, "frame payload");
        String text = decodeUtf8(payload);
        Map<String, Object> frame;
        try {
            frame = Json.asObject(Json.parse(text));
            validateEnvelope(frame);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid launch channel JSON frame", e);
        }
        if (length > MAX_FRAME_BYTES && !"lobbies.result".equals(frame.get("type"))) {
            throw new IOException("launch channel frame exceeds limit");
        }
        return frame;
    }

    public static void writeFrame(OutputStream output, Map<String, Object> frame) throws IOException {
        byte[] payload;
        try {
            validateEnvelope(frame);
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

    private static void validateEnvelope(Map<String, Object> frame) throws IOException {
        Object version = frame.get("v");
        Object type = frame.get("type");
        if (!(version instanceof Long) || ((Long) version).longValue() != 1L
                || !(type instanceof String) || ((String) type).isEmpty()) {
            throw new IOException("invalid launch channel envelope");
        }
    }

    private static String decodeUtf8(byte[] payload) throws IOException {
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
