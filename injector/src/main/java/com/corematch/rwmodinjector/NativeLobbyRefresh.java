package com.corematch.rwmodinjector;

import com.corrodinggames.librocket.scripts.ScriptEngine;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.ProtectionDomain;
import java.util.concurrent.TimeUnit;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Replaces only the stock internet-list loader, before it can start its worker. */
public final class NativeLobbyRefresh {
    private static final String TARGET = "com/corrodinggames/rts/gameFramework/j/n";
    private static final String CALLBACK = "(Ljava/lang/Runnable;)V";
    private static volatile NativeLobbyRefresh active;

    interface Directory {
        LobbySnapshot read() throws IOException;
    }

    private final Directory directory;
    private final boolean supersede;
    private final NativeLobbyRows publisher;
    private final Field rocket;
    private final Method activeDocument;
    private final Method showAlert;
    private Request running;
    private Request pending;

    private NativeLobbyRefresh(ClassLoader loader, Directory directory, boolean supersede) throws ReflectiveOperationException {
        this.directory = directory;
        this.supersede = supersede;
        Class<?> context = Class.forName("com.corrodinggames.librocket.scripts.ScriptContext", false, loader);
        rocket = context.getDeclaredField("libRocket");
        rocket.setAccessible(true);
        activeDocument = rocket.getType().getMethod("getActiveDocument");
        showAlert = Class.forName("com.corrodinggames.librocket.scripts.Root", false, loader)
                .getMethod("showAlert", String.class);
        publisher = new NativeLobbyRows(loader);
    }

    static synchronized void install(Instrumentation instrumentation, Directory directory)
            throws ReflectiveOperationException, IOException {
        install(instrumentation, directory, false, false);
    }

    static synchronized void install(Instrumentation instrumentation, Directory directory, boolean supersede)
            throws ReflectiveOperationException, IOException {
        install(instrumentation, directory, supersede, false);
    }

    static synchronized void install(Instrumentation instrumentation, Directory directory, boolean supersede,
                                     boolean gyllirServices)
            throws ReflectiveOperationException, IOException {
        if (active != null) {
            throw new IOException("Arena list hook already installed");
        }
        ClassLoader loader = NativeLobbyRefresh.class.getClassLoader();
        LoaderHook hook = new LoaderHook(gyllirServices);
        instrumentation.addTransformer(hook, true);
        try {
            Class<?> target = Class.forName(TARGET.replace('/', '.'), false, loader);
            if (!hook.installed && instrumentation.isModifiableClass(target)) {
                try {
                    instrumentation.retransformClasses(target);
                } catch (java.lang.instrument.UnmodifiableClassException e) {
                    throw new IOException("Arena list hook class is not modifiable", e);
                }
            }
            if (!hook.installed) {
                throw new IOException("Arena list hook unavailable for this game build");
            }
            active = new NativeLobbyRefresh(loader, directory, supersede);
        } catch (IOException | ReflectiveOperationException | RuntimeException e) {
            instrumentation.removeTransformer(hook);
            throw e;
        }
    }

    public static void intercept(Runnable render) {
        NativeLobbyRefresh refresh = active;
        if (refresh == null) {
            throw new IllegalStateException("Arena list adapter is not ready");
        }
        refresh.refresh(render);
    }

    static NativeLobbyRows.Selection select(Object row) {
        NativeLobbyRefresh refresh = active;
        return refresh == null ? null : refresh.publisher.select(row);
    }

    private void refresh(Runnable render) {
        ScriptEngine ui = ScriptEngine.getInstance();
        Object page = page(ui);
        if (page == null || (!supersede && ((running != null && running.page == page)
                || (pending != null && pending.page == page)))) {
            return;
        }
        Request request = new Request(ui, page, render);
        if (running == null) {
            start(request);
        } else {
            pending = request;
        }
    }

    private void start(Request request) {
        running = request;
        Thread worker = new Thread(() -> {
            LobbySnapshot snapshot = null;
            try {
                if (request.beforeDeadline()) {
                    snapshot = directory.read();
                }
            } catch (IOException e) {
                // The UI receives only the fixed retry hint.
            }
            LobbySnapshot result = snapshot;
            request.ui.addRunnableToQueue(() -> finish(request, result));
        }, "arena-lobby-directory");
        worker.setDaemon(true);
        worker.start();
    }

    private void finish(Request request, LobbySnapshot snapshot) {
        try {
            if (request.page == page(request.ui) && (!supersede || pending == null)) {
                boolean published = publisher.publish(request.beforeDeadline() ? snapshot : null);
                request.render.run();
                if (!published && publisher.hasLanRows()) {
                    showAlert.invoke(request.ui.getRootNoCheck(), NativeLobbyRows.RETRY_HINT);
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Arena list UI is incompatible", e);
        } finally {
            running = null;
            Request next = pending;
            pending = null;
            if (next != null && next.page == page(next.ui)) {
                start(next);
            }
        }
    }

    private Object page(ScriptEngine ui) {
        try {
            return activeDocument.invoke(rocket.get(ui.getRootNoCheck()));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Arena list document is unavailable", e);
        }
    }

    private static final class Request {
        final ScriptEngine ui;
        final Object page;
        final Runnable render;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

        Request(ScriptEngine ui, Object page, Runnable render) {
            this.ui = ui;
            this.page = page;
            this.render = render;
        }

        boolean beforeDeadline() {
            return deadline - System.nanoTime() > 0;
        }
    }

    private static final class LoaderHook implements ClassFileTransformer {
        private final boolean gyllirServices;
        volatile boolean installed;

        LoaderHook(boolean gyllirServices) {
            this.gyllirServices = gyllirServices;
        }

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                ProtectionDomain domain, byte[] original) {
            if (!TARGET.equals(name) || loader != NativeLobbyRefresh.class.getClassLoader()) {
                return null;
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            boolean[] replaced = {false};
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String desc,
                                                 String signature, String[] exceptions) {
                    MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                    if (gyllirServices && OfficialServices.isBlocked(method, desc)) {
                        return new MethodVisitor(Opcodes.ASM9, null) {
                            @Override
                            public void visitEnd() {
                                target.visitCode();
                                OfficialServices.emitDefault(target, desc);
                                target.visitMaxs(1, 1);
                                target.visitEnd();
                            }
                        };
                    }
                    if (!"a".equals(method) || !CALLBACK.equals(desc) || (access & Opcodes.ACC_STATIC) == 0) {
                        return target;
                    }
                    target.visitCode();
                    target.visitVarInsn(Opcodes.ALOAD, 0);
                    target.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "com/corematch/rwmodinjector/NativeLobbyRefresh", "intercept", CALLBACK, false);
                    target.visitInsn(Opcodes.RETURN);
                    target.visitMaxs(1, 1);
                    target.visitEnd();
                    replaced[0] = true;
                    return null;
                }
            }, 0);
            if (!replaced[0]) {
                return null;
            }
            byte[] transformed = writer.toByteArray();
            installed = true;
            return transformed;
        }
    }
}
