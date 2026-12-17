package com.corematch.rwmodinjector;

import com.Element;
import com.ElementDocument;
import com.corrodinggames.librocket.scripts.Root;
import com.corrodinggames.librocket.scripts.ScriptEngine;
import com.corrodinggames.rts.gameFramework.l;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.time.Instant;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocketFactory;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Test-only agent; it is not included in the shipped injector. */
public final class ArenaNativeUiProbe {
    private static final AtomicInteger requests = new AtomicInteger();
    private static final AtomicInteger connections = new AtomicInteger();
    private static final AtomicInteger transfers = new AtomicInteger();
    private static final AtomicInteger registrations = new AtomicInteger();
    private static final boolean revalidateExpired = Boolean.getBoolean("arena.probe.revalidateExpired");
    private static final CountDownLatch releaseClosedPage = new CountDownLatch(1);
    private static volatile Instant firstExpiry;
    private static String expectedIdentity;
    private static Socket trustedSocket;
    private static ServerSocket lanListener;
    private static boolean transferAllowed = true;
    private static final String A = "{\"id\":\"mca-a\",\"label\":\"Alpha\","
            + "\"host\":\"lobby.example.invalid\",\"port\":5123,\"players\":3,"
            + "\"capacity\":10,\"game_version\":176}";
    private static final String B = "{\"id\":\"mca-b\",\"label\":\"Zulu\","
            + "\"host\":\"second.example.invalid\",\"port\":5124,\"players\":3,"
            + "\"capacity\":10,\"game_version\":176}";

