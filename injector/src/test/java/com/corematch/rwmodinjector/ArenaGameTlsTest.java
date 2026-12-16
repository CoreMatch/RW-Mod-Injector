package com.corematch.rwmodinjector;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.KeyStore;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

public final class ArenaGameTlsTest {
    private static final String HOST = "arena.example.invalid";
    private static final String ATTEMPT = id(1);
    private static final String CHALLENGE = id(2);
    private static final int RAW_GAME_FRAME = 0x01020304;

    public static void main(String[] args) throws Exception {
        KeyStore keys = KeyStore.getInstance("JKS");
        char[] password = "test-only".toCharArray();
        try (FileInputStream input = new FileInputStream(args[0])) {
            keys.load(input, password);
        }
        KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(keys, password);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManager.getKeyManagers(), null, null);
        KeyStore trusted = KeyStore.getInstance("JKS");
        trusted.load(null, null);
        trusted.setCertificateEntry("fixture", keys.getCertificate("fixture"));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext client = SSLContext.getInstance("TLS");
        client.init(null, trust.getTrustManagers(), null);

        run(serverContext, client.getSocketFactory(), HOST, "accept", 1);
        run(serverContext, client.getSocketFactory(), HOST, "transfer", 1);
        run(serverContext, client.getSocketFactory(), HOST, "premature", 0);
        run(serverContext, client.getSocketFactory(), HOST, "expired", 0);
        run(serverContext, client.getSocketFactory(), HOST, "mismatch", 1);
        run(serverContext, client.getSocketFactory(), HOST, "refuse", 1);
        run(serverContext, client.getSocketFactory(), "wrong.example.invalid", "tls-reject", 0);
        run(serverContext, (SSLSocketFactory) SSLSocketFactory.getDefault(), HOST, "tls-reject", 0);
        System.out.println("PASS: TLS identity, challenge order, approval, transfer hello, and stock frame handoff");
    }

    private static void run(SSLContext serverContext, SSLSocketFactory client, String host,
                            String mode, int expectedApprovals) throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (SSLServerSocket server = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0, 1, loopback)) {
            server.setEnabledProtocols(new String[] {"TLSv1.2"});
            server.setSoTimeout(5000);
            String previous = "transfer".equals(mode) ? id(3) : null;
            FutureTask<Void> fixture = new FutureTask<Void>(() -> {
                try (SSLSocket peer = (SSLSocket) server.accept()) {
                    peer.setSoTimeout(5000);
                    if ("tls-reject".equals(mode)) {
                        try {
                            peer.startHandshake();
                            throw new AssertionError("unverified handshake succeeded");
                        } catch (IOException expected) {
                            // JSSE can see the alert or a closed TCP socket on the server.
                            return null;
                        }
                    }
                    Map<String, Object> hello = LaunchChannel.readGameFrame(peer.getInputStream());
                    check("hello".equals(hello.get("type")) && HOST.equals(hello.get("host"))
                            && "mca-a".equals(hello.get("lobby_id"))
                            && Long.valueOf(server.getLocalPort()).equals(hello.get("port"))
                            && java.util.Objects.equals(hello.get("previous_attempt_id"), previous),
                            "wrong game hello");
                    Map<String, Object> ready = message("ready");
                    ready.put("attempt_id", "mismatch".equals(mode) ? id(4) : ATTEMPT);
                    ready.put("transfer_ports", Arrays.asList(5124L, 5125L));
                    if (!"premature".equals(mode)) {
                        Map<String, Object> challenge = message("challenge");
                        challenge.put("attempt_id", ATTEMPT);
                        challenge.put("challenge", CHALLENGE);
                        challenge.put("expires_at", Instant.now().plusSeconds("expired".equals(mode) ? -1 : 20)
                                .toString());
                        LaunchChannel.writeGameFrame(peer.getOutputStream(), challenge);
                    }
                    if ("expired".equals(mode) || "refuse".equals(mode)) {
                        check(peer.getInputStream().read() == -1, "failure did not close the connection");
                        return null;
                    }
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    LaunchChannel.writeGameFrame(bytes, ready);
                    if ("accept".equals(mode) || "transfer".equals(mode)) {
                        new java.io.DataOutputStream(bytes).writeInt(RAW_GAME_FRAME);
                    }
                    peer.getOutputStream().write(bytes.toByteArray());
                    peer.getOutputStream().flush();
                }
                return null;
            });
            Thread thread = new Thread(fixture, "arena-tls-test-peer");
            thread.setDaemon(true);
            thread.start();

            AtomicInteger approved = new AtomicInteger();
            ArenaGameConnection adapter = new ArenaGameConnection(client, request -> {
                approved.incrementAndGet();
                check("connection.approve".equals(request.get("type")) && ATTEMPT.equals(request.get("attempt_id"))
                        && CHALLENGE.equals(request.get("challenge")) && HOST.equals(request.get("host"))
                        && java.util.Objects.equals(request.get("previous_attempt_id"), previous),
                        "approval lost challenge or selection context");
                if ("refuse".equals(mode)) {
                    throw new IOException("fixture refused");
                }
            });
            boolean accepted = "accept".equals(mode) || "transfer".equals(mode);
            try {
                ArenaGameConnection.Admitted result = adapter.negotiate(
                        new InetSocketAddress(loopback, server.getLocalPort()), "mca-a", host,
                        server.getLocalPort(), previous);
                try (SSLSocket socket = result.socket) {
                    check(accepted, "unexpected game admission");
                    socket.setSoTimeout(3000);
                    check(new DataInputStream(socket.getInputStream()).readInt() == RAW_GAME_FRAME,
                            "the ready frame consumed stock bytes");
                    check(result.transferPorts.contains(5124) && ATTEMPT.equals(result.attemptId),
                            "admission did not retain transfer metadata");
                    try {
                        adapter.transfer(result, "wrong.example.invalid", 5124);
                        throw new AssertionError("transfer accepted a different host");
                    } catch (IOException expected) {
                        check("Arena rejected the transfer target".equals(expected.getMessage()),
                                "invalid transfer reached the network");
                    }
                }
            } catch (IOException e) {
                if (accepted || ("tls-reject".equals(mode) && !(e instanceof SSLException))) {
                    throw e;
                }
            }
            fixture.get(5, TimeUnit.SECONDS);
            check(approved.get() == expectedApprovals, "wrong approval count for " + mode);
        }
    }

    private static Map<String, Object> message(String type) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("v", 1L);
        frame.put("type", type);
        return frame;
    }

    private static String id(int initialByte) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) initialByte;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
