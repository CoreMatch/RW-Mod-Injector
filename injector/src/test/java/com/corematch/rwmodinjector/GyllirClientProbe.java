package com.corematch.rwmodinjector;

import com.Element;
import com.ElementDocument;
import com.corrodinggames.librocket.scripts.Root;
import com.corrodinggames.librocket.scripts.ScriptEngine;
import com.corrodinggames.rts.gameFramework.SettingsEngine;
import com.corrodinggames.rts.gameFramework.l;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;

/** Drives the real build 176 client through the shipped Gyllir hooks. Test-only. */
public final class GyllirClientProbe {
    private static final StringBuilder log = new StringBuilder();
    private static String resultFile;
    private static int holdSeconds = 12;

    public static void premain(String args, Instrumentation instrumentation) {
        resultFile = System.getProperty("gyllir.probe.result", "/tmp/gyllir-probe.txt");
        holdSeconds = Integer.getInteger("gyllir.probe.hold", 12);
        Thread driver = new Thread(GyllirClientProbe::run, "gyllir-client-probe");
        driver.setDaemon(true);
        driver.start();
    }

    private static void run() {
        try {
            ScriptEngine ui = awaitUi();
            String action = System.getProperty("gyllir.probe.action", "list");
            String value = System.getProperty("gyllir.probe.value", "");
            String label = System.getProperty("gyllir.probe.row", "");

            l game = awaitGame();
            SettingsEngine settings = (SettingsEngine) field(game, "bQ");
            record("settings.name", field(settings, "lastNetworkPlayerName"));
            record("settings.clientId", field(settings, "networkClientId"));
            record("settings.path", settings.getClass().getMethod("getPreferencesPath").invoke(settings));

            onUi(ui, () -> ui.getRoot().open("multiplayerLobby.rml", null));
            // Build 176's page onshow passes three arguments to the zero-argument helper;
            // click Refresh like a player to start the directory request.
            onUi(ui, () -> ui.processScript(
                    ui.getRoot().getElementById("refreshButton").getAttribute("onclick")));
            String rows = waitForRows(ui, label);
            record("directory.rows", rows.replace('\n', ' '));

            if ("list".equals(action)) {
                finish("LIST");
                return;
            }
            if ("row".equals(action)) {
                onUi(ui, () -> {
                    Element list = ui.getRoot().getElementById("serverListData");
                    Element target = null;
                    for (Object item : list.findElementsByClassName("realServerRow")) {
                        Element row = (Element) item;
                        if (row.getInnerRML().contains(label)) {
                            target = row;
                            break;
                        }
                    }
                    check(target != null, "no directory row matched " + label);
                    ui.processScript(target.getAttribute("onclick"));
                });
                ElementDocument dialog = awaitPopup(ui, "joinServerWithId", 8);
                check(dialog != null, "row confirmation did not open");
                String join = dialog.getElementById("button_1").getAttribute("onclick");
                record("join.action", join);
                onUi(ui, () -> ui.processScript(join));
            } else if ("code".equals(action)) {
                onUi(ui, () -> {
                    ui.getRoot().directJoinPopup();
                    ElementDocument popup = ui.getRoot().getAlertOrPopup();
                    check(popup != null, "Direct Join popup did not open");
                    record("direct.popup", popup.getInnerRML().replace('\n', ' '));
                    ui.getRoot().joinServerFromPopup(value);
                });
            } else {
                throw new IllegalArgumentException("unknown action " + action);
            }

            Await outcome = awaitConnection(ui, game);
            record("socket.class", outcome.socketClass);
            record("socket.remote", outcome.remote);
            record("player", outcome.playerName);
            record("players", outcome.players);

            writeLog();
            Thread.sleep(holdSeconds * 1000L);
            // A final snapshot after the hold reports disconnect or roster changes.
            record("final.socketClosed", ((Socket) field(game, "bX").getClass().getField("bv").get(field(game, "bX"))).isClosed());
            finish("CONNECTED");
        } catch (Throwable failure) {
            record("error", failure.toString());
            try {
                recordPopup(awaitUi());
            } catch (Throwable ignored) {
                // Keep the original failure.
            }
            writeLog();
            failure.printStackTrace();
            Runtime.getRuntime().halt(2);
        }
    }