    public static void premain(String args, Instrumentation instrumentation) {
        try {
            guardStockListWorker(instrumentation);
            NativeLobbyJoin.install(instrumentation, new NativeLobbyJoin.Connector() {
                @Override
                public boolean revalidatesExpiredSelection() {
                    return revalidateExpired;
                }

                @Override
                public Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row row) throws IOException {
                    check(snapshot.rows.contains(row) && row.id.equals("mca-a") && row.port == 5123,
                            "native connector lost the confirmed row");
                    check(!revalidateExpired || !snapshot.expiresAt.isAfter(Instant.now()),
                            "the revalidation fixture did not wait for the visible row to expire");
                    check(connections.incrementAndGet() == 1, "confirmed row connected twice");
                    throw new IOException("fixture failure");
                }

                @Override
                public boolean canTransfer() {
                    return transferAllowed;
                }

                @Override
                public Socket transfer(Socket source, String host, int port) throws IOException {
                    check(source == trustedSocket && host.equals("lobby.example.invalid") && port == 5124,
                            "native transfer lost socket or target");
                    check(NativeLobbyJoin.transferring(source), "source disconnect could race its transfer");
                    check(transfers.incrementAndGet() == 1, "native transfer was dispatched twice");
                    throw new IOException("fixture transfer failure");
                }

                @Override
                public boolean registerIdentity(Socket source, String identity) {
                    check(source != trustedSocket && identity.equals(expectedIdentity),
                            "identity observer did not read the stock registration value");
                    registrations.incrementAndGet();
                    return false;
                }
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

    private static void guardStockListWorker(Instrumentation instrumentation) throws ClassNotFoundException {
        String worker = "com/corrodinggames/rts/gameFramework/j/q";
        boolean[] installed = {false};
        ClassFileTransformer guard = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                    ProtectionDomain domain, byte[] original) {
                if (!worker.equals(name) || loader != ArenaNativeUiProbe.class.getClassLoader()) {
                    return null;
                }
                ClassWriter writer = new ClassWriter(0);
                new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public MethodVisitor visitMethod(int access, String method, String desc,
                                                     String signature, String[] exceptions) {
                        MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                        if (!"<init>".equals(method) || !"(Ljava/lang/Runnable;)V".equals(desc)) {
                            return target;
                        }
                        installed[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, target) {
                            @Override
                            public void visitCode() {
                                super.visitCode();
                                super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                        "com/corematch/rwmodinjector/ArenaNativeUiProbe",
                                        "unexpectedStockListWorker", "()V", false);
                            }
                        };
                    }
                }, 0);
                return installed[0] ? writer.toByteArray() : null;
            }
        };
        instrumentation.addTransformer(guard);
        try {
            Class.forName(worker.replace('/', '.'), false, ArenaNativeUiProbe.class.getClassLoader());
            check(installed[0], "could not guard the pinned stock master list worker");
        } finally {
            instrumentation.removeTransformer(guard);
        }
    }

    public static void unexpectedStockListWorker() {
        fail(new AssertionError("Enhanced started the stock master list worker"));
    }

    private static void openWhenReady(ScriptEngine ui) {
        try {
            Root root = ui.getRoot();
            if (l.B() == null || root.getElementById("multiplayerButton") == null) {
                ui.addRunnableToQueue(() -> openWhenReady(ui));
                return;
            }
            root.open("multiplayerLobby.rml", null);
            ui.addRunnableToQueue(() -> assertRendered(ui, 1));
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static LobbySnapshot loadFixture() throws IOException {
        int request = requests.incrementAndGet();
        if (request == 3) {
            throw new IOException("fixture directory unavailable");
        }
        if (request == 4) {
            try {
                check(releaseClosedPage.await(3, TimeUnit.SECONDS), "closed page fixture was not released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
        Instant now = Instant.now();
        String data;
        switch (request) {
            case 1: data = A + "," + B; break;
            case 2: data = A.replace("\"players\":3", "\"players\":4"); break;
            case 4: data = A.replace("Alpha", "ClosedFixture"); break;
            case 5: data = A.replace("Alpha", "LatestFixture"); break;
            default: throw new AssertionError("superseded page issued an extra directory request");
        }
        Instant expires = now.plusSeconds(request == 1 && revalidateExpired ? 5 : 15);
        if (request == 1) {
            firstExpiry = expires;
        }
        return LobbySnapshot.parse(Json.parse("{\"observed_at\":\"" + now
                + "\",\"expires_at\":\"" + expires + "\",\"lobbies\":[" + data + "]}"), now);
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
                confirmWhenReady(ui, join);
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
                root.closePopup();
                NativeLobbyRefresh.intercept(() -> fail(new AssertionError("closed page rendered a stale response")));
                ui.addRunnableToQueue(() -> supersedeRefresh(ui));
            }
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void confirmWhenReady(ScriptEngine ui, String join) {
        if (revalidateExpired && firstExpiry.isAfter(Instant.now())) {
            ui.addRunnableToQueue(() -> confirmWhenReady(ui, join));
            return;
        }
        ui.processScript(join);
        ui.addRunnableToQueue(() -> afterJoin(ui, join, false));
    }

    private static void supersedeRefresh(ScriptEngine ui) {
        try {
            if (requests.get() < 4) {
                ui.addRunnableToQueue(() -> supersedeRefresh(ui));
                return;
            }
            Root root = ui.getRoot();
            root.open("mainMenu.rml", null);
            root.open("multiplayerLobby.rml", null);
            root.open("mainMenu.rml", null);
            root.open("multiplayerLobby.rml", null);
            releaseClosedPage.countDown();
            ui.addRunnableToQueue(() -> assertLatestPage(ui));
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void assertLatestPage(ScriptEngine ui) {
        try {
            Root root = ui.getRoot();
            String rows = root.getElementById("serverListData").getInnerRML();
            check(!rows.contains("ClosedFixture"), "stale directory leaked into the latest page");
            if (!rows.contains("LatestFixture")) {
                ui.addRunnableToQueue(() -> assertLatestPage(ui));
                return;
            }
            check(requests.get() == 5 && rows.contains("LocalFixture"), "latest directory or LAN rows lost");
            probeReconnect(ui);
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void probeReconnect(ScriptEngine ui) throws Exception {
        Object network = l.class.getField("bX").get(l.B());
        Class<?> networkClass = network.getClass();
        Class<?> packetClass = Class.forName("com.corrodinggames.rts.gameFramework.j.au");
        verifyRegistration(network, networkClass, packetClass.getField("a").getType());
        java.lang.reflect.Method handle = networkClass.getMethod("c", packetClass);
        trustedSocket = SSLSocketFactory.getDefault().createSocket();
        networkClass.getField("bv").set(network, trustedSocket);
        try (Socket foreign = new Socket()) {
            handle.invoke(network, redirect(network, packetClass, foreign, "foreign.example.invalid:5124"));
        }
        Field joining = networkClass.getDeclaredField("bF");
        joining.setAccessible(true);
        check(joining.get(network) == null, "foreign packet started a reconnect worker");
        String selector = "~goto~MjAyNi0xMi0xNlQxNToyMzoxMlo"
                + "gUUEwMg";
        String endpoint = "lobby.example.invalid:5124";
        check(selector.equals(NativeLobbyJoin.TransferTarget.parse(endpoint + "/" + selector).selector),
                "exact room selector changed");
        try {
            NativeLobbyJoin.TransferTarget.parse(endpoint + "/" + selector + "/extra");
            throw new AssertionError("transfer accepted a second path segment");
        } catch (IOException expected) {
            // The selector is native route metadata, never a free-form path.
        }
        transferAllowed = false;
        handle.invoke(network, redirect(network, packetClass, trustedSocket, endpoint + "/" + selector));
        check(joining.get(network) == null && !trustedSocket.isClosed() && transfers.get() == 0,
                "revoked launch started a reconnect or closed the source");
        transferAllowed = true;
        handle.invoke(network, redirect(network, packetClass, trustedSocket, endpoint + "/" + selector));
        ui.addRunnableToQueue(() -> afterReconnect(ui));
    }

    private static void verifyRegistration(Object network, Class<?> networkClass, Class<?> connectionClass)
            throws Exception {
        Field server = networkClass.getDeclaredField("S");
        Field player = networkClass.getDeclaredField("y");
        server.setAccessible(true);
        player.setAccessible(true);
        Object previousServer = server.get(network);
        Object previousPlayer = player.get(network);
        try (Socket rejected = SSLSocketFactory.getDefault().createSocket()) {
            server.set(network, "arena-registration-test");
            player.set(network, "test");
            expectedIdentity = (String) networkClass.getMethod("Z").invoke(network);
            Object sender = connectionClass.getConstructor(networkClass, Socket.class).newInstance(network, rejected);
            networkClass.getMethod("h", connectionClass).invoke(network, sender);
            check(rejected.isClosed() && registrations.get() == 1,
                    "enhanced registration send ignored the observer result");
        } finally {
            server.set(network, previousServer);
            player.set(network, previousPlayer);
        }
    }

    private static Object redirect(Object network, Class<?> packetClass, Socket source, String target) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream data = new DataOutputStream(buffer)) {
            data.writeByte(0);
            data.writeInt(3);
            data.writeBoolean(false);
            data.writeInt(1);
            data.writeUTF(target);
        }
        Object packet = packetClass.getConstructor(int.class).newInstance(178);
        Field senderField = packetClass.getField("a");
        Object sender = senderField.getType().getConstructor(network.getClass(), Socket.class)
                .newInstance(network, source);
        senderField.set(packet, sender);
        packetClass.getField("c").set(packet, buffer.toByteArray());
        return packet;
    }

    private static void afterReconnect(ScriptEngine ui) {
        try {
            ElementDocument popup = ui.getRoot().getAlertOrPopup();
            if (popup == null || !popup.getInnerRML().contains("Arena transfer failed")) {
                ui.addRunnableToQueue(() -> afterReconnect(ui));
                return;
            }
            check(transfers.get() == 1, "trusted packet did not reach the transfer worker");
            check(!NativeLobbyJoin.transferring(trustedSocket), "failed transfer retained its source");
            trustedSocket.close();
            ui.getRoot().closePopup();
            NativeLobbyJoin.retry(trustedSocket, () -> {
                throw new IOException("Arena retry reached native worker");
            });
            ui.addRunnableToQueue(() -> afterRetry(ui));
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void afterRetry(ScriptEngine ui) {
        try {
            ElementDocument popup = ui.getRoot().getAlertOrPopup();
            if (popup == null || !popup.getInnerRML().contains("Arena retry reached native worker")) {
                ui.addRunnableToQueue(() -> afterRetry(ui));
                return;
            }
            Root root = ui.getRoot();
            root.closePopup();
            Element first = root.getElementById("serverListData").findByClassName("realServerRow");
            ui.processScript(first.getAttribute("onclick"));
            ElementDocument dialog = root.getAlertOrPopup();
            check(dialog != null && dialog.getInnerRML().contains("LocalFixture"), "LAN confirmation did not open");
            String join = dialog.getElementById("button_1").getAttribute("onclick");
            check(join.contains("127.0.0.1:" + lanListener.getLocalPort()) && !join.contains("arena-join-"),
                    "LAN confirmation did not retain the stock address");
            ui.processScript(join);
            Thread observer = new Thread(ArenaNativeUiProbe::awaitLanDial, "arena-lan-probe");
            observer.setDaemon(true);
            observer.start();
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void awaitLanDial() {
        try (ServerSocket listener = lanListener; Socket peer = listener.accept()) {
            check(peer.getInetAddress().isLoopbackAddress() && connections.get() == 1 && transfers.get() == 1,
                    "LAN Join went through the Arena connector");
            Files.createFile(Paths.get(System.getProperty("arena.probe.result")));
            System.out.println("PASS: native Arena refresh discards stale pages; Join, reconnect, retry, and stock LAN dial verified");
            System.exit(0);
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
        lanListener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        lanListener.setSoTimeout(3000);
        row.getField("g").setInt(local, lanListener.getLocalPort());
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
