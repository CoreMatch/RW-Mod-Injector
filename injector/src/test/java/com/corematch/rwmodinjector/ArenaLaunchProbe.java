package com.corematch.rwmodinjector;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Exercises the shipped premain on the game's JVM and classpath. */
public final class ArenaLaunchProbe {
    private static final String LAUNCH = opaque(1);
    private static final String SECRET = opaque(2);
    private static final String ATTEMPT = opaque(3);

    private static String opaque(int firstByte) {
        byte[] value = new byte[32];
        value[0] = (byte) firstByte;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    public static void main(String[] args) throws Exception {
        if ("child".equals(args[0])) {
            Files.createFile(Paths.get(args[1]));
            closeFixtureSocket();
            return;
        }
        String marker = args[1];
        run(args[0], marker, false);
        if (Files.exists(Paths.get(marker))) {
            throw new AssertionError("enhanced startup without bootstrap entered game main");
        }
        run(args[0], marker, true);
        if (!Files.exists(Paths.get(marker))) {
            throw new AssertionError("authenticated enhanced startup did not enter game main");
        }
        System.out.println("PASS: shipped Enhanced premain authenticates before game main and reports socket closure");
    }

    private static void run(String agent, String marker, boolean authenticate) throws Exception {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            Process child = new ProcessBuilder(java, "-javaagent:" + agent + "=arena-enhanced",
                    "-cp", System.getProperty("java.class.path"), ArenaLaunchProbe.class.getName(), "child", marker)
                    .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            try {
                if (authenticate) {
                    Map<String, Object> bootstrap = frame("bootstrap");
                    bootstrap.put("port", (long) server.getLocalPort());
                    bootstrap.put("launch_id", LAUNCH);
                    bootstrap.put("secret", SECRET);
                    LaunchChannel.writeFrame(child.getOutputStream(), bootstrap);
                }
                child.getOutputStream().close();
                if (authenticate) {
                    try (Socket peer = server.accept()) {
                        peer.setSoTimeout(5000);
                        Map<String, Object> request = LaunchChannel.readFrame(peer.getInputStream());
                        if (!"launch.authenticate".equals(request.get("type")) || !LAUNCH.equals(request.get("launch_id"))
                                || !SECRET.equals(request.get("secret")) || Files.exists(Paths.get(marker))) {
                            throw new AssertionError("incorrect launch authentication");
                        }
                        LaunchChannel.writeFrame(peer.getOutputStream(), frame("launch.ready"));
                        Map<String, Object> status = LaunchChannel.readFrame(peer.getInputStream());
                        if (!"game.status".equals(status.get("type")) || !"disconnected".equals(status.get("state"))
                                || !ATTEMPT.equals(status.get("attempt_id"))) {
                            throw new AssertionError("native socket closure was not reported");
                        }
                        Map<String, Object> result = frame("game.status.result");
                        result.put("request_id", status.get("request_id"));
                        LaunchChannel.writeFrame(peer.getOutputStream(), result);
                        waitFor(child, 0);
                    }
                } else {
                    waitFor(child, 1);
                }
            } finally {
                child.destroyForcibly();
            }
        }
    }

    private static void closeFixtureSocket() throws Exception {
        Field active = NativeLobbyJoin.class.getDeclaredField("active");
        active.setAccessible(true);
        Field connector = NativeLobbyJoin.class.getDeclaredField("connector");
        connector.setAccessible(true);
        ArenaRuntime runtime = (ArenaRuntime) connector.get(active.get(null));
        Field current = ArenaRuntime.class.getDeclaredField("current");
        current.setAccessible(true);
        Field initial = ArenaRuntime.class.getDeclaredField("currentSelection");
        initial.setAccessible(true);
        Field last = ArenaRuntime.class.getDeclaredField("lastRegistration");
        last.setAccessible(true);
        Constructor<ArenaGameConnection.Admitted> admitted = ArenaGameConnection.Admitted.class.getDeclaredConstructor(
                SSLSocket.class, String.class, String.class, String.class, Set.class);
        admitted.setAccessible(true);
        try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket()) {
            synchronized (runtime) {
                current.set(runtime, admitted.newInstance(socket, "mca-fixture", "arena.example.invalid",
                        ATTEMPT, Collections.singleton(5123)));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", "mca-fixture");
                row.put("label", "Arena Fixture");
                row.put("host", "arena.example.invalid");
                row.put("port", 5123L);
                row.put("players", 0L);
                row.put("capacity", 4L);
                row.put("game_version", 176L);
                Constructor<LobbySnapshot.Row> rowConstructor = LobbySnapshot.Row.class.getDeclaredConstructor(Map.class);
                rowConstructor.setAccessible(true);
                initial.set(runtime, rowConstructor.newInstance(row));
                if (!runtime.registerIdentity(socket, "native-fixture")
                        || runtime.registerIdentity(socket, "changed-fixture")) {
                    throw new AssertionError("registration was not pinned to its socket");
                }
                socket.close();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < deadline) {
                synchronized (runtime) {
                    if (current.get(runtime) == null) {
                        Object registration = last.get(runtime);
                        Field identity = registration.getClass().getDeclaredField("identity");
                        identity.setAccessible(true);
                        if (!"native-fixture".equals(identity.get(registration))) {
                            throw new AssertionError("initial registration identity did not survive its disconnect");
                        }
                        return;
                    }
                }
                Thread.sleep(20);
            }
            throw new AssertionError("closed socket was not released");
        }
    }

    private static void waitFor(Process child, int status) throws InterruptedException {
        if (!child.waitFor(5, TimeUnit.SECONDS) || child.exitValue() != status) {
            throw new AssertionError("unexpected enhanced child exit");
        }
    }

    private static Map<String, Object> frame(String type) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("v", 1L);
        frame.put("type", type);
        return frame;
    }
}
