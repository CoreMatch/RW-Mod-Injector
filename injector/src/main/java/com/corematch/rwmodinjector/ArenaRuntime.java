package com.corematch.rwmodinjector;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocketFactory;

/** Wires the native hooks to one authenticated desktop launch. */
final class ArenaRuntime implements NativeLobbyJoin.Connector {
    private final ArenaGameConnection game;
    private LaunchChannelClient desktop;
    private ArenaGameConnection.Admitted current;
    private String currentIdentity;
    private boolean currentInitial;
    private Registration lastRegistration;
    private String approvedAttempt;

    private ArenaRuntime() {
        game = new ArenaGameConnection((SSLSocketFactory) SSLSocketFactory.getDefault(), this::approve);
    }

    static void start(Instrumentation inst) throws IOException {
        LaunchChannel.Bootstrap bootstrap = LaunchChannel.readBootstrap(System.in);
        ArenaRuntime runtime = new ArenaRuntime();
        runtime.desktop = LaunchChannelClient.connect(bootstrap, () -> {
            try {
                NativeLobbyJoin.install(inst, runtime);
                NativeLobbyRefresh.install(inst, () -> LobbySnapshot.request(runtime.desktop));
            } catch (ReflectiveOperationException e) {
                throw new IOException("Arena native hooks are not available", e);
            }
        });
        ScheduledExecutorService observer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Arena game status");
            thread.setDaemon(true);
            return thread;
        });
        observer.scheduleWithFixedDelay(() -> {
            if (runtime.desktop.isClosed()) {
                observer.shutdown();
            } else {
                runtime.observeDisconnect();
            }
        }, 250, 250, TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row row) throws IOException {
        observeDisconnect();
        if (current != null) {
            throw new IOException("Leave the current Arena session before joining again");
        }
        lastRegistration = null;
        return admit(() -> game.connect(snapshot, row));
    }

    @Override
    public synchronized boolean registerIdentity(Socket socket, String identity) {
        if (current == null || current.socket != socket) {
            return false;
        }
        if (currentIdentity == null) {
            currentIdentity = identity;
        }
        return currentIdentity.equals(identity);
    }

    @Override
    public synchronized Socket transfer(Socket source, String host, int port) throws IOException {
        ArenaGameConnection.Admitted previous = current;
        if (previous == null || previous.socket != source) {
            throw new IOException("Arena transfer has no current admission");
        }
        return admit(() -> game.transfer(previous, host, port), previous);
    }

    private Socket admit(Dial dial) throws IOException {
        return admit(dial, null);
    }

    private Socket admit(Dial dial, ArenaGameConnection.Admitted previous) throws IOException {
        ArenaGameConnection.Admitted next = null;
        try {
            next = dial.connect();
            status(next.attemptId, "connected");
            current = next;
            currentIdentity = null;
            currentInitial = previous == null;
            return next.socket;
        } catch (IOException failure) {
            if (next != null) {
                try {
                    next.socket.close();
                } catch (IOException ignored) {
                    // Preserve the admission failure.
                }
            }
            if (approvedAttempt != null) {
                if (previous != null) {
                    current = null;
                }
                try {
                    status(approvedAttempt, "failed");
                } catch (IOException ignored) {
                    // A closed desktop channel already revokes the launch.
                }
            }
            throw failure;
        } finally {
            approvedAttempt = null;
        }
    }

    private synchronized void observeDisconnect() {
        if (current == null || !current.socket.isClosed() || NativeLobbyJoin.transferring(current.socket)) {
            return;
        }
        String ended = current.attemptId;
        lastRegistration = currentInitial && currentIdentity != null
                ? new Registration(ended, currentIdentity) : null;
        currentIdentity = null;
        current = null;
        try {
            status(ended, "disconnected");
        } catch (IOException ignored) {
            // The game remains free to use stock LAN and Direct Join.
        }
    }

    private static final class Registration {
        final String attempt;
        final String identity;

        Registration(String attempt, String identity) {
            this.attempt = attempt;
            this.identity = identity;
        }
    }

    private void approve(Map<String, Object> request) throws IOException {
        exchange(request);
        approvedAttempt = (String) request.get("attempt_id");
    }

    private void status(String attempt, String state) throws IOException {
        Map<String, Object> request = new LinkedHashMap<String, Object>();
        request.put("v", 1L);
        request.put("type", "game.status");
        request.put("attempt_id", attempt);
        request.put("state", state);
        exchange(request);
    }

    private void exchange(Map<String, Object> request) throws IOException {
        if (desktop.request(request).containsKey("error")) {
            throw new IOException("Arena rejected the game request");
        }
    }

    private interface Dial {
        ArenaGameConnection.Admitted connect() throws IOException;
    }
}
