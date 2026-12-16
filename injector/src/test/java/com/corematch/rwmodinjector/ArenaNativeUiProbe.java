package com.corematch.rwmodinjector;

import com.Element;
import com.ElementDocument;
import com.corrodinggames.librocket.scripts.Root;
import com.corrodinggames.librocket.scripts.ScriptEngine;
import com.corrodinggames.rts.gameFramework.l;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only agent; it is not included in the shipped injector. */
public final class ArenaNativeUiProbe {
    private static final AtomicInteger requests = new AtomicInteger();
    private static final AtomicInteger connections = new AtomicInteger();
    private static final String A = "{\"id\":\"mca-a\",\"label\":\"Alpha\","
            + "\"host\":\"lobby.example.invalid\",\"port\":5123,\"players\":3,"
            + "\"capacity\":10,\"game_version\":176}";
    private static final String B = "{\"id\":\"mca-b\",\"label\":\"Zulu\","
            + "\"host\":\"second.example.invalid\",\"port\":5124,\"players\":3,"
            + "\"capacity\":10,\"game_version\":176}";

    public static void premain(String args, Instrumentation instrumentation) {
        try {
            NativeLobbyJoin.install(instrumentation, (snapshot, row) -> {
                check(snapshot.rows.contains(row) && row.id.equals("mca-a") && row.port == 5123,
                        "native connector lost the confirmed row");
                check(connections.incrementAndGet() == 1, "confirmed row connected twice");
                throw new IOException("fixture failure");
            });
            NativeLobbyRefresh.install(instrumentation, ArenaNativeUiProbe::loadFixture);
        } catch (Exception e) {
            fail(e);
        }
        Thread driver = new Thread(() -> {
            try {
                ScriptEngine script;
                while ((script = ScriptEngine.getInstance()) == null) {
                    Thread.sleep(50);
                }
                ScriptEngine ui = script;
                ui.addRunnableToQueue(() -> openWhenReady(ui));
            } catch (Throwable e) {
                fail(e);
            }
        }, "arena-native-test");
        driver.setDaemon(true);
        driver.start();
    }

    private static void openWhenReady(ScriptEngine ui) {
        try {
            Root root = ui.getRoot();
            if (l.B() == null || root.getElementById("multiplayerButton") == null) {
                ui.addRunnableToQueue(() -> openWhenReady(ui));
                return;
            }
            root.open("multiplayerLobby.rml", null);
            root.refreshServerList();
            root.refreshServerList();
            ui.addRunnableToQueue(() -> assertRendered(ui, 1));
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static LobbySnapshot loadFixture() throws IOException {
        int request = requests.incrementAndGet();
        if (request >= 3) {
            throw new IOException("fixture directory unavailable");
        }
        Instant now = Instant.now();
        String data = request == 1 ? A + "," + B : A.replace("\"players\":3", "\"players\":4");
        return LobbySnapshot.parse(Json.parse("{\"observed_at\":\"" + now
                + "\",\"expires_at\":\"" + now.plusSeconds(15) + "\",\"lobbies\":[" + data + "]}"), now);
    }

    private static void assertRendered(ScriptEngine ui, int request) {
        try {
            Root root = ui.getRoot();
            Element list = root.getElementById("serverListData");
            String rows = list.getInnerRML();
            String button = root.getElementById("refreshButton").getInnerRML();
            if (requests.get() < request || button.contains("Refreshing")) {
                ui.addRunnableToQueue(() -> assertRendered(ui, request));
                return;
            }
            check(requests.get() == request && button.contains("Refresh"), "unexpected directory refresh count");
            if (request == 1) {
                check(rows.contains("Alpha") && rows.contains("Zulu"), "Arena rows were not rendered");
                Element first = list.findByClassName("realServerRow");
                ui.processScript(first.getAttribute("onclick"));
                ElementDocument dialog = root.getAlertOrPopup();
                check(dialog != null && dialog.getInnerRML().contains("Alpha")
                        && dialog.getInnerRML().contains("joinServerWithId"),
                        "original Join confirmation did not target the first sorted row");
                check(connections.get() == 0, "selecting a row connected without confirmation");
                String join = dialog.getElementById("button_1").getAttribute("onclick");
                check(join.contains("arena-join-"), "Arena Join action did not retain its origin");
                ui.processScript(join);
                ui.addRunnableToQueue(() -> afterJoin(ui, join, false));
            } else if (request == 2) {
                check(rows.contains("4\\10") && !rows.contains("Zulu") && rows.contains("LocalFixture")
                        && rows.indexOf("LocalFixture") < rows.indexOf("Alpha"),
                        "refresh did not replace Arena rows and preserve stock LAN order: " + rows);
                ui.processScript(root.getElementById("refreshButton").getAttribute("onclick"));
                ui.addRunnableToQueue(() -> assertRendered(ui, 3));
            } else {
                check(rows.contains("LocalFixture") && !rows.contains("Alpha"),
                        "directory failure did not clear only Arena entries");
                ElementDocument alert = root.getAlertOrPopup();
                check(alert != null && alert.getInnerRML().contains("Arena lobbies unavailable"),
                        "LAN rows hid the directory error");
                Files.createFile(Paths.get(System.getProperty("arena.probe.result")));
                System.out.println("PASS: native Arena publication, stock LAN order, Join, and failure refresh");
                System.exit(0);
            }
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void afterJoin(ScriptEngine ui, String join, boolean replay) {
        try {
            Root root = ui.getRoot();
            ElementDocument popup = root.getAlertOrPopup();
            String expected = replay ? "Arena lobby selection expired" : "Arena connection failed";
            if (popup == null || !popup.getInnerRML().contains(expected)) {
                ui.addRunnableToQueue(() -> afterJoin(ui, join, replay));
                return;
            }
            check(connections.get() == 1, "confirmed Join did not reach the worker");
            root.closePopup();
            if (!replay) {
                ui.processScript(join);
                ui.addRunnableToQueue(() -> afterJoin(ui, join, true));
                return;
            }
            insertLanFixture();
            ui.processScript(root.getElementById("refreshButton").getAttribute("onclick"));
            ui.addRunnableToQueue(() -> assertRendered(ui, 2));
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void insertLanFixture() throws Exception {
        Object state = l.class.getField("bX").get(l.B());
        @SuppressWarnings("unchecked")
        Collection<Object> rows = (Collection<Object>) state.getClass().getField("bi").get(state);
        Object sample = rows.iterator().next();
        Class<?> row = sample.getClass();
        Object local = row.getConstructor().newInstance();
        for (Field field : row.getFields()) {
            field.set(local, field.get(sample));
        }
        row.getField("a").setBoolean(local, true);
        row.getField("b").set(local, "local-fixture");
        row.getField("d").set(local, "127.0.0.1");
        row.getField("n").set(local, "LocalFixture");
        rows.add(local);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void fail(Throwable error) {
        error.printStackTrace();
        Runtime.getRuntime().halt(1);
    }
}
