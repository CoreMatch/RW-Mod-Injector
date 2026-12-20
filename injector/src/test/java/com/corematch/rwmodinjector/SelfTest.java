package com.corematch.rwmodinjector;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CI 自测试 (零依赖, 纯逻辑面): JSON 通道 / 清单解析 / 失败文案分类.
 *
 * 不触碰引擎桩 —— 这些路径在真实客户端里由 E2E 演练覆盖 (设计 §8/§11),
 * 这里只锁纯函数行为, 防止回归. 任一断言失败即非零退出.
 */
public final class SelfTest {

    private static int failures;

    public static void main(String[] args) {
        jsonBasics();
        launchChannelFrames();
        launchChannelClient();
        lobbySnapshots();
        normalLobbyModes();
        directJoinCodes();
        profileNames();
        preferencesIsolation();
        manifestParse();
        failureClassification();
        if (failures > 0) {
            System.err.println(failures + " assertion(s) failed");
            System.exit(1);
        }
        System.out.println("SelfTest: all assertions passed");
    }

    private static void check(boolean cond, String what) {
        if (!cond) {
            failures++;
            System.err.println("FAIL: " + what);
        }
    }

    private static void directJoinCodes() {
        check("A0123".equals(NativeLobbyJoin.lobbyCode("\u3000a0123\u00a0")), "normalize an ASCII code");
        check(NativeLobbyJoin.lobbyCode("A１２３４") == null, "reject non-ASCII digits");
        check(NativeLobbyJoin.lobbyCode("A0123:5123") == null, "literal host and port is not a code");
        for (String address : new String[]{"get|legacy", "a.relay", "[TCP]a.relay",
                "a.relay.corrodinggames.com.:5123", "A12345"}) {
            check(NativeLobbyJoin.stockLookup(address), "stop native Relay expansion " + address);
        }
        for (String address : new String[]{"localhost", "192.0.2.11:5123", "[2001:db8::1]:5123",
                "lobby.test:5123", "lobby.test:5123/~hosted~ABCDEFGHIJABCDEFGHIJABCDEF"}) {
            check(!NativeLobbyJoin.stockLookup(address), "preserve native address and trusted redirect " + address);
        }
    }

    private static void lobbySnapshots() {
        Instant now = Instant.parse("2026-12-16T08:00:05Z");
        String first = "{\"id\":\"mca-a\",\"label\":\"CoreMatch\","
                + "\"host\":\"lobby.example.invalid\",\"port\":5123,"
                + "\"players\":3,\"capacity\":10,\"game_version\":176}";
        String snapshot = "{\"observed_at\":\"2026-12-16T08:00:00Z\","
                + "\"expires_at\":\"2026-12-16T08:00:15Z\",\"lobbies\":[%s]}";
        String good = String.format(snapshot, first);
        try {
            LobbySnapshot result = LobbySnapshot.parse(Json.parse(good), now);
            check(result.rows.size() == 1 && result.rows.get(0).port == 5123
                    && "mca-a".equals(result.rows.get(0).id), "complete lobby snapshot accepted");
            check(LobbySnapshot.parse(Json.parse(String.format(snapshot, "")), now).rows.isEmpty(),
                    "empty lobby snapshot accepted");
            Instant confirmationTime = now.plusSeconds(15);
            String fresh = good.replace("08:00:00Z", "08:00:18Z").replace("08:00:15Z", "08:00:30Z");
            LobbySnapshot refreshed = LobbySnapshot.parse(Json.parse(fresh), confirmationTime);
            check(refreshed.requireSameDestination(result.rows.get(0)) == refreshed.rows.get(0),
                    "expired display row resolves to exactly the same destination in the fresh snapshot");
            for (String changed : new String[]{fresh.replace("mca-a", "mca-b"),
                    fresh.replace("lobby.example.invalid", "other.example.invalid"), fresh.replace("5123", "5124")}) {
                LobbySnapshot different = LobbySnapshot.parse(Json.parse(changed), confirmationTime);
                try {
                    different.requireSameDestination(result.rows.get(0));
                    check(false, "fresh directory must reject a changed destination");
                } catch (IOException expected) {
                    // A different destination requires a new user selection.
                }
            }
        } catch (IOException e) {
            check(false, "valid lobby snapshot rejected");
        }

        String[] rejected = {
            good.replace("08:00:15Z", "08:00:05Z"),
            good.replace("08:00:15Z", "08:00:16Z"),
            good.replace("08:00:00Z", "08:00:06Z"),
            good.replace("176", "176.0"),
            good.replace("\"players\":3", "\"players\":10"),
            good.replace("CoreMatch", "Core,Match"),
            good.replace("lobby.example.invalid", "127.0.0.1"),
            good.replace("\"game_version\":176", "\"game_version\":176,\"extra\":true"),
            String.format(snapshot, first + "," + first.replace("mca-a", "mca-b")
                    .replace("CoreMatch", "Other")),
            String.format(snapshot, first + "," + first.replace("mca-a", "mca-b")
                    .replace("5123", "5124").replace("CoreMatch", "corematch")),
        };
        for (int index = 0; index < rejected.length; index++) {
            try {
                LobbySnapshot.parse(Json.parse(rejected[index]), now);
                check(false, "lobby snapshot must reject invalid fixture " + index);
            } catch (IOException expected) {
                // The whole snapshot is rejected; no partial result can escape.
            }
        }
    }

