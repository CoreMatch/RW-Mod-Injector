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
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;

/** Drives the real build 176 client through the shipped Gyllir hooks. Test-only. */
public final class GyllirClientProbe {
    private static final StringBuilder log = new StringBuilder();
    private static String resultFile;
    private static int holdSeconds = 12;
    private static String prompt = "";
    private static String snapshotFile = "";
    private static String chat = "";
    private static int chatDelay = 0;
    private static String commandFile = "";
    private static int commandOffset = 0;

    public static void premain(String args, Instrumentation instrumentation) {
        resultFile = System.getProperty("gyllir.probe.result", "/tmp/gyllir-probe.txt");
        holdSeconds = Integer.getInteger("gyllir.probe.hold", 12);
        prompt = System.getProperty("gyllir.probe.prompt", "");
        snapshotFile = System.getProperty("gyllir.probe.snapshot", "");
        chat = System.getProperty("gyllir.probe.chat", "");
        chatDelay = Integer.getInteger("gyllir.probe.chatDelay", 0);
        commandFile = System.getProperty("gyllir.probe.commandFile", "");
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
            if ("stock".equals(action)) {
                onUi(ui, () -> {
                    ui.getRoot().directJoinPopup();
                    record("direct.popup", ui.getRoot().getAlertOrPopup().getInnerRML().replace('\n', ' '));
                    ui.getRoot().joinServerFromPopup(value);
                });
                Thread.sleep(Math.max(8000L, holdSeconds * 1000L));
                Object network = field(game, "bX");
                Object socket = network.getClass().getField("bv").get(network);
                record("stock.socket", String.valueOf(socket));
                onUi(ui, () -> {
                    ElementDocument popup = ui.getRoot().getAlertOrPopup();
                    record("stock.popup", popup == null ? "" : popup.getInnerRML().replace('\n', ' '));
                });
                finish("STOCK");
                return;
            }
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
                    Root root = ui.getRoot();
                    Element list = root.getElementById("serverListData");
                    Element target = null;
                    for (Object item : list.findElementsByClassName("realServerRow")) {
                        Element row = (Element) item;
                        if (row.getInnerRML().contains(label)) {
                            target = row;
                            break;
                        }
                    }
                    check(target != null, "no directory row matched " + label);
                    record("join.onclick", target.getAttribute("onclick"));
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
            record("serverinfo", serverInfo(game));
            record("roster.summary", rosterSummary());
            if (!prompt.isEmpty()) {
                sendServerPrompt(ui, prompt);
                record("prompt.sent", prompt);
            }
            if (!chat.isEmpty()) {
                if (chatDelay > 0) {
                    Thread.sleep(chatDelay * 1000L);
                }
                String[] commands = chat.split("\\|");
                for (String command : commands) {
                    if (command.isEmpty()) {
                        continue;
                    }
                    onUi(ui, () -> ui.getRoot().sendChatMessage(command));
                    record("chat.sent", command);
                    Thread.sleep(1000L);
                }
            }

            writeLog();
            for (int second = 0; second < holdSeconds; second++) {
                Thread.sleep(1000L);
                processCommands(ui);
                writeSnapshot();
            }
            // A final snapshot after the hold reports disconnect or roster changes.
            Socket held = (Socket) field(game, "bX").getClass().getField("bv").get(field(game, "bX"));
            record("final.socketClosed", held != null && held.isClosed());
            record("final.players", roster());
            record("final.roster.summary", rosterSummary());
            record("final.serverinfo", serverInfo(game));
            onUi(ui, () -> {
                try {
                    ElementDocument popup = ui.getRoot().getAlertOrPopup();
                    record("final.popup", popup == null ? "" : popup.getInnerRML().replace('\n', ' '));
                } catch (Throwable ignored) {
                    // Popup inspection is optional.
                }
                try {
                    Root root = ui.getRoot();
                    if (root.multiplayer != null) {
                        root.multiplayer.refreshUI();
                        Field rocketField = findField(root.multiplayer.getClass(), "libRocket");
                        rocketField.setAccessible(true);
                        Object rocket = rocketField.get(root.multiplayer);
                        Element info = rocket == null ? null
                                : (Element) rocket.getClass().getMethod("getActiveElementById", String.class)
                                        .invoke(rocket, "infoDiv");
                        record("final.info.html", info == null ? "" : info.getInnerRML().replace('\n', ' '));
                    }
                } catch (Throwable ignored) {
                    // Info-panel inspection is optional.
                }
            });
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
        while ((ui = ScriptEngine.getInstance()) == null) {
            if (System.nanoTime() > deadline) {
                throw new IOException("game menu did not become ready");
            }
            Thread.sleep(100);
        }
        final ScriptEngine engine = ui;
        while (!Boolean.TRUE.equals(onUiValue(engine, () -> engine.getRoot() != null
                && engine.getRoot().getElementById("multiplayerButton") != null))) {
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
        while (System.nanoTime() < deadline) {
            Boolean found = onUiValue(ui, () -> {
                ElementDocument popup = ui.getRoot().getAlertOrPopup();
                return popup != null && popup.getInnerRML().contains(contains);
            });
            if (Boolean.TRUE.equals(found)) {
                return onUiValue(ui, () -> ui.getRoot().getAlertOrPopup());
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
        long errorSeenAt = 0;
        Socket socket = null;
        while (System.nanoTime() < deadline) {
            Object network = field(game, "bX");
            socket = (Socket) network.getClass().getField("bv").get(network);
            if (socket != null && !socket.isClosed()) {
                break;
            }
            String popupHtml = onUiValue(ui, () -> {
                ElementDocument popup = ui.getRoot().getAlertOrPopup();
                return popup == null ? "" : popup.getInnerRML();
            });
            if (popupHtml != null && !popupHtml.isEmpty() && !popupHtml.contains("Connecting")) {
                popupError.set(popupHtml.replace('\n', ' '));
                if (errorSeenAt == 0) {
                    errorSeenAt = System.nanoTime();
                } else if (System.nanoTime() - errorSeenAt > TimeUnit.SECONDS.toNanos(2)) {
                    break;
                }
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
        boolean seen = false;
        long settledUntil = 0;
        while (System.nanoTime() < deadline) {
            String current = roster();
            if (!current.isEmpty()) {
                if (!seen) {
                    seen = true;
                    settledUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                }
                if (!current.equals(out.players)) {
                    out.players = out.players.isEmpty() ? current : out.players + " || " + current;
                }
            }
            if (seen && System.nanoTime() >= settledUntil) {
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


    private static String serverInfo(l game) {
        try {
            Object network = field(game, "bX");
            Object info = field(network, "ay");
            if (info == null) {
                return "";
            }
            return "G=" + field(network, "G") + " H=" + field(network, "H")
                    + " e=" + field(info, "e") + " i=" + field(info, "i") + " j=" + field(info, "j")
                    + " k=" + field(info, "k") + " l=" + field(info, "l") + " m=" + field(info, "m")
                    + " n=" + field(info, "n") + " o=" + field(info, "o") + " p=" + field(info, "p")
                    + " q=" + field(info, "q");
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeSnapshot() {
        if (snapshotFile.isEmpty()) {
            return;
        }
        try {
            String value = "roster.summary=" + rosterSummary() + "\n"
                    + "snapshot.players=" + roster() + "\n"
                    + "snapshot.serverinfo=" + serverInfo(l.B()) + "\n"
                    + "snapshot.info.html=" + infoHtml() + "\n";
            Files.write(Paths.get(snapshotFile), value.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // Snapshot output is diagnostic only.
        }
    }

    private static String rosterSummary() throws Exception {
        String current = roster();
        if (current.isEmpty()) {
            return "empty";
        }
        int humans = 0;
        int hosts = 0;
        int humanHosts = 0;
        int nulls = 0;
        for (String entry : current.split("; ")) {
            if (entry.startsWith("null|")) {
                nulls++;
            } else if (entry.startsWith("System host|")) {
                if (entry.contains("(HOST)")) {
                    hosts++;
                }
            } else {
                humans++;
                if (entry.contains("(HOST)")) {
                    humanHosts++;
                }
            }
        }
        return "humans=" + humans + " hosts=" + hosts + " nulls=" + nulls
                + " hostMarkersOnHumans=" + humanHosts + " humanHosts=" + humanHosts;
    }

    private static void sendServerPrompt(ScriptEngine ui, String value) throws Exception {
        ElementDocument popup = awaitPopup(ui, "Server Question", 10);
        check(popup != null, "Server Question prompt did not open");
        onUi(ui, () -> {
            Element input = popup.getElementById("textInput");
            check(input != null, "Server Question input is missing");
            input.setValue(value);
            ui.processScript("runRunnable(action_button_2);");
        });
    }

    private static String roster() throws Exception {
        Class<?> playerClass = Class.forName("com.corrodinggames.rts.game.n");
        Method allPlayers = playerClass.getMethod("a", boolean.class);
        Method ping = playerClass.getMethod("z");
        Method hostOnly = playerClass.getMethod("b");
        Field nameField = playerClass.getField("v");
        ArrayList<?> list = (ArrayList<?>) allPlayers.invoke(null, true);
        StringBuilder names = new StringBuilder();
        if (list != null) {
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
        }
        return names.toString();
    }

    private static String infoHtml() throws Exception {
        ScriptEngine ui = ScriptEngine.getInstance();
        if (ui == null) {
            return "";
        }
        return onUiValue(ui, () -> {
            Root root = ui.getRoot();
            if (root == null || root.multiplayer == null) {
                return "";
            }
            root.multiplayer.refreshUI();
            Field rocketField = findField(root.multiplayer.getClass(), "libRocket");
            rocketField.setAccessible(true);
            Object rocket = rocketField.get(root.multiplayer);
            Element info = rocket == null ? null
                    : (Element) rocket.getClass().getMethod("getActiveElementById", String.class)
                            .invoke(rocket, "infoDiv");
            return info == null ? "" : info.getInnerRML().replace('\n', ' ');
        });
    }

    private static void processCommands(ScriptEngine ui) throws Exception {
        if (commandFile.isEmpty()) {
            return;
        }
        Path path = Paths.get(commandFile);
        if (!Files.exists(path)) {
            return;
        }
        byte[] content = Files.readAllBytes(path);
        if (content.length <= commandOffset) {
            return;
        }
        int end = commandOffset;
        while (end < content.length && content[end] != '\n') {
            end++;
        }
        if (end >= content.length) {
            return;
        }
        String line = new String(Arrays.copyOfRange(content, commandOffset, end), StandardCharsets.UTF_8).trim();
        commandOffset = end + 1;
        if (line.isEmpty()) {
            return;
        }
        onUi(ui, () -> ui.getRoot().sendChatMessage(line));
        record("command.sent", line);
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

    private interface UiCall<T> {
        T call() throws Exception;
    }

    private static <T> T onUiValue(ScriptEngine ui, UiCall<T> call) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<T> value = new AtomicReference<T>();
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        ui.addRunnableToQueue(() -> {
            try {
                value.set(call.call());
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                done.countDown();
            }
        });
        if (!done.await(15, TimeUnit.SECONDS)) {
            throw new IOException("UI read timed out");
        }
        if (failure.get() != null) {
            throw new IOException(failure.get());
        }
        return value.get();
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
