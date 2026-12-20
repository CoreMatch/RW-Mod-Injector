package com.corematch.rwmodinjector;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Negotiates Arena admission before returning a TLS socket for stock RW frames. */
final class ArenaGameConnection {
    private static final Duration CHALLENGE_BUDGET = Duration.ofSeconds(30);
    private static final ScheduledThreadPoolExecutor TIMEOUTS = timeouts();
    private final SSLSocketFactory factory;
    private final Approval approval;
    private final long wireVersion;

    interface Approval {
        void approve(Map<String, Object> request) throws IOException;
    }

    ArenaGameConnection(LaunchChannelClient desktop) {
        this((SSLSocketFactory) SSLSocketFactory.getDefault(), request -> {
            if (desktop.request(request).containsKey("error")) {
                throw new IOException("Arena rejected the game connection");
            }
        });
    }

    ArenaGameConnection(SSLSocketFactory factory, Approval approval) {
        this(factory, approval, 1);
    }

    ArenaGameConnection(SSLSocketFactory factory, Approval approval, long wireVersion) {
        this.wireVersion = wireVersion;
        this.factory = factory;
        this.approval = approval;
    }

    Admitted connect(LobbySnapshot snapshot, LobbySnapshot.Row row) throws IOException {
        if (snapshot == null || !snapshot.rows.contains(row) || !snapshot.expiresAt.isAfter(Instant.now())) {
            throw new IOException("Arena lobby selection is no longer current");
        }
        return negotiate(new InetSocketAddress(row.host, row.port), row.id, row.host, row.port, null);
    }

    Admitted connectLobby(String lobbyId, String host, int port) throws IOException {
        return negotiate(new InetSocketAddress(host, port), lobbyId, host, port, null);
    }

    /** The native adapter must only call this for a reconnect from the current admitted socket. */
    Admitted transfer(Admitted current, String host, int port) throws IOException {
        if (current == null || !current.host.equals(host) || !current.transferPorts.contains(port)
                || !current.transferred.compareAndSet(false, true)) {
            throw new IOException("Arena rejected the transfer target");
        }
        return negotiate(new InetSocketAddress(host, port), current.lobbyId, host, port, current.attemptId);
    }

    Admitted reconnect(Admitted current) throws IOException {
        if (current == null || !current.socket.isClosed() || !current.transferred.compareAndSet(false, true)) {
            throw new IOException("Gyllir reconnect is no longer current");
        }
        return negotiate(new InetSocketAddress(current.host, current.port),
                current.lobbyId, current.host, current.port, current.attemptId);
    }

    // Separate the dial address from the verified hostname for loopback certificate tests.
    Admitted negotiate(InetSocketAddress address, String lobbyId, String host, int port, String previous)
            throws IOException {
        LaunchChannel.requireLobbyID(lobbyId);
        LaunchChannel.requireHost(host);
        LaunchChannel.requirePort((long) port);
        Socket tcp = new Socket(Proxy.NO_PROXY);
        SSLSocket tls = null;
        boolean admitted = false;
        try {
            Map<String, Object> hello = selection("hello", lobbyId, host, port, previous);
            ScheduledFuture<?> initial = closeAfter(tcp, Duration.ofSeconds(5));
            try {
                tcp.connect(address, 5000);
                tls = (SSLSocket) factory.createSocket(tcp, host, port, true);
                String[] protocols = Arrays.stream(tls.getSupportedProtocols())
                        .filter(name -> "TLSv1.2".equals(name) || "TLSv1.3".equals(name))
                        .toArray(String[]::new);
                if (protocols.length == 0) {
                    throw new IOException("TLS 1.2 or newer is required");
                }
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setProtocols(protocols);
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                parameters.setServerNames(Collections.singletonList(new SNIHostName(host)));
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                LaunchChannel.writeGameFrame(tls.getOutputStream(), hello, wireVersion);
            } finally {
                stopDeadline(initial);
            }

            Map<String, Object> challenge;
            ScheduledFuture<?> waiting = closeAfter(tcp, CHALLENGE_BUDGET);
            try {
                challenge = expect(tls, "challenge");
            } finally {
                stopDeadline(waiting);
            }
            Duration remaining = challengeTime((String) challenge.get("expires_at"));
            ScheduledFuture<?> consume = closeAfter(tcp, remaining);
            try {
                String attempt = (String) challenge.get("attempt_id");
                Map<String, Object> request = selection("connection.approve", lobbyId, host, port, previous);
                request.put("attempt_id", attempt);
                request.put("challenge", challenge.get("challenge"));
                approval.approve(request);
                Map<String, Object> ready = expect(tls, "ready");
                if (!attempt.equals(ready.get("attempt_id"))) {
                    throw new IOException("Arena game admission did not match its challenge");
                }
                Set<Integer> ports = new HashSet<Integer>();
                for (Object value : Json.asArray(ready.get("transfer_ports"))) {
                    ports.add(((Long) value).intValue());
                }
                stopDeadline(consume);
                admitted = true;
                return new Admitted(tls, lobbyId, host, port, attempt, ports);
            } finally {
                consume.cancel(false);
            }
        } finally {
            if (!admitted) {
                closeQuietly(tcp);
                if (tls != null) {
                    closeQuietly(tls);
                }
            }
        }
    }

    private Map<String, Object> expect(SSLSocket socket, String type) throws IOException {
        Map<String, Object> message = LaunchChannel.readGameFrame(socket.getInputStream(), wireVersion);
        if (!type.equals(message.get("type"))) {
            throw new IOException("Arena game admission failed");
        }
        return message;
    }

    private static Duration challengeTime(String timestamp) throws IOException {
        try {
            Duration remaining = Duration.between(Instant.now(), Instant.parse(timestamp));
            if (!timestamp.endsWith("Z") || remaining.isNegative() || remaining.isZero()
                    || remaining.compareTo(CHALLENGE_BUDGET) > 0) {
                throw new IOException("invalid Arena game challenge deadline");
            }
            return remaining;
        } catch (DateTimeParseException e) {
            throw new IOException("invalid Arena game challenge deadline");
        }
    }

    private Map<String, Object> selection(String type, String lobbyId, String host, int port, String previous) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("v", wireVersion);
        result.put("type", type);
        result.put("lobby_id", lobbyId);
        result.put("host", host);
        result.put("port", (long) port);
        if (previous != null) {
            result.put("previous_attempt_id", previous);
        }
        return result;
    }

    private static ScheduledThreadPoolExecutor timeouts() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "arena-game-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static ScheduledFuture<?> closeAfter(Socket tcp, Duration timeout) {
        return TIMEOUTS.schedule(() -> closeQuietly(tcp), timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    private static void stopDeadline(ScheduledFuture<?> deadline) throws SocketTimeoutException {
        if (!deadline.cancel(false)) {
            throw new SocketTimeoutException("Arena game deadline exceeded");
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Do not mask the admission error.
        }
    }

    static final class Admitted {
        final SSLSocket socket;
        private final String lobbyId;
        private final String host;
        private final int port;
        final String attemptId;
        final Set<Integer> transferPorts;
        private final AtomicBoolean transferred = new AtomicBoolean();

        private Admitted(SSLSocket socket, String lobbyId, String host, int port, String attemptId, Set<Integer> ports) {
            this.socket = socket;
            this.lobbyId = lobbyId;
            this.host = host;
            this.port = port;
            this.attemptId = attemptId;
            this.transferPorts = Collections.unmodifiableSet(ports);
        }
    }
}