    private static void normalLobbyModes() {
        Instant now = Instant.parse("2026-12-16T08:00:05Z");
        String listing = "{\"schema_version\":1,\"observed_at\":\"2026-12-16T08:00:00Z\","
                + "\"expires_at\":\"2026-12-16T08:00:15Z\",\"lobbies\":[{\"id\":\"gw01\","
                + "\"label\":\"GW01\",\"host\":\"lobby.example.invalid\",\"port\":5123,"
                + "\"players\":0,\"capacity\":10,\"game_version\":176,\"verification_version\":0}]}";
        try {
            LobbySnapshot normal = LobbySnapshot.parse(Json.parse(listing), now, 2, 15, true);
            check(normal.rows.get(0).normal, "negotiated normal room uses stock mode");
            String dualListing = listing.replace("\"verification_version\":0", "\"verification_version\":0,"
                    + "\"alternate_verification_version\":2");
            LobbySnapshot dual = LobbySnapshot.parse(Json.parse(dualListing), now, 2, 15, true, true);
            check(dual.rows.size() == 2 && dual.rows.get(0).normal && !dual.rows.get(1).normal
                    && dual.rows.get(1).enhancedOption
                    && !dual.rows.get(0).nativeId().equals(dual.rows.get(1).nativeId()),
                    "dual lobby must preserve Normal and expose a distinct Enhanced row");
            try {
                normal.requireSameDestination(dual.rows.get(1));
                check(false, "withdrawn Enhanced choice must never become Normal");
            } catch (IOException expected) {
            }
            try {
                LobbySnapshot.parse(Json.parse(dualListing), now, 2, 15, true);
                check(false, "legacy directory reader must reject an unnegotiated alternate mode");
            } catch (IOException expected) {
            }
            LobbySnapshot enhanced = LobbySnapshot.parse(
                    Json.parse(listing.replace("\"verification_version\":0", "\"verification_version\":2")),
                    now, 2, 15, true);
            check(!enhanced.rows.get(0).normal, "opted-in Enhanced room retains verification");
            try {
                enhanced.requireSameDestination(normal.rows.get(0));
                check(false, "a room mode change must require a new selection");
            } catch (IOException expected) {
                // The previously confirmed stock mode is no longer available.
            }
        } catch (IOException e) {
            check(false, "valid mixed-view lobby fixture rejected");
        }
        try {
            LobbySnapshot.parse(Json.parse(listing), now, 2, 15);
            check(false, "Enhanced-only directory must reject an unnegotiated normal entry");
        } catch (IOException expected) {
            // A normal entry requires explicit support for the mixed view.
        }
    }