    private static ScriptEngine awaitUi() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        ScriptEngine ui;
        while ((ui = ScriptEngine.getInstance()) == null || ui.getRoot() == null
                || ui.getRoot().getElementById("multiplayerButton") == null) {
            if (System.nanoTime() > deadline) {
                throw new IOException("game menu did not become ready");
            }
            Thread.sleep(100);
        }
        return ui;
    }

    private static l awaitGame() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        l game;
        while ((game = l.B()) == null) {
            if (System.nanoTime() > deadline) {
                throw new IOException("game state unavailable");
            }
            Thread.sleep(100);
        }
        return game;
    }

    private static String waitForRows(ScriptEngine ui, String label) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        AtomicReference<String> rows = new AtomicReference<String>();
        while (System.nanoTime() < deadline) {
            onUi(ui, () -> {
                Element list = ui.getRoot().getElementById("serverListData");
                rows.set(list == null ? "" : list.getInnerRML());
            });
            String value = rows.get();
            if (value != null && value.contains("realServerRow")
                    && (label.isEmpty() || value.contains(label))) {
                return value;
            }
            Thread.sleep(250);
        }
        throw new IOException("directory rows did not render: " + rows.get());
    }

    private static ElementDocument awaitPopup(ScriptEngine ui, String contains, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        AtomicReference<String> html = new AtomicReference<String>();
        while (System.nanoTime() < deadline) {
            ElementDocument popup = ui.getRoot().getAlertOrPopup();
            if (popup != null) {
                html.set(popup.getInnerRML());
                if (html.get().contains(contains)) {
                    return popup;
                }
            }
            Thread.sleep(100);
        }
        return null;
    }

    private static final class Await {
        String socketClass = "";
        String remote = "";
        String playerName = "";
        String players = "";
    }

    private static Await awaitConnection(ScriptEngine ui, l game) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        AtomicReference<String> popupError = new AtomicReference<String>();
        Socket socket = null;
        while (System.nanoTime() < deadline) {
            Object network = field(game, "bX");
            socket = (Socket) network.getClass().getField("bv").get(network);
            if (socket != null && !socket.isClosed()) {
                break;
            }
            ElementDocument popup = ui.getRoot().getAlertOrPopup();
            if (popup != null && popup.getInnerRML().length() > 0) {
                popupError.set(popup.getInnerRML().replace('\n', ' '));
            }
            Thread.sleep(150);
        }
        if (socket == null || socket.isClosed()) {
            throw new IOException("connection did not open; popup=" + popupError.get());
        }
        Await out = new Await();
        out.socketClass = socket.getClass().getName() + (socket instanceof SSLSocket ? " tls" : "");
        out.remote = String.valueOf(socket.getRemoteSocketAddress());
        // Wait for the waiting-room roster (one human at minimum).
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        Object network = field(game, "bX");
        Class<?> playerClass = Class.forName("com.corrodinggames.rts.game.n");
        Method allPlayers = playerClass.getMethod("a", boolean.class);
        Method ping = playerClass.getMethod("z");
        Method hostOnly = playerClass.getMethod("b");
        Field nameField = playerClass.getField("v");
        while (System.nanoTime() < deadline) {
            ArrayList<?> list = (ArrayList<?>) allPlayers.invoke(null, true);
            if (list != null && !list.isEmpty()) {
                StringBuilder names = new StringBuilder();
                for (Object player : list) {
                    if (player == null) {
                        continue;
                    }
                    if (names.length() > 0) {
                        names.append("; ");
                    }
                    names.append(nameField.get(player)).append("|ping=").append(ping.invoke(player))
                            .append("|hostOnly=").append(hostOnly.invoke(player));
                }
                out.players = names.toString();
                break;
            }
            Thread.sleep(150);
        }
        try {
            Object local = network.getClass().getField("y").get(network);
            out.playerName = String.valueOf(local);
        } catch (Throwable ignored) {
            // Leave the player name blank if the field is absent.
        }
        // Re-apply the waiting-room info text and capture the invitation line.
        onUi(ui, () -> {
            Root root = ui.getRoot();
            root.multiplayer.refreshUI();
            Field rocketField = findField(root.multiplayer.getClass(), "libRocket");
            rocketField.setAccessible(true);
            Object rocket = rocketField.get(root.multiplayer);
            Element info = rocket == null ? null
                    : (Element) rocket.getClass().getMethod("getActiveElementById", String.class)
                            .invoke(rocket, "infoDiv");
            record("info.html", info == null ? "" : info.getInnerRML().replace('\n', ' '));
        });
        return out;
    }

    private static void recordPopup(ScriptEngine ui) throws Exception {
        onUi(ui, () -> {
            ElementDocument popup = ui.getRoot().getAlertOrPopup();
            record("popup", popup == null ? "" : popup.getInnerRML().replace('\n', ' '));
        });
    }

    private interface UiAction {
        void run() throws Exception;
    }

    private static void onUi(ScriptEngine ui, UiAction action) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        ui.addRunnableToQueue(() -> {
            try {
                action.run();
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                done.countDown();
            }
        });
        if (!done.await(15, TimeUnit.SECONDS)) {
            throw new IOException("UI action timed out");
        }
        if (failure.get() != null) {
            throw new IOException(failure.get());
        }
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // Continue with the superclass.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static synchronized void record(String key, Object value) {
        log.append(key).append('=').append(value).append('\n');
    }

    private static synchronized void writeLog() {
        try {
            Files.write(Paths.get(resultFile), log.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // The exit code still reports failure.
        }
    }

    private static void finish(String state) {
        record("state", state);
        writeLog();
        System.out.println("PASS: Gyllir client probe " + state);
        System.exit(0);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
