package com.corematch.rwmodinjector;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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
    private final AtomicReference<Pending> pending = new AtomicReference<Pending>();
    private volatile Consumer<Map<String, Object>> retry;

    private LaunchChannelClient(Socket socket) {
        this.socket = socket;
        Thread reader = new Thread(this::readMessages, "Arena launch channel");
        reader.setDaemon(true);
        reader.start();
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

            Map<String, Object> response = readBefore(socket, socket.getInputStream(), deadline);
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
        Pending waiting = new Pending(responseType, requestId);
        pending.set(waiting);
        try {
            LaunchChannel.writeFrame(socket.getOutputStream(), request);
            return waiting.response.get(remainingMillis(deadline), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable failure = e.getCause();
            throw failure instanceof IOException ? (IOException) failure : new IOException("launch channel closed", failure);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            IOException interrupted = new IOException("launch channel request interrupted", e);
            closeAfterFailure(socket, interrupted);
            throw interrupted;
        } catch (TimeoutException e) {
            IOException timeout = new SocketTimeoutException("launch channel deadline exceeded");
            closeAfterFailure(socket, timeout);
            throw timeout;
        } catch (IOException e) {
            closeAfterFailure(socket, e);
            throw e;
        } finally {
            pending.compareAndSet(waiting, null);
        }
    }

    // The receiver must enqueue work; it must not issue a request on this reader thread.
    void onRetry(Consumer<Map<String, Object>> receiver) {
        retry = receiver;
    }

    private void readMessages() {
        try {
            PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
            for (;;) {
                socket.setSoTimeout(0);
                int first = input.read();
                if (first < 0) {
                    throw new EOFException("launch channel closed");
                }
                input.unread(first);
                Map<String, Object> response = readBefore(socket, input, System.nanoTime() + BUDGET_NANOS);
                if ("connection.retry".equals(response.get("type"))) {
                    Consumer<Map<String, Object>> receiver = retry;
                    if (receiver == null) {
                        throw new IOException("unexpected launch retry");
                    }
                    receiver.accept(response);
                    continue;
                }
                Pending waiting = pending.get();
                if (waiting == null || !waiting.type.equals(response.get("type"))
                        || !waiting.id.equals(response.get("request_id"))
                        || !waiting.response.complete(response)) {
                    throw new IOException("unexpected launch channel response");
                }
            }
        } catch (IOException | RuntimeException e) {
            IOException failure = e instanceof IOException ? (IOException) e : new IOException("launch channel failed", e);
            closeAfterFailure(socket, failure);
            Pending waiting = pending.get();
            if (waiting != null) {
                waiting.response.completeExceptionally(failure);
            }
        }
    }

    private static final class Pending {
        final String type;
        final String id;
        final CompletableFuture<Map<String, Object>> response = new CompletableFuture<>();

        Pending(String type, String id) {
            this.type = type;
            this.id = id;
        }
    }

    private static Map<String, Object> readBefore(Socket socket, InputStream input, long deadline) throws IOException {
        // A fresh socket timeout per read alone would let partial frames extend the deadline.
        return LaunchChannel.readFrame(new FilterInputStream(input) {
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