    private static void jsonBasics() {
        Object root = Json.parse("{\"a\":\"x\",\"n\":42,\"arr\":[1,\"two\"],\"nil\":null}");
        Map<String, Object> obj = Json.asObject(root);
        check("x".equals(Json.asString(obj.get("a"))), "Json string field");
        check(Json.asLong(obj.get("n")) == 42L, "Json number field");
        List<Object> arr = Json.asArray(obj.get("arr"));
        check(arr.size() == 2 && "two".equals(Json.asString(arr.get(1))), "Json array");
        check(obj.get("nil") == null, "Json null");
        // 转义与中文
        Map<String, Object> esc = Json.asObject(Json.parse("{\"s\":\"a\\\"b\\u4e2d\"}"));
        check("a\"b\u4e2d".equals(Json.asString(esc.get("s"))), "Json escapes");

        Map<String, Object> value = new LinkedHashMap<String, Object>();
        value.put("text", "quote \" slash \\ newline\n tab\t control\u0001 中文 😀");
        value.put("items", java.util.Arrays.asList(Boolean.TRUE, 7L, null));
        String encoded = Json.stringify(value);
        Map<String, Object> decoded = Json.asObject(Json.parse(encoded));
        check(value.get("text").equals(decoded.get("text")), "Json stringify escapes and Unicode");
        List<Object> items = Json.asArray(decoded.get("items"));
        check(items.size() == 3 && Boolean.TRUE.equals(items.get(0))
                && Json.asLong(items.get(1)) == 7L && items.get(2) == null,
                "Json stringify nested values");
        check(rejectsJson("{\"a\":1,\"a\":2}"), "Json rejects duplicate properties");
        check(rejectsJson("{\"outer\":{\"a\":1,\"a\":2}}"),
                "Json rejects nested duplicate properties");
        check(rejectsJson("{\"a\":01}"), "Json rejects leading-zero numbers");
        check(rejectsJson("{\"a\":1.}"), "Json rejects incomplete fraction");
        check(rejectsJson("{\"a\":\"raw\nline\"}"), "Json rejects raw control characters");
        check(rejectsJson("{\"a\":\"\\uD800\"}"), "Json rejects unpaired escaped surrogate");
        check(rejectsStringify(Double.valueOf(Double.NaN)), "Json rejects non-finite numbers");
        check(rejectsStringify(new Object()), "Json rejects unsupported values");
        Map<Object, Object> invalidKey = new LinkedHashMap<Object, Object>();
        invalidKey.put(Integer.valueOf(1), "value");
        check(rejectsStringify(invalidKey), "Json rejects non-string object keys");
    }

