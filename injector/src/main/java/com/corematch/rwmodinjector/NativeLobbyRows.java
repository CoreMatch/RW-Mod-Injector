package com.corematch.rwmodinjector;

import com.corrodinggames.rts.gameFramework.l;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Bridges validated Arena rows to the pinned Linux client's stock discovery model. */
final class NativeLobbyRows {
    private static final String NETWORK = "com.corrodinggames.rts.gameFramework.j.";
    static final String RETRY_HINT = "Arena lobbies unavailable. Refresh to try again.";

    private final Field network;
    private final Field queue;
    private final Field error;
    private final Field discoveryLock;
    private final Constructor<?> rowConstructor;
    private final Field[] text;
    private final Field[] integers;
    private final Field open;
    private final Field lan;
    private List<Object> managed = Collections.emptyList();
    private volatile LobbySnapshot published;

    NativeLobbyRows(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> state = Class.forName(NETWORK + "ad", false, loader);
        Class<?> row = Class.forName(NETWORK + "g", false, loader);
        Class<?> discovery = Class.forName(NETWORK + "n", false, loader);
        network = field(l.class, "bX", state);
        queue = field(state, "bi", ConcurrentLinkedQueue.class);
        error = field(state, "bh", String.class);
        discoveryLock = field(discovery, "f", Object.class);
        rowConstructor = row.getConstructor();
        text = fields(row, String.class, "b", "c", "d", "j", "k", "n", "q", "r", "s", "t", "u");
        integers = fields(row, int.class, "g", "l", "v", "w");
        open = field(row, "h", boolean.class);
        lan = field(row, "a", boolean.class);
    }

    boolean hasLanRows() throws ReflectiveOperationException {
        synchronized (discoveryLock.get(null)) {
            for (Object row : (ConcurrentLinkedQueue<?>) queue.get(network.get(l.B()))) {
                if (lan.getBoolean(row)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Invoke on the UI thread. A null or expired snapshot clears only Arena's rows. */
    boolean publish(LobbySnapshot snapshot) throws ReflectiveOperationException {
        Object state = network.get(l.B());
        @SuppressWarnings("unchecked")
        ConcurrentLinkedQueue<Object> rows = (ConcurrentLinkedQueue<Object>) queue.get(state);
        List<Object> replacement = new ArrayList<Object>();
        Set<String> ids = new HashSet<String>();
        if (snapshot != null) {
            for (LobbySnapshot.Row lobby : snapshot.rows) {
                replacement.add(nativeRow(lobby));
                ids.add(lobby.nativeId());
            }
        }

        // Root's sorted list copies this queue under the same lock.
        synchronized (discoveryLock.get(null)) {
            boolean valid = snapshot != null && snapshot.expiresAt.isAfter(Instant.now());
            rows.removeAll(managed);
            for (Object existing : rows) {
                if (ids.contains(text[0].get(existing))) {
                    valid = false;
                    break;
                }
            }
            managed = valid ? replacement : Collections.emptyList();
            rows.addAll(managed);
            published = valid ? snapshot : null;
            error.set(state, valid ? null : RETRY_HINT);
            return valid;
        }
    }

    Selection select(Object nativeRow) {
        int index = managed.indexOf(nativeRow);
        LobbySnapshot snapshot = published;
        return index < 0 || snapshot == null ? null : new Selection(this, snapshot, snapshot.rows.get(index));
    }

    static final class Selection {
        private final NativeLobbyRows source;
        final LobbySnapshot snapshot;
        final LobbySnapshot.Row row;

        Selection(NativeLobbyRows source, LobbySnapshot snapshot, LobbySnapshot.Row row) {
            this.source = source;
            this.snapshot = snapshot;
            this.row = row;
        }

        boolean isCurrent(boolean revalidatesExpiredSelection) {
            return source.published == snapshot
                    && (revalidatesExpiredSelection || snapshot.expiresAt.isAfter(Instant.now()));
        }
    }

    private Object nativeRow(LobbySnapshot.Row lobby) throws ReflectiveOperationException {
        Object row = rowConstructor.newInstance();
        // Match the stock parser's lobby profile; default flags disable LAN and URL/code actions.
        String[] strings = {lobby.nativeId(), lobby.host, "", "176", "1.15", lobby.label,
                lobby.enhancedOption ? "Lobby (Enhanced)" : "Lobby", "skirmish", "chat", Integer.toString(lobby.players), Integer.toString(lobby.capacity)};
        int[] numbers = {lobby.port, 176, lobby.players, lobby.capacity};
        for (int i = 0; i < text.length; i++) {
            text[i].set(row, strings[i]);
        }
        for (int i = 0; i < integers.length; i++) {
            integers[i].setInt(row, numbers[i]);
        }
        open.setBoolean(row, true);
        return row;
    }

    private static Field[] fields(Class<?> owner, Class<?> type, String... names) throws NoSuchFieldException {
        Field[] result = new Field[names.length];
        for (int i = 0; i < names.length; i++) {
            result[i] = field(owner, names[i], type);
        }
        return result;
    }

    private static Field field(Class<?> owner, String name, Class<?> type) throws NoSuchFieldException {
        Field result = owner.getField(name);
        if (result.getType() != type) {
            throw new NoSuchFieldException(owner.getName() + "." + name);
        }
        return result;
    }
}
