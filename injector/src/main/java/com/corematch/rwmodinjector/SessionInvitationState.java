package com.corematch.rwmodinjector;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.net.Socket;
import java.security.ProtectionDomain;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Client state machine and native upper-right line for session_invitation_state_v1. */
public final class SessionInvitationState {
    private static final int PACKET_TYPE = 3998;
    private static final int MAX_BYTES = 1024;
    private static final Pattern DESTINATION = Pattern.compile("^[A-Z2-7]{26}$");
    private static final Pattern CODE = Pattern.compile("^[A-Z][0-9]{4}$");
    private static final String NETWORK_CLASS = "com.corrodinggames.rts.gameFramework.j.ad";
    private static final String MULTIPLAYER_CLASS = "com.corrodinggames.librocket.scripts.Multiplayer";
    private static final String CONNECTION_CLASS = "com/corrodinggames/rts/gameFramework/j/c";

    private static final Object LOCK = new Object();
    private static Socket boundSocket;
    private static String boundNonce;
    private static String boundDestination;
    private static String boundGeneration;
    private static long lastRevision;
    private static Active active;

    private SessionInvitationState() {
    }

    private static final class Active {
        final String code;
        final long deadlineNanos;

        Active(String code, long deadlineNanos) {
            this.code = code;
            this.deadlineNanos = deadlineNanos;
        }
    }

    static void install(Instrumentation instrumentation) throws Exception {
        InvitationHook hook = new InvitationHook();
        instrumentation.addTransformer(hook, true);
        ClassLoader loader = SessionInvitationState.class.getClassLoader();
        Class<?> network = Class.forName(NETWORK_CLASS, false, loader);
        Class<?> multiplayer = Class.forName(MULTIPLAYER_CLASS, false, loader);
        Class<?> connection = Class.forName(CONNECTION_CLASS.replace('/', '.'), false, loader);
        if (!hook.packetHook || !hook.uiHook) {
            for (Class<?> target : new Class<?>[]{network, multiplayer}) {
                if (instrumentation.isModifiableClass(target)) {
                    instrumentation.retransformClasses(target);
                }
            }
        }
        if (!hook.disconnectHook && instrumentation.isModifiableClass(connection)) {
            instrumentation.retransformClasses(connection);
        }
        if (!hook.packetHook || !hook.uiHook || !hook.disconnectHook) {
            instrumentation.removeTransformer(hook);
            throw new java.io.IOException("Gyllir invitation hooks are unavailable for this game build");
        }
    }

    static void clear() {
        synchronized (LOCK) {
            boundSocket = null;
            boundNonce = null;
            boundDestination = null;
            boundGeneration = null;
            lastRevision = 0;
            active = null;
        }
    }

    /**
     * Called when the game handles a remote disconnect on a connection. The
     * invitation extension owns the room prompt and upper-right code, so a
     * lost server connection must cancel them and present the localized
     * recovery message instead of leaving stale room UI behind.
     */
    public static void onRemoteDisconnect(Object connection) {
        Socket source = socketOf(connection);
        if (source == null) {
            return;
        }
        boolean owned;
        synchronized (LOCK) {
            owned = boundSocket != null && boundSocket == source;
        }
        if (!owned) {
            return;
        }
        clear();
        scheduleRecovery();
    }

