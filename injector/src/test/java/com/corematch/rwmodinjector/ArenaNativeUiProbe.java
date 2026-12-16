package com.corematch.rwmodinjector;

import com.Element;
import com.ElementDocument;
import com.corrodinggames.librocket.scripts.Root;
import com.corrodinggames.librocket.scripts.ScriptEngine;
import com.corrodinggames.rts.gameFramework.l;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.time.Instant;
import java.lang.reflect.Field;
import java.util.Collection;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Test-only agent; it is not included in the shipped injector. */
public final class ArenaNativeUiProbe {
    private static int requests;
    private static volatile boolean installed;
    private static NativeLobbyRows publisher;
    private static final String A = "{\"id\":\"mca-a\",\"label\":\"Alpha\","
            + "\"host\":\"lobby.example.invalid\",\"port\":5123,\"players\":3,"
            + "\"capacity\":10,\"game_version\":176}";
    private static final String B = "{\"id\":\"mca-b\",\"label\":\"Zulu\","
            + "\"host\":\"second.example.invalid\",\"port\":5124,\"players\":3,"
            + "\"capacity\":10,\"game_version\":176}";

    public static void premain(String args, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                    ProtectionDomain domain, byte[] original) {
                if (!"com/corrodinggames/rts/gameFramework/j/n".equals(name)) {
                    return null;
                }
                try {
                    ClassWriter writer = new ClassWriter(0);
                    new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                        @Override
                        public MethodVisitor visitMethod(int access, String method, String desc,
                                                         String signature, String[] exceptions) {
                            MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                            if (!"a".equals(method) || !"(Ljava/lang/Runnable;)V".equals(desc)) {
                                return target;
                            }
                            target.visitCode();
                            target.visitVarInsn(Opcodes.ALOAD, 0);
                            target.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(ArenaNativeUiProbe.class),
                                    "loadFixture", desc, false);
                            target.visitInsn(Opcodes.RETURN);
                            target.visitMaxs(1, 1);
                            target.visitEnd();
                            installed = true;
                            return null;
                        }
                    }, 0);
                    check(installed, "stock loader hook missing");
                    return writer.toByteArray();
                } catch (Throwable e) {
                    fail(e);
                    return null;
                }
            }
        });
        Thread driver = new Thread(() -> {
            try {
                Class.forName("com.corrodinggames.rts.gameFramework.j.n", false,
                        ArenaNativeUiProbe.class.getClassLoader());
                check(installed, "test fixture replacement not installed");
                publisher = new NativeLobbyRows(ArenaNativeUiProbe.class.getClassLoader());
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
        } catch (Throwable e) {
            fail(e);
        }
    }

    public static void loadFixture(Runnable render) {
        int request = ++requests;
        check(request <= 3, "unexpected extra native refresh");
        try {
            Instant now = Instant.now();
            String data = request == 1 ? A + "," + B : A.replace("\"players\":3", "\"players\":4");
            LobbySnapshot snapshot = request == 3 ? null : LobbySnapshot.parse(Json.parse(
                    "{\"observed_at\":\"" + now + "\",\"expires_at\":\"" + now.plusSeconds(15)
                            + "\",\"lobbies\":[" + data + "]}"), now);
            check(publisher.publish(snapshot) == (request != 3), "native publication outcome");
            render.run();
            ScriptEngine ui = ScriptEngine.getInstance();
            ui.addRunnableToQueue(() -> assertRendered(ui, request));
        } catch (Throwable e) {
            fail(e);
        }
    }

    private static void assertRendered(ScriptEngine ui, int request) {
        try {
            Root root = ui.getRoot();
            Element list = root.getElementById("serverListData");
            String rows = list.getInnerRML();
            String button = root.getElementById("refreshButton").getInnerRML();
            check(button.contains("Refresh") && !button.contains("Refreshing"), "Refresh stayed busy");
            if (request == 1) {
                check(rows.contains("Alpha") && rows.contains("Zulu"), "Arena rows were not rendered");
                Element first = list.findByClassName("realServerRow");
                ui.processScript(first.getAttribute("onclick"));
                ElementDocument dialog = root.getAlertOrPopup();
                check(dialog != null && dialog.getInnerRML().contains("lobby.example.invalid:5123")
                        && dialog.getInnerRML().contains("joinServerWithId"),
                        "original Join confirmation did not target the first sorted row");
                root.closePopup();
                insertLanFixture();
                ui.processScript(root.getElementById("refreshButton").getAttribute("onclick"));
            } else if (request == 2) {
                check(rows.contains("4\\10") && !rows.contains("Zulu") && rows.contains("LocalFixture")
                        && rows.indexOf("LocalFixture") < rows.indexOf("Alpha"),
                        "refresh did not replace Arena rows and preserve stock LAN order: " + rows);
                ui.processScript(root.getElementById("refreshButton").getAttribute("onclick"));
            } else {
                check(rows.contains("LocalFixture") && !rows.contains("Alpha"),
                        "directory failure did not clear only Arena entries");
                Files.createFile(Paths.get(System.getProperty("arena.probe.result")));
                System.out.println("PASS: native Arena publication, stock LAN order, Join, and failure refresh");
                System.exit(0);
            }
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
