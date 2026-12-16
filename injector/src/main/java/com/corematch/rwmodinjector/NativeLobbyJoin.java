package com.corematch.rwmodinjector;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.Socket;
import java.security.ProtectionDomain;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Keeps the original confirmation and worker, diverting only an Arena-row selection. */
public final class NativeLobbyJoin {
    private static final String ROOT = "com/corrodinggames/librocket/scripts/Root";
    private static final String NETWORK = "com/corrodinggames/rts/gameFramework/j/";
    private static final String ADAPTER = "com/corematch/rwmodinjector/NativeLobbyJoin";
    private static final String DIAL = "(Ljava/lang/String;Z)Ljava/net/Socket;";
    private static final String TOKEN_PREFIX = "arena-join-";
    private static volatile NativeLobbyJoin active;

    interface Connector {
        Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row row) throws IOException;
    }

    private final Connector connector;
    private final MethodHandle stockAddress;
    private final MethodHandle stockConnect;
    private final AtomicReference<Confirmation> pending = new AtomicReference<Confirmation>();

    private NativeLobbyJoin(ClassLoader loader, Connector connector) throws ReflectiveOperationException {
        this.connector = connector;
        Class<?> row = load(NETWORK + "g", loader);
        Class<?> network = load(NETWORK + "ad", loader);
        stockAddress = MethodHandles.publicLookup().findVirtual(row, "e", MethodType.methodType(String.class))
                .asType(MethodType.methodType(String.class, Object.class));
        stockConnect = MethodHandles.publicLookup().findStatic(network, "b",
                MethodType.methodType(Socket.class, String.class, boolean.class));
    }

    static synchronized void install(Instrumentation inst, Connector connector)
            throws IOException, ReflectiveOperationException {
        if (active != null) {
            throw new IOException("Arena join hook already installed");
        }
        ClassLoader loader = NativeLobbyJoin.class.getClassLoader();
        JoinHook hook = new JoinHook(loader);
        inst.addTransformer(hook);
        try {
            load(ROOT, loader);
            load(NETWORK + "an", loader);
            if (!hook.popup || !hook.worker) {
                throw new IOException("Arena join hook unavailable for this game build");
            }
            active = new NativeLobbyJoin(loader, connector);
        } finally {
            inst.removeTransformer(hook);
        }
    }

    public static String address(Object row) throws Throwable {
        NativeLobbyJoin adapter = active;
        NativeLobbyRows.Selection selection = NativeLobbyRefresh.select(row);
        if (selection == null) {
            return (String) adapter.stockAddress.invokeExact(row);
        }
        Confirmation confirmation = new Confirmation(selection);
        adapter.pending.set(confirmation);
        return confirmation.address;
    }

    public static Socket connect(String address, boolean udp) throws Throwable {
        NativeLobbyJoin adapter = active;
        if (address == null || !address.startsWith(TOKEN_PREFIX) || address.length() != TOKEN_PREFIX.length() + 36
                || address.indexOf('.') >= 0 || address.indexOf(':') >= 0) {
            return (Socket) adapter.stockConnect.invokeExact(address, udp);
        }
        Confirmation confirmation = adapter.pending.get();
        if (udp || confirmation == null || !confirmation.address.equals(address)
                || !adapter.pending.compareAndSet(confirmation, null) || !confirmation.selection.isCurrent()) {
            throw new IOException("Arena lobby selection expired. Refresh and try again.");
        }
        try {
            return adapter.connector.connect(confirmation.selection.snapshot, confirmation.selection.row);
        } catch (IOException e) {
            throw new IOException("Arena connection failed. Return to Arena to check your session.");
        }
    }

    private static Class<?> load(String name, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(name.replace('/', '.'), false, loader);
    }

    private static final class Confirmation {
        final String address = TOKEN_PREFIX + UUID.randomUUID();
        final NativeLobbyRows.Selection selection;

        Confirmation(NativeLobbyRows.Selection selection) {
            this.selection = selection;
        }
    }

    private static final class JoinHook implements ClassFileTransformer {
        private final ClassLoader expected;
        volatile boolean popup;
        volatile boolean worker;

        JoinHook(ClassLoader expected) {
            this.expected = expected;
        }

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain,
                                byte[] original) {
            boolean root = ROOT.equals(name);
            if (loader != expected || (!root && !(NETWORK + "an").equals(name))) {
                return null;
            }
            int[] replacements = {0};
            ClassWriter writer = new ClassWriter(0);
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String desc, String signature,
                                                 String[] exceptions) {
                    MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                    boolean match = root ? "clickedServer".equals(method) && "(Ljava/lang/String;)V".equals(desc)
                            : "run".equals(method) && "()V".equals(desc);
                    if (!match) {
                        return target;
                    }
                    return new MethodVisitor(Opcodes.ASM9, target) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String called, String descriptor,
                                                    boolean itf) {
                            if (root && opcode == Opcodes.INVOKEVIRTUAL && (NETWORK + "g").equals(owner)
                                    && "e".equals(called) && "()Ljava/lang/String;".equals(descriptor)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "address",
                                        "(Ljava/lang/Object;)Ljava/lang/String;", false);
                            } else if (!root && opcode == Opcodes.INVOKESTATIC && (NETWORK + "ad").equals(owner)
                                    && "b".equals(called) && DIAL.equals(descriptor)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "connect", DIAL, false);
                            } else {
                                super.visitMethodInsn(opcode, owner, called, descriptor, itf);
                                return;
                            }
                            replacements[0]++;
                        }
                    };
                }
            }, 0);
            if (replacements[0] != 1) {
                return null;
            }
            byte[] transformed = writer.toByteArray();
            if (root) {
                popup = true;
            } else {
                worker = true;
            }
            return transformed;
        }
    }
}