    private static Socket socketOf(Object connection) {
        if (connection == null) {
            return null;
        }
        try {
            Field socket = findField(connection.getClass(), "d");
            socket.setAccessible(true);
            Object value = socket.get(connection);
            return value instanceof Socket ? (Socket) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void scheduleRecovery() {
        try {
            ClassLoader loader = SessionInvitationState.class.getClassLoader();
            Class<?> engineClass = Class.forName("com.corrodinggames.librocket.scripts.ScriptEngine", false, loader);
            Object engine = engineClass.getMethod("getInstance").invoke(null);
            if (engine == null) {
                return;
            }
            engineClass.getMethod("addRunnableToQueue", Runnable.class).invoke(engine,
                    (Runnable) () -> showRecovery(engine));
        } catch (Throwable ignored) {
            // The native game still reports the disconnect if the UI is unavailable.
        }
    }

    private static void showRecovery(Object engine) {
        try {
            Object root = engine.getClass().getMethod("getRoot").invoke(engine);
            if (root == null) {
                return;
            }
            Object popup = root.getClass().getMethod("getAlertOrPopup").invoke(root);
            String html = "";
            if (popup != null) {
                Object value = popup.getClass().getMethod("getInnerRML").invoke(popup);
                html = value instanceof String ? (String) value : "";
            }
            String lower = html.toLowerCase(Locale.ROOT);
            boolean login = lower.contains("login") || lower.contains("sign in")
                    || lower.contains("password") || lower.contains("email")
                    || lower.contains("登录") || lower.contains("密码") || lower.contains("邮箱");
            boolean roomPrompt = popup != null && !login && (html.contains("Server Question")
                    || html.contains("Direct Join") || lower.contains("invitation code")
                    || html.contains("邀请码") || lower.contains("create a room"));
            if (roomPrompt) {
                root.getClass().getMethod("closePopupOnly").invoke(root);
            }
            Object multiplayer = root.getClass().getField("multiplayer").get(root);
            if (multiplayer != null) {
                try {
                    multiplayer.getClass().getMethod("refreshUI").invoke(multiplayer);
                } catch (Throwable ignored) {
                    // The screen may already be leaving the battleroom.
                }
            }
            if (popup == null || roomPrompt) {
                root.getClass().getMethod("showAlert", String.class)
                        .invoke(root, Localized.message("invitation.recovery"));
            }
        } catch (Throwable ignored) {
            // Never let presentation failure affect disconnect handling.
        }
    }

    /** Called at the start of j.ad.c(au); consumes only the extension packet. */
    public static boolean intercept(Object packet) {
        if (packet == null) {
            return false;
        }
        try {
            Field typeField = packet.getClass().getField("b");
            if (typeField.getInt(packet) != PACKET_TYPE) {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
        try {
            Field bodyField = packet.getClass().getField("c");
            Field connectionField = packet.getClass().getField("a");
            byte[] body = (byte[]) bodyField.get(packet);
            Object connection = connectionField.get(packet);
            Socket source = null;
            if (connection != null) {
                Field socketField = connection.getClass().getField("d");
                Object value = socketField.get(connection);
                if (value instanceof Socket) {
                    source = (Socket) value;
                }
            }
            accept(body, source);
        } catch (Throwable failure) {
            clear();
        }
        return true;
    }

    private static void accept(byte[] body, Socket source) {
        Socket current = currentServerSocket();
        if (source == null || current == null || source != current || source.isClosed()) {
            clear();
            return;
        }
        if (body == null || body.length == 0 || body.length > MAX_BYTES
                || (body.length >= 3 && (body[0] & 0xff) == 0xef && (body[1] & 0xff) == 0xbb && (body[2] & 0xff) == 0xbf)) {
            clear();
            return;
        }
        Map<String, Object> message;
        try {
            message = Json.asObject(Json.parse(LaunchChannel.decodeUtf8(body)));
        } catch (Throwable invalid) {
            clear();
            return;
        }
        Set<String> allowed = new HashSet<String>();
        for (String key : new String[]{"v", "nonce", "destination", "generation", "revision", "state",
                "code", "lease_ms", "system_host"}) {
            allowed.add(key);
        }
        if (!allowed.containsAll(message.keySet())) {
            clear();
            return;
        }
        for (String required : new String[]{"v", "nonce", "destination", "generation", "revision", "state"}) {
            if (!message.containsKey(required)) {
                clear();
                return;
            }
        }
        try {
            long version = Json.asLong(message.get("v"));
            String nonce = Json.asString(message.get("nonce"));
            String destination = Json.asString(message.get("destination"));
            String generation = Json.asString(message.get("generation"));
            long revision = Json.asLong(message.get("revision"));
            String state = Json.asString(message.get("state"));
            if (version != 1 || !validNonce(nonce) || !DESTINATION.matcher(destination).matches()
                    || !validGeneration(generation) || revision < 1
                    || !("active".equals(state) || "cleared".equals(state))) {
                clear();
                return;
            }
            String code = "";
            long leaseMs = 0;
            if ("active".equals(state)) {
                if (!message.containsKey("code") || !message.containsKey("lease_ms")) {
                    clear();
                    return;
                }
                code = Json.asString(message.get("code"));
                leaseMs = Json.asLong(message.get("lease_ms"));
                if (!CODE.matcher(code).matches() || leaseMs < 1 || leaseMs > 600000) {
                    clear();
                    return;
                }
            } else if (message.containsKey("code") || message.containsKey("lease_ms")
                    || message.containsKey("system_host")) {
                clear();
                return;
            }
            if (message.containsKey("system_host") && !validSystemHost(message.get("system_host"))) {
                clear();
                return;
            }
            synchronized (LOCK) {
                if (boundSocket != source) {
                    boundSocket = source;
                    boundNonce = nonce;
                    boundDestination = destination;
                    boundGeneration = generation;
                    lastRevision = 0;
                    active = null;
                } else if (boundNonce == null) {
                    boundNonce = nonce;
                } else if (!boundNonce.equals(nonce)) {
                    active = null;
                    return;
                }
                if (boundDestination != null && (!boundDestination.equals(destination)
                        || !boundGeneration.equals(generation))) {
                    active = null;
                    return;
                }
                boundDestination = destination;
                boundGeneration = generation;
                if (revision <= lastRevision) {
                    return;
                }
                lastRevision = revision;
                if ("cleared".equals(state)) {
                    active = null;
                } else {
                    long now = System.nanoTime();
                    long duration = leaseMs * 1000000L;
                    long deadline = duration > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + duration;
                    active = new Active(code, deadline);
                }
            }
        } catch (Throwable invalid) {
            clear();
        }
    }

    private static boolean validSystemHost(Object value) {
        try {
            Map<String, Object> host = Json.asObject(value);
            Set<String> allowed = new HashSet<String>();
            for (String key : new String[]{"waiting_room", "native_row", "label"}) {
                allowed.add(key);
            }
            if (!allowed.containsAll(host.keySet()) || !host.containsKey("waiting_room")
                    || !host.containsKey("native_row")) {
                return false;
            }
            boolean waiting = Json.asBoolean(host.get("waiting_room"));
            boolean nativeRow = Json.asBoolean(host.get("native_row"));
            String label = host.containsKey("label") ? Json.asString(host.get("label")) : "";
            if (waiting && !nativeRow) {
                if (label.isEmpty() || label.length() > 64 || !printable(label)) {
                    return false;
                }
            } else if (!label.isEmpty() && (label.length() > 64 || !printable(label))) {
                return false;
            }
            return true;
        } catch (Throwable invalid) {
            return false;
        }
    }

    private static boolean validNonce(String nonce) {
        if (nonce.length() < 22 || nonce.length() > 128) {
            return false;
        }
        for (int i = 0; i < nonce.length(); i++) {
            char c = nonce.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    private static boolean validGeneration(String value) {
        if (value.isEmpty() || value.length() > 128) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean printable(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** Called after Multiplayer.refreshUI sets the native infoDiv text. */
    public static void apply(Object infoElement) {
        if (infoElement == null) {
            return;
        }
        String code;
        synchronized (LOCK) {
            Socket current = currentServerSocket();
            if (active == null) {
                return;
            }
            if (boundSocket == null || current == null || boundSocket != current || current.isClosed()
                    || System.nanoTime() >= active.deadlineNanos) {
                active = null;
                return;
            }
            code = active.code;
        }
        try {
            String line = Localized.message("invitation.display", code);
            java.lang.reflect.Method get = infoElement.getClass().getMethod("getInnerRML");
            java.lang.reflect.Method set = infoElement.getClass().getMethod("setInnerRML", String.class);
            Object current = get.invoke(infoElement);
            String html = current instanceof String ? (String) current : "";
            if (html.contains(line)) {
                return;
            }
            String escaped = escape(line);
            set.invoke(infoElement, html + "<br/>" + escaped);
        } catch (Throwable ignored) {
            // Presentation failure never affects the game session.
        }
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                default: out.append(c); break;
            }
        }
        return out.toString();
    }

    private static Socket currentServerSocket() {
        try {
            Class<?> gameClass = Class.forName("com.corrodinggames.rts.gameFramework.l", false,
                    SessionInvitationState.class.getClassLoader());
            Object game = gameClass.getMethod("B").invoke(null);
            if (game == null) {
                return null;
            }
            Field networkField = gameClass.getField("bX");
            Object network = networkField.get(game);
            if (network == null) {
                return null;
            }
            Field socketField = network.getClass().getField("bv");
            Object socket = socketField.get(network);
            return socket instanceof Socket ? (Socket) socket : null;
        } catch (Throwable unavailable) {
            return null;
        }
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

    private static final class InvitationHook implements ClassFileTransformer {
        volatile boolean packetHook;
        volatile boolean uiHook;
        volatile boolean disconnectHook;

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain,
                                byte[] original) {
            if (loader != SessionInvitationState.class.getClassLoader()) {
                return null;
            }
            if (NETWORK_CLASS.replace('.', '/').equals(name)) {
                return hookPacket(original);
            }
            if (MULTIPLAYER_CLASS.replace('.', '/').equals(name)) {
                return hookUi(original);
            }
            if (CONNECTION_CLASS.equals(name)) {
                return hookDisconnect(original);
            }
            return null;
        }

        private byte[] hookPacket(byte[] original) {
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            boolean[] replaced = {false};
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String desc, String signature,
                                                 String[] exceptions) {
                    MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                    if (!"c".equals(method) || !"(Lcom/corrodinggames/rts/gameFramework/j/au;)V".equals(desc)) {
                        return target;
                    }
                    replaced[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, target) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    "com/corematch/rwmodinjector/SessionInvitationState", "intercept",
                                    "(Ljava/lang/Object;)Z", false);
                            Label keep = new Label();
                            super.visitJumpInsn(Opcodes.IFEQ, keep);
                            super.visitInsn(Opcodes.RETURN);
                            super.visitLabel(keep);
                            // The reader expands frames, so the inserted target uses F_NEW as well.
                            super.visitFrame(Opcodes.F_NEW, 2,
                                    new Object[]{NETWORK_CLASS.replace('.', '/'),
                                            "com/corrodinggames/rts/gameFramework/j/au"}, 0, null);
                        }
                    };
                }
            }, ClassReader.EXPAND_FRAMES);
            if (!replaced[0]) {
                return null;
            }
            packetHook = true;
            return writer.toByteArray();
        }

        private byte[] hookDisconnect(byte[] original) {
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            boolean[] replaced = {false};
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String desc, String signature,
                                                 String[] exceptions) {
                    MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                    if (!"a".equals(method) || !"(ZZLjava/lang/String;)V".equals(desc)) {
                        return target;
                    }
                    replaced[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, target) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    "com/corematch/rwmodinjector/SessionInvitationState", "onRemoteDisconnect",
                                    "(Ljava/lang/Object;)V", false);
                        }
                    };
                }
            }, ClassReader.EXPAND_FRAMES);
            if (!replaced[0]) {
                return null;
            }
            disconnectHook = true;
            return writer.toByteArray();
        }

        private byte[] hookUi(byte[] original) {
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            boolean[] replaced = {false};
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String desc, String signature,
                                                 String[] exceptions) {
                    MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                    if (!"refreshUI".equals(method) || !"()V".equals(desc)) {
                        return target;
                    }
                    return new MethodVisitor(Opcodes.ASM9, target) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String called, String descriptor,
                                                    boolean itf) {
                            super.visitMethodInsn(opcode, owner, called, descriptor, itf);
                            if (opcode == Opcodes.INVOKEVIRTUAL && "com/Element".equals(owner)
                                    && "compareAndSetText".equals(called)
                                    && "(Ljava/lang/String;)V".equals(descriptor)) {
                                super.visitVarInsn(Opcodes.ALOAD, 2);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                        "com/corematch/rwmodinjector/SessionInvitationState", "apply",
                                        "(Ljava/lang/Object;)V", false);
                                replaced[0] = true;
                            }
                        }
                    };
                }
            }, ClassReader.EXPAND_FRAMES);
            if (!replaced[0]) {
                return null;
            }
            uiHook = true;
            return writer.toByteArray();
        }
    }
}
