package com.corematch.rwmodinjector;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.net.ssl.SSLSocketFactory;

/** Wires the native hooks to one authenticated desktop launch. */
final class ArenaRuntime implements NativeLobbyJoin.Connector {
    private final ArenaGameConnection game;
    private LaunchChannelClient desktop;
    private ArenaGameConnection.Admitted current;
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
    }

    @Override
    public synchronized Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row row) throws IOException {
        if (current != null) {
            if (!current.socket.isClosed()) {
                throw new IOException("Leave the current Arena session before joining again");
            }
            status(current.attemptId, "disconnected");
            current = null;
        }
        return admit(() -> game.connect(snapshot, row));
    }

    @Override
    public synchronized Socket transfer(Socket source, String host, int port) throws IOException {
        ArenaGameConnection.Admitted previous = current;
        if (previous == null || previous.socket != source) {
            throw new IOException("Arena transfer has no current admission");
        }
        return admit(() -> game.transfer(previous, host, port));
    }

    private Socket admit(Dial dial) throws IOException {
        ArenaGameConnection.Admitted next = null;
        try {
            next = dial.connect();
            status(next.attemptId, "connected");
            current = next;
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
