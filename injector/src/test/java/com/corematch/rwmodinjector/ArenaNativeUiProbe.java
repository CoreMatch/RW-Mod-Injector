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
        check(request <= 2, "unexpected extra native refresh");
        Thread worker = new Thread(() -> {
            try {
                String response = request == 1
                        ? ArenaListProbe.B.replace(",Lobby,", ",Zulu,") + "\n"
                            + ArenaListProbe.A.replace(",Lobby,", ",Alpha,") + "\n"
                        : ArenaListProbe.A.replace(",,3,10,", ",,4,10,") + "\n";
                check(ArenaListProbe.parse(l.B(), request, ArenaListProbe.HEADER + response) == 1,
                        "fixture parser callback");
                render.run();
                ScriptEngine ui = ScriptEngine.getInstance();
                ui.addRunnableToQueue(() -> assertRendered(ui, request));
            } catch (Throwable e) {
                fail(e);
            }
        }, "arena-fixture-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    private static void assertRendered(ScriptEngine ui, int request) {
        try {
            Root root = ui.getRoot();
            Element list = root.getElementById("serverListData");
            String rows = list.getInnerRML();
            String button = root.getElementById("refreshButton").getInnerRML();
            check(button.contains("Refresh") && !button.contains("Refreshing"), "Refresh stayed busy");
            if (request == 1) {
                check(rows.contains("Alpha") && rows.contains("Zulu")
                        && rows.indexOf("Alpha") < rows.indexOf("Zulu"), "stock rows did not sort: " + rows);
                Element first = list.findByClassName("realServerRow");
                ui.processScript(first.getAttribute("onclick"));
                ElementDocument dialog = root.getAlertOrPopup();
                check(dialog != null && dialog.getInnerRML().contains("lobby.example.invalid:5123")
                        && dialog.getInnerRML().contains("joinServerWithId"),
                        "original Join confirmation did not target the first sorted row");
                root.closePopup();
                ui.processScript(root.getElementById("refreshButton").getAttribute("onclick"));
            } else {
                check(rows.contains("4\\10") && !rows.contains("CoreMatch B"), "refresh did not replace rows: " + rows);
                Files.createFile(Paths.get(System.getProperty("arena.probe.result")));
                System.out.println("PASS: native list rows, stock sort, Join confirmation, and Refresh");
                System.exit(0);
            }
        } catch (Throwable e) {
            fail(e);
        }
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