    private static void launchChannelFrames() {
        Map<String, Object> frame = channelFrame("game.status");
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try {
            LaunchChannel.writeFrame(encoded, frame);
            byte[] bytes = encoded.toByteArray();
            int payloadLength = bytes.length - 4;
            check((bytes[0] & 0xff) == ((payloadLength >>> 24) & 0xff)
                    && (bytes[1] & 0xff) == ((payloadLength >>> 16) & 0xff)
                    && (bytes[2] & 0xff) == ((payloadLength >>> 8) & 0xff)
                    && (bytes[3] & 0xff) == (payloadLength & 0xff),
                    "LaunchChannel uses four-byte big-endian length");

            InputStream oneByteAtATime = new ByteArrayInputStream(bytes) {
                @Override
                public synchronized int read(byte[] target, int offset, int length) {
                    return super.read(target, offset, Math.min(length, 1));
                }
            };
            Map<String, Object> decoded = LaunchChannel.readFrame(oneByteAtATime);
            check("game.status".equals(decoded.get("type"))
                    && opaqueID().equals(decoded.get("request_id")),
                    "LaunchChannel reads partial stream data");
        } catch (IOException e) {
            check(false, "LaunchChannel round trip: " + e);
        }

        check(rejectsFrame(new byte[] {0, 0, 0}), "LaunchChannel rejects truncated header");
        check(rejectsFrame(new byte[] {0, 0, 0, 4, '{', '}'}),
                "LaunchChannel rejects truncated payload");
        check(rejectsFrame(new byte[] {0, 0, 0, 2, (byte) 0xc3, 0x28}),
                "LaunchChannel rejects invalid UTF-8");
        check(rejectsFrame(new byte[] {0, 0, 0, 0x10, 0x01}),
                "LaunchChannel rejects oversized frame length");
        check(rejectsFrame(frameBytes("{\"v\":1,\"type\":\"game.status\",\"type\":\"game.status\"}")),
                "LaunchChannel rejects duplicate JSON properties");
        check(rejectsFrame(frameBytes("{\"v\":2,\"type\":\"game.status\"}")),
                "LaunchChannel rejects unsupported protocol version");
        check(rejectsFrame(frameBytes("{\"v\":1,\"type\":\"lobbies.read\",\"request_id\":\""
                        + opaqueID() + "\",\"unexpected\":true}")),
                "LaunchChannel rejects unknown message properties");
        check(rejectsFrame(frameBytes("{\"v\":1,\"type\":\"lobbies.read\",\"request_id\":\"bad\"}")),
                "LaunchChannel rejects non-canonical correlation values");
        check(rejectsFrame(frameBytes("{\"v\":1,\"type\":\"connection.result\",\"request_id\":\""
                        + opaqueID() + "\",\"error\":\"not-stable\"}")),
                "LaunchChannel rejects free-form error text");

        Map<String, Object> bootstrap = channelFrame("bootstrap");
        bootstrap.put("port", Long.valueOf(43210));
        bootstrap.put("launch_id", opaqueID());
        bootstrap.put("secret", opaqueID());
        ByteArrayOutputStream bootstrapBytes = new ByteArrayOutputStream();
        try {
            LaunchChannel.writeFrame(bootstrapBytes, bootstrap);
            check("bootstrap".equals(LaunchChannel.readFrame(
                    new ByteArrayInputStream(bootstrapBytes.toByteArray())).get("type")),
                    "LaunchChannel validates bootstrap frame");
        } catch (IOException e) {
            check(false, "LaunchChannel bootstrap frame: " + e);
        }

        ByteArrayOutputStream largeResult = new ByteArrayOutputStream();
        Map<String, Object> result = channelFrame("lobbies.result");
        Map<String, Object> resultData = new LinkedHashMap<String, Object>();
        resultData.put("payload", repeat('x', 5000));
        result.put("data", resultData);
        try {
            LaunchChannel.writeFrame(largeResult, result);
            Map<String, Object> decoded = LaunchChannel.readFrame(
                    new ByteArrayInputStream(largeResult.toByteArray()));
            check(((String) Json.asObject(decoded.get("data")).get("payload")).length() == 5000,
                    "LaunchChannel permits bounded lobby result frames");
        } catch (IOException e) {
            check(false, "LaunchChannel lobby result frame: " + e);
        }

        Map<String, Object> oversizedRequest = channelFrame("connection.result");
        oversizedRequest.put("error", "rw_" + repeat('x', LaunchChannel.MAX_FRAME_BYTES));
        try {
            LaunchChannel.writeFrame(new ByteArrayOutputStream(), oversizedRequest);
            check(false, "LaunchChannel rejects oversized ordinary frames");
        } catch (IOException expected) {
            check(true, "LaunchChannel rejects oversized ordinary frames");
        }
        Map<String, Object> malformedUnicode = channelFrame("game.status");
        malformedUnicode.put("data", "\ud800");
        try {
            LaunchChannel.writeFrame(new ByteArrayOutputStream(), malformedUnicode);
            check(false, "LaunchChannel rejects malformed Unicode");
        } catch (IOException expected) {
            check(true, "LaunchChannel rejects malformed Unicode");
        }
    }

