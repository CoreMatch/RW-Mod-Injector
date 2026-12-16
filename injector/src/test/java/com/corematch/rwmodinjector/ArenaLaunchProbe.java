package com.corematch.rwmodinjector;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Exercises the shipped premain on the game's JVM and classpath. */
public final class ArenaLaunchProbe {
    private static final String LAUNCH = opaque(1);
    private static final String SECRET = opaque(2);

    private static String opaque(int firstByte) {
        byte[] value = new byte[32];
        value[0] = (byte) firstByte;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    public static void main(String[] args) throws Exception {
        if ("child".equals(args[0])) {
            Files.createFile(Paths.get(args[1]));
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
        System.out.println("PASS: shipped Enhanced premain authenticates before game main and fails closed");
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
