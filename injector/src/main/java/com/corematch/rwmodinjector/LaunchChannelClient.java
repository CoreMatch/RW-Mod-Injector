package com.corematch.rwmodinjector;

import java.io.FilterInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Authenticated connection from one enhanced game process to its Arena launch.
 */
public final class LaunchChannelClient implements AutoCloseable {

    private static final long BUDGET_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final SecureRandom RANDOM = new SecureRandom();

    public interface HookReadiness {
        void verify() throws IOException;
    }

    private final Socket socket;

    private LaunchChannelClient(Socket socket) {
        this.socket = socket;
    }

    public static LaunchChannelClient connect(
            LaunchChannel.Bootstrap bootstrap,
            HookReadiness hooks) throws IOException {
        if (bootstrap == null || hooks == null) {
            throw new IOException("launch channel prerequisites are missing");
        }
        long deadline = System.nanoTime() + BUDGET_NANOS;
        hooks.verify();
        Socket socket = new Socket(Proxy.NO_PROXY);
        try {
            InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            socket.connect(new InetSocketAddress(loopback, bootstrap.port), remainingMillis(deadline));

            Map<String, Object> authenticate = new LinkedHashMap<String, Object>();
            authenticate.put("v", Long.valueOf(1));
            authenticate.put("type", "launch.authenticate");
            authenticate.put("launch_id", bootstrap.launchId);
            authenticate.put("secret", bootstrap.secret);
            LaunchChannel.writeFrame(socket.getOutputStream(), authenticate);

            Map<String, Object> response = readBefore(socket, deadline);
            if (!"launch.ready".equals(response.get("type"))) {
                throw new IOException("desktop rejected launch channel authentication");
            }
            return new LaunchChannelClient(socket);
        } catch (IOException e) {
            closeAfterFailure(socket, e);
            throw e;
        }
    }

    public synchronized Map<String, Object> request(Map<String, Object> message) throws IOException {
        long deadline = System.nanoTime() + BUDGET_NANOS;
        String responseType;
        Object type = message.get("type");
        if ("lobbies.read".equals(type)) {
            responseType = "lobbies.result";
        } else if ("connection.approve".equals(type)) {
            responseType = "connection.result";
        } else if ("game.status".equals(type)) {
            responseType = "game.status.result";
        } else {
            throw new IOException("message is not permitted from the game adapter");
        }

        byte[] nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        String requestId = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        Map<String, Object> request = new LinkedHashMap<String, Object>(message);
        request.put("request_id", requestId);
        try {
            LaunchChannel.writeFrame(socket.getOutputStream(), request);
            Map<String, Object> response = readBefore(socket, deadline);
            if (!responseType.equals(response.get("type"))
                    || !requestId.equals(response.get("request_id"))) {
                throw new IOException("unexpected launch channel response");
            }
            return response;
        } catch (IOException e) {
            closeAfterFailure(socket, e);
            throw e;
        }
    }

    private static Map<String, Object> readBefore(Socket socket, long deadline) throws IOException {
        // A fresh socket timeout per read alone would let partial frames extend the deadline.
        return LaunchChannel.readFrame(new FilterInputStream(socket.getInputStream()) {
            @Override
            public int read() throws IOException {
                socket.setSoTimeout(remainingMillis(deadline));
                return super.read();
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                socket.setSoTimeout(remainingMillis(deadline));
                return super.read(bytes, offset, length);
            }
        });
    }

    private static int remainingMillis(long deadline) throws SocketTimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) {
            throw new SocketTimeoutException("launch channel deadline exceeded");
        }
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(nanos));
    }

    private static void closeAfterFailure(Socket socket, IOException failure) {
        try {
            socket.close();
        } catch (IOException suppressed) {
            failure.addSuppressed(suppressed);
        }
    }

    boolean isClosed() {
        return socket.isClosed();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