    private static void launchChannelClient() {
        ServerSocket server = null;
        LaunchChannelClient client = null;
        AtomicReference<Throwable> serverFailure = new AtomicReference<Throwable>();
        AtomicReference<Boolean> authenticated = new AtomicReference<Boolean>(false);
        AtomicReference<Boolean> receivedRequest = new AtomicReference<Boolean>(false);
        AtomicReference<Map<String, Object>> receivedRetry = new AtomicReference<>();
        CountDownLatch receiverReady = new CountDownLatch(1);
        CountDownLatch retryReceived = new CountDownLatch(1);
        try {
            server = new ServerSocket(0, 1,
                    java.net.InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
            server.setSoTimeout(5000);
            String launchId = opaqueID();
            String secret = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(new byte[32]);
            Map<String, Object> bootstrapFrame = channelFrame("bootstrap");
            bootstrapFrame.put("port", Long.valueOf(server.getLocalPort()));
            bootstrapFrame.put("launch_id", launchId);
            bootstrapFrame.put("secret", secret);
            ByteArrayOutputStream bootstrapBytes = new ByteArrayOutputStream();
            LaunchChannel.writeFrame(bootstrapBytes, bootstrapFrame);
            LaunchChannel.Bootstrap bootstrap = LaunchChannel.readBootstrap(
                    new ByteArrayInputStream(bootstrapBytes.toByteArray()));

            ServerSocket desktop = server;
            Thread peer = new Thread(() -> {
                try (Socket socket = desktop.accept()) {
                    socket.setSoTimeout(5000);
                    Map<String, Object> auth = LaunchChannel.readFrame(socket.getInputStream());
                    authenticated.set("launch.authenticate".equals(auth.get("type"))
                                    && launchId.equals(auth.get("launch_id"))
                                    && secret.equals(auth.get("secret")));
                    LaunchChannel.writeFrame(socket.getOutputStream(), channelFrame("launch.ready"));
                    if (!receiverReady.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("retry receiver was not installed");
                    }
                    Map<String, Object> retry = channelFrame("connection.retry");
                    retry.put("attempt_id", launchId);
                    retry.put("lobby_id", "mca-fixture");
                    retry.put("host", "arena.example.invalid");
                    retry.put("port", 5123L);
                    LaunchChannel.writeFrame(socket.getOutputStream(), retry);
                    Map<String, Object> request = LaunchChannel.readFrame(socket.getInputStream());
                    receivedRequest.set("lobbies.read".equals(request.get("type")));
                    Map<String, Object> response = channelFrame("lobbies.result");
                    response.put("request_id", request.get("request_id"));
                    LaunchChannel.writeFrame(socket.getOutputStream(), response);
                    Map<String, Object> next = LaunchChannel.readFrame(socket.getInputStream());
                    if (request.get("request_id").equals(next.get("request_id"))) {
                        throw new IOException("request ID was reused");
                    }
                    LaunchChannel.writeFrame(socket.getOutputStream(), response);
                    if (socket.getInputStream().read() != -1) {
                        throw new IOException("channel stayed open after mismatched response");
                    }
                } catch (Throwable e) {
                    serverFailure.set(e);
                }
            }, "launch-channel-self-test");
            peer.start();

            try {
                LaunchChannelClient.connect(bootstrap, () -> {
                    throw new IOException("native hook unavailable");
                });
                check(false, "LaunchChannelClient refuses authentication before hook readiness");
            } catch (IOException expected) {
                check(true, "LaunchChannelClient refuses authentication before hook readiness");
            }
            final boolean[] hooksVerified = {false};
            client = LaunchChannelClient.connect(bootstrap, () -> hooksVerified[0] = true);
            check(hooksVerified[0], "LaunchChannelClient checks hook readiness before connect");
            client.onRetry(frame -> {
                receivedRetry.set(frame);
                retryReceived.countDown();
            });
            receiverReady.countDown();
            check(retryReceived.await(2, TimeUnit.SECONDS) && launchId.equals(receivedRetry.get().get("attempt_id")),
                    "LaunchChannelClient receives a correlated retry while idle");
            Map<String, Object> response = client.request(channelFrame("lobbies.read"));
            check("lobbies.result".equals(response.get("type")),
                    "LaunchChannelClient accepts typed desktop responses");
            try {
                client.request(channelFrame("lobbies.read"));
                check(false, "LaunchChannelClient rejects stale response IDs");
            } catch (IOException expected) {
                check("unexpected launch channel response".equals(expected.getMessage()),
                        "LaunchChannelClient rejects stale response IDs");
            }
            peer.join(5000);
            check(!peer.isAlive(), "LaunchChannelClient self-test peer completes");
            check(Boolean.TRUE.equals(authenticated.get()), "LaunchChannelClient authenticates its launch");
            check(Boolean.TRUE.equals(receivedRequest.get()), "LaunchChannelClient sends typed requests");
            check(serverFailure.get() == null, "LaunchChannelClient desktop peer: " + serverFailure.get());
        } catch (Throwable e) {
            check(false, "LaunchChannelClient round trip: " + e);
        } finally {
            if (client != null) {
                try {
                    client.close();
                } catch (IOException ignored) {
                    // Test cleanup only.
                }
            }
            if (server != null) {
                try {
                    server.close();
                } catch (IOException ignored) {
                    // Test cleanup only.
                }
            }
        }
    }

    private static Map<String, Object> channelFrame(String type) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("v", Long.valueOf(1));
        frame.put("type", type);
        if ("lobbies.read".equals(type) || "lobbies.result".equals(type)
                || "connection.approve".equals(type) || "connection.result".equals(type)
                || "game.status".equals(type) || "game.status.result".equals(type)) {
            frame.put("request_id", opaqueID());
        }
        if ("game.status".equals(type)) {
            frame.put("state", "disconnected");
        }
        if ("lobbies.result".equals(type)) {
            frame.put("data", new LinkedHashMap<String, Object>());
        }
        return frame;
    }

