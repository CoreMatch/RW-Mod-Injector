package com.corematch.rwmodinjector;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Base64;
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

/** Negotiates v3 exact-destination admission before returning a TLS socket for stock RW frames. */
final class DestinationConnection {
    private static final long WIRE_VERSION = 3;
    private static final Duration CHALLENGE_BUDGET = Duration.ofSeconds(30);
    private static final ScheduledThreadPoolExecutor TIMEOUTS = timeouts();
    private final SSLSocketFactory factory;
    private final Approval approval;

    interface Approval {
        void approve(Map<String, Object> request) throws IOException;
    }

    DestinationConnection(SSLSocketFactory factory, Approval approval) {
        this.factory = factory;
        this.approval = approval;
    }

    Admitted connect(ArmorialClient.SelectionResult selected) throws IOException {
        if (selected == null || !selected.expiresAt.isAfter(Instant.now())) {
            throw new IOException("Gyllir destination selection is no longer current");
        }
        if (selected.mode.equals("normal")) {
            throw new IOException("Normal destinations use native TCP");
        }
        if (selected.transportRevision != 3 || selected.publicEntry.isEmpty()) {
            throw new IOException("Gyllir destination does not support v3 transport");
        }
        return negotiate(new InetSocketAddress(selected.host, selected.port), selected.host, selected.port,
                selected.publicEntry, selected.selection, null, null, selected.destination, selected.generation,
                selected.mode);
    }

    Admitted transfer(Admitted current, String host, int port) throws IOException {
        if (current == null || !current.host.equals(host) || !current.transferPorts.contains(port)
                || !current.transferred.compareAndSet(false, true)) {
            throw new IOException("Gyllir rejected the transfer target");
        }
        String reference = opaque();
        return negotiate(new InetSocketAddress(host, port), host, port, current.publicEntry,
                null, reference, current.attemptId, current.destination, current.generation, current.mode);
    }

    Admitted reconnect(Admitted current) throws IOException {
        if (current == null || !current.socket.isClosed() || !current.transferred.compareAndSet(false, true)) {
            throw new IOException("Gyllir reconnect is no longer current");
        }
        String reference = opaque();
        return negotiate(new InetSocketAddress(current.host, current.port), current.host, current.port,
                current.publicEntry, null, reference, current.attemptId,
                current.destination, current.generation, current.mode);
    }

    private Admitted negotiate(InetSocketAddress address, String host, int port, String publicEntry,
                               String selection, String transferReference, String previousAttempt,
                               String destination, String generation, String mode) throws IOException {
        LaunchChannel.requireHost(host);
        LaunchChannel.requirePort((long) port);
        if (!LaunchChannel.validOpaqueText(publicEntry, 64)) {
            throw new IOException("invalid Gyllir public entry");
        }
        if ((selection == null) == (transferReference == null || previousAttempt == null)
                || (selection != null && (transferReference != null || previousAttempt != null))) {
            throw new IOException("invalid v3 destination authorization");
        }
        Socket tcp = new Socket(Proxy.NO_PROXY);
        SSLSocket tls = null;
        boolean admitted = false;
        try {
            Map<String, Object> hello = hello(host, port, publicEntry, selection, transferReference, previousAttempt);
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
                LaunchChannel.writeGameFrame(tls.getOutputStream(), hello, WIRE_VERSION);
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
                Map<String, Object> request = new LinkedHashMap<String, Object>();
                request.put("attempt_id", attempt);
                request.put("challenge", challenge.get("challenge"));
                request.put("public_entry_id", publicEntry);
                request.put("host", host);
                request.put("port", (long) port);
                if (selection != null) {
                    request.put("selection", selection);
                } else {
                    request.put("transfer_reference", transferReference);
                    request.put("previous_attempt_id", previousAttempt);
                }
                approval.approve(request);
                Map<String, Object> ready = expect(tls, "ready");
                if (!attempt.equals(ready.get("attempt_id"))) {
                    throw new IOException("Gyllir destination admission did not match its challenge");
                }
                Set<Integer> ports = new HashSet<Integer>();
                for (Object value : Json.asArray(ready.get("transfer_ports"))) {
                    ports.add(((Long) value).intValue());
                }
                stopDeadline(consume);
                admitted = true;
                return new Admitted(tls, host, port, publicEntry, destination, generation, mode, attempt, ports);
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

    private static Map<String, Object> hello(String host, int port, String publicEntry, String selection,
                                             String transferReference, String previousAttempt) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("v", WIRE_VERSION);
        result.put("type", "hello");
        result.put("host", host);
        result.put("port", (long) port);
        result.put("public_entry_id", publicEntry);
        if (selection != null) {
            result.put("selection", selection);
        } else {
            result.put("transfer_reference", transferReference);
            result.put("previous_attempt_id", previousAttempt);
        }
        return result;
    }

    private Map<String, Object> expect(SSLSocket socket, String type) throws IOException {
        Map<String, Object> message = LaunchChannel.readGameFrame(socket.getInputStream(), WIRE_VERSION);
        if ("error".equals(message.get("type"))) {
            throw new IOException("Gyllir rejected the destination attempt: " + message.get("code"));
        }
        if (!type.equals(message.get("type"))) {
            throw new IOException("Gyllir destination admission failed");
        }
        return message;
    }

    private static Duration challengeTime(String timestamp) throws IOException {
        try {
            Duration remaining = Duration.between(Instant.now(), Instant.parse(timestamp));
            if (!timestamp.endsWith("Z") || remaining.isNegative() || remaining.isZero()
                    || remaining.compareTo(CHALLENGE_BUDGET) > 0) {
                throw new IOException("invalid Gyllir game challenge deadline");
            }
            return remaining;
        } catch (DateTimeParseException e) {
            throw new IOException("invalid Gyllir game challenge deadline");
        }
    }

    private static String opaque() throws IOException {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static ScheduledThreadPoolExecutor timeouts() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "gyllir-destination-deadlines");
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
            throw new SocketTimeoutException("Gyllir destination deadline exceeded");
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
        final String host;
        final int port;
        final String publicEntry;
        final String destination;
        final String generation;
        final String mode;
        final String attemptId;
        final Set<Integer> transferPorts;
        private final AtomicBoolean transferred = new AtomicBoolean();

        private Admitted(SSLSocket socket, String host, int port, String publicEntry, String destination,
                         String generation, String mode, String attemptId, Set<Integer> ports) {
            this.socket = socket;
            this.host = host;
            this.port = port;
            this.publicEntry = publicEntry;
            this.destination = destination;
            this.generation = generation;
            this.mode = mode;
            this.attemptId = attemptId;
            this.transferPorts = Collections.unmodifiableSet(ports);
        }
    }
}