    private static String opaqueID() {
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    }

    private static boolean rejectsFrame(byte[] bytes) {
        try {
            LaunchChannel.readFrame(new ByteArrayInputStream(bytes));
            return false;
        } catch (IOException expected) {
            return true;
        }
    }

    private static byte[] frameBytes(String json) {
        byte[] payload = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write((payload.length >>> 24) & 0xff);
        frame.write((payload.length >>> 16) & 0xff);
        frame.write((payload.length >>> 8) & 0xff);
        frame.write(payload.length & 0xff);
        frame.write(payload, 0, payload.length);
        return frame.toByteArray();
    }

    private static String repeat(char value, int count) {
        StringBuilder result = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            result.append(value);
        }
        return result.toString();
    }

    private static boolean rejectsJson(String text) {
        try {
            Json.parse(text);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    private static boolean rejectsStringify(Object value) {
        try {
            Json.stringify(value);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    private static void profileNames() {
        for (String name : new String[]{"玩家", "A-B", "A.B", "星🐬", "🐬", "A_1", "12345678901234567890"}) {
            check(ProfileNames.eligible(name), "profile name should be eligible: " + name);
        }
        for (String name : new String[]{"A", "123456789012345678901", "1234567890123456789🐬",
                "A B", ".Pilot", "-Pilot", "_Pilot", " Pilot", "Pilot ", "\u3000Pilot",
                "Pi\tlot", "Pi\nlot", "\ud800"}) {
            check(!ProfileNames.eligible(name), "profile name should be rejected: " + name);
        }
        check("space".equals(ProfileNames.issue("A B")), "space classification");
        check("edge_whitespace".equals(ProfileNames.issue("\u3000Pilot")), "unicode edge whitespace");
        check("leading_punctuation".equals(ProfileNames.issue(".Pilot")), "leading punctuation");
        check("too_long".equals(ProfileNames.issue("1234567890123456789🐬")), "UTF-16 length boundary");
    }

    private static void preferencesIsolation() {
        java.nio.file.Path installation = null;
        try {
            installation = java.nio.file.Files.createTempDirectory("rw-preferences-self-test");
            java.nio.file.Path original = installation.resolve("preferences.ini");
            byte[] source = ("[settings]\nlastNetworkPlayerName:Original\nnetworkClientId:11111111-1111-1111-1111-111111111111\n"
                    + "networkServerId:server-1\nvolume:7\n[keys]\nkeyBind:W\n").getBytes(
                    java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.write(original, source);
            String profileId = "0123456789abcdef0123456789abcdef";
            RwPreferences preferences = RwPreferences.prepareAt(installation, "gyllir.test", profileId, "星🐬");
            java.nio.file.Path isolated = installation.resolve(".armorial-rw/profiles/gyllir.test/" + profileId
                    + "/preferences.ini");
            check(java.nio.file.Files.exists(isolated), "isolated preferences created");
            byte[] originalAfter = java.nio.file.Files.readAllBytes(original);
            check(java.util.Arrays.equals(source, originalAfter), "Original preferences stay byte-identical");
            RwPreferences.Document document = RwPreferences.parse(java.nio.file.Files.readAllBytes(isolated));
            check("星🐬".equals(document.playerName), "canonical player name written");
            check("01234567-89ab-cdef-0123-456789abcdef".equals(document.clientId), "profile UUID written");
            String rendered = new String(java.nio.file.Files.readAllBytes(isolated),
                    java.nio.charset.StandardCharsets.UTF_8);
            check(rendered.contains("networkServerId:server-1") && rendered.contains("volume:7")
                    && rendered.contains("keyBind:W"), "unrelated preferences preserved");
            try {
                RwPreferences.prepareAt(installation, "gyllir.test", profileId, "星🐬");
                check(false, "concurrent use of one online profile must be refused");
            } catch (IOException expected) {
                check(true, "concurrent use of one online profile must be refused");
            }
            RwPreferences.release();
            byte[] beforeRepeat = java.nio.file.Files.readAllBytes(isolated);
            RwPreferences prepared = RwPreferences.prepareAt(installation, "gyllir.test", profileId, "星🐬");
            check(prepared != null && java.util.Arrays.equals(beforeRepeat,
                    java.nio.file.Files.readAllBytes(isolated)), "equal identity avoids rewriting the file");
            RwPreferences.release();
            RwPreferences.prepareAt(installation, "gyllir.test", profileId, "玩家");
            RwPreferences.release();
            check(java.nio.file.Files.exists(installation.resolve(
                    ".armorial-rw/profiles/gyllir.test/" + profileId + "/preferences.previous.ini")),
                    "replacement keeps a recoverable last good file");

            String otherProfile = "fedcba9876543210fedcba9876543210";
            byte[] plain = "[settings]\nautosaving:false\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.write(original, plain);
            RwPreferences.prepareAt(installation, "gyllir.test", otherProfile, "Player");
            RwPreferences.release();
            RwPreferences.Document inserted = RwPreferences.parse(java.nio.file.Files.readAllBytes(
                    installation.resolve(".armorial-rw/profiles/gyllir.test/" + otherProfile + "/preferences.ini")));
            check("Player".equals(inserted.playerName)
                    && "fedcba98-7654-3210-fedc-ba9876543210".equals(inserted.clientId),
                    "missing identity values are inserted");
            check(java.util.Arrays.equals(plain, java.nio.file.Files.readAllBytes(original)),
                    "insertion leaves Original untouched");

            String duplicateProfile = "00112233445566778899aabbccddeeff";
            java.nio.file.Files.write(original, ("[settings]\nlastNetworkPlayerName:A\nlastNetworkPlayerName:B\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try {
                RwPreferences.prepareAt(installation, "gyllir.test", duplicateProfile, "Player");
                check(false, "duplicate identity entries must be rejected");
            } catch (IOException expected) {
                check(true, "duplicate identity entries must be rejected");
            } finally {
                RwPreferences.release();
            }
        } catch (IOException e) {
            check(false, "preferences isolation self-test: " + e);
        } finally {
            RwPreferences.release();
            if (installation != null) {
                deleteTree(installation);
            }
        }
    }

    private static void deleteTree(java.nio.file.Path root) {
        try (java.util.stream.Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    java.nio.file.Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Test cleanup only.
                }
            });
        } catch (IOException ignored) {
            // Test cleanup only.
        }
    }

    private static void manifestParse() {
        String body = "{\"mods\":[{\"name\":\"Stone Heads 1.2\",\"file\":\"2296940532.zip\","
                + "\"sha256\":\"8558EE12EA25D201BBFE9F12CB7D90E346FD6B5E57DC8E5861D9508A89C3CCED\","
                + "\"size\":3135490}],\"sig\":null,\"sigAlg\":null}";
        Manifest m = Manifest.parse(body);
        check(m.mods.size() == 1, "manifest entry count");
        Manifest.Entry e = m.mods.get(0);
        check("Stone Heads 1.2".equals(e.name), "manifest name");
        check("2296940532.zip".equals(e.file), "manifest file");
        // 哈希一律小写化 (信任模型: 内容哈希是唯一判据)
        check("8558ee12ea25d201bbfe9f12cb7d90e346fd6b5e57dc8e5861d9508a89c3cced".equals(e.sha256),
                "manifest sha256 lowercased");
        check(e.size == 3135490L, "manifest size");
        check(m.sig == null && m.sigAlg == null, "manifest sig reserved-null");
        check(m.byFile("2296940532.zip") == e && m.byFile("nope.zip") == null, "manifest byFile");
    }

    private static void failureClassification() {
        // 每类失败: 文案必须给出结论与下一步; 关键短语逐一锁定
        assertFriendly("cannot fetch mod manifest: HTTP 404 from http://x/v1/rooms/E2E1/mods",
                "Couldn't fetch the mod list", "try /inj join again");
        assertFriendly("hash mismatch for a.zip: got 1, want 2",
                "Security check failed", "tell the server operator");
        assertFriendly("size mismatch for a.zip: got 1, want 2",
                "arrived incomplete", "try /inj join again");
        assertFriendly("mods directory is not writable: /x/mods/units",
                "Can't write to the mod folder", "try /inj join again");
        assertFriendly("manifest entry a.zip exceeds the size limit",
                "too large to install", "Tell the server operator");
        // zip 损坏按异常类型判定: 用真实 ZipException (extractZip 的原样传播形态)
        assertFriendlyT(new java.util.zip.ZipException("error in opening zip file"),
                "corrupt and was NOT installed", "tell the server operator");
        assertFriendly("zip archive contains no entries: a.zip",
                "corrupt and was NOT installed", "tell the server operator");
        assertFriendly("unsafe path in zip: ../evil",
                "corrupt and was NOT installed", "tell the server operator");
        // 下载失败报错自带 .zip 文件名, 绝不可误归"zip 损坏" (分类顺序回归)
        assertFriendly("HTTP 404 from http://x/v1/rooms/E2E1/mods/a.zip",
                "Downloading a mod file failed", "try /inj join again");
        assertFriendly("not connected to a lobby; connect to the lobby first",
                "Connect to the lobby first", "/inj join");
        assertFriendly("unit reload failed: boom (mod set restored; if the game misbehaves, restart it)",
                "previous mod set was restored", "restart it");
        assertFriendly("cannot reconnect to the previous server; mods are applied - reconnect manually",
                "reconnecting to the lobby failed", "reconnect manually");
        assertFriendly("game engine is not ready",
                "not ready yet", "try /inj join again");
        // 兜底
        assertFriendly("something nobody anticipated",
                "failed unexpectedly", "check the game log");
        // 空消息不崩
        assertFriendly(null, "failed unexpectedly", "check the game log");
    }

    private static void assertFriendly(String cause, String... mustContain) {
        assertFriendlyT(cause == null ? new IllegalStateException()
                : new IllegalStateException(cause), mustContain);
    }

    private static void assertFriendlyT(Throwable t, String... mustContain) {
        String msg = Assembler.friendlyFailure(t);
        for (String want : mustContain) {
            check(msg != null && msg.contains(want),
                    "friendlyFailure(\"" + t + "\") should contain \"" + want + "\", got: " + msg);
        }
    }

    private SelfTest() {
    }
}
