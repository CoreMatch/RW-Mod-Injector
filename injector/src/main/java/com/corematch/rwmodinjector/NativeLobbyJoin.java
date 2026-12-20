package com.corematch.rwmodinjector;

import com.corrodinggames.rts.gameFramework.l;
import com.corrodinggames.librocket.scripts.ScriptEngine;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.Socket;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Reuses the native join UI and worker for managed rows, lobby codes and transfers. */
public final class NativeLobbyJoin {
    private static final String ROOT = "com/corrodinggames/librocket/scripts/Root";
    private static final String NETWORK = "com/corrodinggames/rts/gameFramework/j/";
    private static final String ADAPTER = "com/corematch/rwmodinjector/NativeLobbyJoin";
    private static final String SETTINGS = "com/corrodinggames/rts/gameFramework/SettingsEngine";
    private static final String DIAL = "(Ljava/lang/String;Z)Ljava/net/Socket;";
    private static final String REDIRECT = "(Ljava/util/ArrayList;Z)V";
    private static final String SEND = "(L" + NETWORK + "c;L" + NETWORK + "au;)V";
    private static final String TOKEN_PREFIX = "arena-join-";
    private static volatile NativeLobbyJoin active;

    interface Connector {
        Socket connect(LobbySnapshot snapshot, LobbySnapshot.Row row) throws IOException;

        default boolean usesGyllirCodes() {
            return false;
        }

        default Socket connectCode(String code) throws IOException {
            throw new IOException("Lobby codes are unavailable.");
        }

        default boolean revalidatesExpiredSelection() {
            return false;
        }

        default Socket transfer(Socket source, String host, int port) throws IOException {
            throw new IOException("Arena transfer is unavailable");
        }

        default Socket reconnect(Socket source) throws IOException {
            throw new IOException("Return to the Arena lobby list to reconnect.");
        }

        default String connectionFailure() {
            return "Arena connection failed. Return to Arena to check your session.";
        }

        default boolean canTransfer() {
            return true;
        }

        default boolean registerIdentity(Socket socket, String identity) {
            return true;
        }

        default String routeQuery() {
            return null;
        }
    }

    private final Connector connector;
    private final MethodHandle stockAddress;
    private final MethodHandle stockConnect;
    private final MethodHandle stockReconnect;
    private final MethodHandle stockSend;
    private final Field packetSource;
    private final Field packetBody;
    private final Field sourceSocket;
    private final Field currentSocket;
    private final Field joining;
    private final Field routeSelector;
    private final Field gameNetwork;
    private final Field lastAddress;
    private final AtomicReference<Confirmation> pending = new AtomicReference<Confirmation>();
    private final AtomicReference<Transfer> transfer = new AtomicReference<Transfer>();
    private final AtomicReference<Retry> retry = new AtomicReference<Retry>();

    private NativeLobbyJoin(ClassLoader loader, Connector connector) throws ReflectiveOperationException {
        this.connector = connector;
        Class<?> row = load(NETWORK + "g", loader);
        Class<?> network = load(NETWORK + "ad", loader);
        stockAddress = MethodHandles.publicLookup().findVirtual(row, "e", MethodType.methodType(String.class))
                .asType(MethodType.methodType(String.class, Object.class));
        stockConnect = MethodHandles.publicLookup().findStatic(network, "b",
                MethodType.methodType(Socket.class, String.class, boolean.class));
        stockReconnect = MethodHandles.publicLookup().findVirtual(network, "a",
                MethodType.methodType(void.class, ArrayList.class, boolean.class))
                .asType(MethodType.methodType(void.class, Object.class, ArrayList.class, boolean.class));
        Class<?> connection = load(NETWORK + "c", loader);
        Class<?> packet = load(NETWORK + "au", loader);
        stockSend = MethodHandles.publicLookup().findVirtual(network, "a",
                MethodType.methodType(void.class, connection, packet))
                .asType(MethodType.methodType(void.class, Object.class, Object.class, Object.class));
        packetSource = packet.getField("a");
        packetBody = packet.getField("c");
        sourceSocket = connection.getField("d");
        currentSocket = network.getField("bv");
        joining = network.getDeclaredField("bF");
        joining.setAccessible(true);
        routeSelector = network.getField("L");
        gameNetwork = l.class.getField("bX");
        lastAddress = load(SETTINGS, loader).getField("lastNetworkIP");
    }

    static synchronized void install(Instrumentation inst, Connector connector)
            throws IOException, ReflectiveOperationException {
        if (active != null) {
            throw new IOException("Arena join hook already installed");
        }
        ClassLoader loader = NativeLobbyJoin.class.getClassLoader();
        JoinHook hook = new JoinHook(loader);
        inst.addTransformer(hook, true);
        try {
            Class<?> root = load(ROOT, loader);
            Class<?> worker = load(NETWORK + "an", loader);
            Class<?> network = load(NETWORK + "ad", loader);
            if (!hook.popup || !hook.worker || !hook.reconnect || !hook.manualReconnect || !hook.register) {
                for (Class<?> target : new Class<?>[]{root, worker, network}) {
                    if (inst.isModifiableClass(target)) {
                        try {
                            inst.retransformClasses(target);
                        } catch (java.lang.instrument.UnmodifiableClassException e) {
                            throw new IOException("Arena join hook class is not modifiable", e);
                        }
                    }
                }
            }
            if (!hook.popup || !hook.worker || !hook.reconnect || !hook.manualReconnect || !hook.register) {
                throw new IOException("Arena join hook unavailable for this game build");
            }
            active = new NativeLobbyJoin(loader, connector);
        } catch (IOException | RuntimeException e) {
            inst.removeTransformer(hook);
            throw e;
        }
    }

    public static String address(Object row) throws Throwable {
        NativeLobbyJoin adapter = active;
        adapter.retry.set(null);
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
            adapter.retry.set(null);
            if (adapter.connector.usesGyllirCodes() && address != null) {
                String code = lobbyCode(address);
                if (code != null) {
                    adapter.pending.set(null);
                    try {
                        Object network = adapter.gameNetwork.get(l.B());
                        Socket socket = adapter.connector.connectCode(code);
                        adapter.routeSelector.set(network, adapter.connector.routeQuery());
                        return socket;
                    } catch (IOException e) {
                        throw new IOException(Localized.message("invitation.unavailable"));
                    }
                }
                if (looksLikeMalformedCode(address)) {
                    throw new IOException(Localized.message("invitation.unavailable"));
                }
                if (stockLookup(address)) {
                    throw new IOException(Localized.message("invitation.unavailable"));
                }
            }
            return (Socket) adapter.stockConnect.invokeExact(address, udp);
        }
        Retry retry = adapter.retry.get();
        if (!udp && retry != null && retry.address.equals(address) && adapter.retry.compareAndSet(retry, null)) {
            Object network = adapter.gameNetwork.get(l.B());
            if (!adapter.canRetry(network, retry.source)) {
                throw new IOException("Arena retry is no longer current");
            }
            Socket socket = retry.dial.connect();
            adapter.routeSelector.set(network, adapter.connector.routeQuery());
            return socket;
        }
        Confirmation confirmation = adapter.pending.get();
        Transfer redirect = adapter.transfer.get();
        if (!udp && redirect != null && redirect.address.equals(address)
                && redirect.started.compareAndSet(false, true)) {
            try {
                return adapter.follow(redirect);
            } finally {
                adapter.transfer.compareAndSet(redirect, null);
            }
        }
        if (confirmation == null || (udp && !confirmation.selection.row.normal) || !confirmation.address.equals(address)
                || !adapter.pending.compareAndSet(confirmation, null)
                || !confirmation.selection.isCurrent(adapter.connector.revalidatesExpiredSelection())) {
            throw new IOException(Localized.message("invitation.unavailable"));
        }
        try {
            Object network = adapter.gameNetwork.get(l.B());
            Socket socket = adapter.connector.connect(confirmation.selection.snapshot, confirmation.selection.row);
            adapter.routeSelector.set(network, adapter.connector.routeQuery());
            return socket;
        } catch (IOException e) {
            throw new IOException(adapter.connector.connectionFailure());
        }
    }

    public static String prepareDirectAddress(String address) {
        if (!active.connector.usesGyllirCodes()) {
            return address.trim();
        }
        String trimmed = trimCodeWhitespace(address);
        if (trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0 || trimmed.startsWith(TOKEN_PREFIX)) {
            return "get|";
        }
        return trimmed;
    }

    public static void saveDirectAddress(Object settings, String address) throws IllegalAccessException {
        if (!active.connector.usesGyllirCodes() || (lobbyCode(address) == null && !stockLookup(address))) {
            active.lastAddress.set(settings, address);
        }
    }

    public static String describeAddress(String address) {
        if (active.connector.usesGyllirCodes() && address != null
                && (lobbyCode(address) != null || stockLookup(address) || address.startsWith(TOKEN_PREFIX))) {
            return "[Gyllir]";
        }
        return address;
    }

    static String lobbyCode(String address) {
        String trimmed = trimCodeWhitespace(address);
        return trimmed.matches("[A-Za-z][0-9]{4}") ? trimmed.toUpperCase(Locale.ROOT) : null;
    }

    static boolean looksLikeMalformedCode(String address) {
        if (address == null) {
            return false;
        }
        String trimmed = trimCodeWhitespace(address);
        return trimmed.matches("[A-Za-z][0-9]{1,4}") || trimmed.matches("[0-9]{2,5}");
    }

    private static String trimCodeWhitespace(String address) {
        int start = 0;
        int end = address.length();
        while (start < end && codeWhitespace(address.charAt(start))) {
            start++;
        }
        while (start < end && codeWhitespace(address.charAt(end - 1))) {
            end--;
        }
        return address.substring(start, end);
    }

    private static boolean codeWhitespace(char c) {
        return (c >= 9 && c <= 13) || c == 0x85 || Character.isSpaceChar(c);
    }

    static boolean stockLookup(String address) {
        String raw = address.trim();
        if (raw.startsWith("[TCP]")) {
            raw = raw.substring(5);
        }
        int hostEnd = raw.indexOf(':');
        int slash = raw.indexOf('/');
        if (hostEnd < 0 || (slash >= 0 && slash < hostEnd)) {
            hostEnd = slash;
        }
        String host = (hostEnd < 0 ? raw : raw.substring(0, hostEnd)).toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return raw.startsWith("get|") || host.endsWith(".relay") || host.equals("corrodinggames.com")
                || host.endsWith(".corrodinggames.com")
                || (raw.length() > 4 && raw.indexOf(':') < 0 && raw.indexOf('.') < 0 && raw.indexOf('/') < 0
                    && raw.indexOf('\\') < 0 && !"localhost".equals(raw));
    }

    static Socket connectNormal(LobbySnapshot.Row row) throws IOException {
        return connectNormal(row.host, row.port);
    }

    static Socket connectNormal(String host, int port) throws IOException {
        String address = host + ":" + port;
        try {
            // The published game ingress is TCP, regardless of the local UDP preference.
            return (Socket) active.stockConnect.invokeExact(address, true);
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IOException("Native connection failed", e);
        }
    }

    interface RetryDial {
        Socket connect() throws IOException;
    }

    static void retry(Socket source, RetryDial dial) {
        ScriptEngine ui = ScriptEngine.getInstance();
        if (ui == null) {
            return;
        }
        NativeLobbyJoin adapter = active;
        ui.addRunnableToQueue(() -> {
            try {
                Object network = adapter.gameNetwork.get(l.B());
                if (!adapter.canRetry(network, source)) {
                    return;
                }
                Retry request = new Retry(source, dial);
                adapter.retry.set(request);
                ui.getRootNoCheck().joinServer(request.address);
            } catch (ReflectiveOperationException ignored) {
                // The game state is unavailable; require a new selection.
            }
        });
    }

    private boolean canRetry(Object network, Socket source) throws IllegalAccessException {
        Object socket = currentSocket.get(network);
        return source.isClosed() && (socket == null || socket == source)
                && joining.get(network) == null && pending.get() == null && transfer.get() == null;
    }

    private static final class Retry {
        final String address = TOKEN_PREFIX + UUID.randomUUID();
        final Socket source;
        final RetryDial dial;

        Retry(Socket source, RetryDial dial) {
            this.source = source;
            this.dial = dial;
        }
    }

    public static void reconnect(Object network, ArrayList<?> addresses, boolean debug, Object packet) throws Throwable {
        NativeLobbyJoin adapter = active;
        Socket current = (Socket) adapter.currentSocket.get(network);
        Object sender = adapter.packetSource.get(packet);
        Socket source = sender == null ? null : (Socket) adapter.sourceSocket.get(sender);
        if (!(current instanceof SSLSocket) && !(source instanceof SSLSocket)) {
            adapter.stockReconnect.invokeExact(network, addresses, debug);
            return;
        }
        if (current != source || !(source instanceof SSLSocket) || adapter.joining.get(network) != null
                || !adapter.connector.canTransfer()) {
            return;
        }
        Transfer redirect = new Transfer(network, source, !debug && addresses.size() == 1
                && addresses.get(0) instanceof String ? (String) addresses.get(0) : null);
        if (!adapter.transfer.compareAndSet(null, redirect)) {
            return;
        }
        try {
            adapter.stockReconnect.invokeExact(network,
                    new ArrayList<String>(Collections.singletonList(redirect.address)), true);
        } catch (Throwable failure) {
            adapter.transfer.compareAndSet(redirect, null);
            throw failure;
        }
    }

    static boolean transferring(Socket source) {
        NativeLobbyJoin adapter = active;
        Transfer redirect = adapter == null ? null : adapter.transfer.get();
        return redirect != null && redirect.source == source;
    }

    public static Socket manualReconnect(String address, boolean udp, Socket previous) throws Throwable {
        if (previous instanceof SSLSocket) {
            if (udp) {
                throw new IOException("An online reconnect requires TLS.");
            }
            return active.connector.reconnect(previous);
        }
        return connect(address, udp);
    }

    public static void register(Object network, Object connection, Object packet) throws Throwable {
        NativeLobbyJoin adapter = active;
        Socket socket = connection == null ? null : (Socket) adapter.sourceSocket.get(connection);
        if (socket instanceof SSLSocket) {
            try {
                String identity = registrationIdentity((byte[]) adapter.packetBody.get(packet));
                if (!adapter.connector.registerIdentity(socket, identity)) {
                    socket.close();
                    return;
                }
            } catch (IOException invalid) {
                socket.close();
                return;
            }
        }
        adapter.stockSend.invokeExact(network, connection, packet);
        adapter.routeSelector.set(network, null);
    }

    static String registrationIdentity(byte[] body) throws IOException {
        if (body == null || body.length > 4096) {
            throw new IOException("Invalid native Arena registration");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(body));
        in.readUTF();
        in.readInt();
        in.readInt();
        in.readInt();
        in.readUTF();
        if (in.readBoolean()) {
            in.readUTF();
        }
        in.readUTF();
        String identity = in.readUTF();
        if (identity.isEmpty() || identity.length() > 128) {
            throw new IOException("Invalid native Arena identity");
        }
        return identity;
    }

    private Socket follow(Transfer redirect) throws IOException, IllegalAccessException {
        // The packet handler is synchronized and publishes the stock worker
        // before releasing this monitor. Its completion needs that reference.
        synchronized (redirect.network) {
            if (currentSocket.get(redirect.network) != redirect.source) {
                throw new IOException("Arena transfer is no longer current.");
            }
        }
        try {
            TransferTarget target = TransferTarget.parse(redirect.target);
            Socket socket = connector.transfer(redirect.source, target.host, target.port);
            routeSelector.set(redirect.network, target.selector);
            return socket;
        } catch (IOException e) {
            throw new IOException("Arena transfer failed. " + Localized.message("invitation.recovery"));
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

    private static final class Transfer {
        final String address = TOKEN_PREFIX + UUID.randomUUID();
        final Object network;
        final Socket source;
        final String target;
        final AtomicBoolean started = new AtomicBoolean();

        Transfer(Object network, Socket source, String target) {
            this.network = network;
            this.source = source;
            this.target = target;
        }
    }

    static final class TransferTarget {
        final String host;
        final int port;
        final String selector;

        private TransferTarget(String host, int port, String selector) {
            this.host = host;
            this.port = port;
            this.selector = selector;
        }

        static TransferTarget parse(String target) throws IOException {
            if (target == null || target.length() > 300) {
                throw new IOException("invalid Arena transfer");
            }
            int colon = target.indexOf(':');
            int slash = target.indexOf('/');
            if (colon <= 0 || (slash >= 0 && slash <= colon)) {
                throw new IOException("invalid Arena transfer");
            }
            String host = target.substring(0, colon);
            LaunchChannel.requireHost(host);
            String port = target.substring(colon + 1, slash < 0 ? target.length() : slash);
            String selector = slash < 0 ? null : target.substring(slash + 1);
            if (!port.matches("[1-9][0-9]{0,4}") || (selector != null
                    && !selector.matches("~hosted~[A-Z2-7]{26}|~goto~[A-Za-z0-9_-]{1,128}"))) {
                throw new IOException("invalid Arena transfer");
            }
            int destinationPort = Integer.parseInt(port);
            LaunchChannel.requirePort((long) destinationPort);
            return new TransferTarget(host, destinationPort, selector);
        }
    }

    private static final class JoinHook implements ClassFileTransformer {
        private final ClassLoader expected;
        volatile boolean popup;
        volatile boolean worker;
        volatile boolean reconnect;
        volatile boolean manualReconnect;
        volatile boolean register;

        JoinHook(ClassLoader expected) {
            this.expected = expected;
        }

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain,
                                byte[] original) {
            boolean root = ROOT.equals(name);
            boolean network = (NETWORK + "ad").equals(name);
            if (loader != expected || (!root && !network && !(NETWORK + "an").equals(name))) {
                return null;
            }
            int[] replacements = {0, 0, 0, 0, 0, 0};
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String desc, String signature,
                                                 String[] exceptions) {
                    MethodVisitor target = super.visitMethod(access, method, desc, signature, exceptions);
                    boolean redirect = network && "c".equals(method) && ("(L" + NETWORK + "au;)V").equals(desc);
                    boolean manual = network && "V".equals(method) && "()Z".equals(desc);
                    boolean registration = network && "h".equals(method) && ("(L" + NETWORK + "c;)V").equals(desc);
                    boolean direct = root && "joinServerFromPopup".equals(method) && "(Ljava/lang/String;)V".equals(desc);
                    boolean logAddress = root && "joinServer".equals(method) && "(Ljava/lang/String;)V".equals(desc);
                    boolean match = root ? direct || logAddress
                            || ("clickedServer".equals(method) && "(Ljava/lang/String;)V".equals(desc))
                            : network ? redirect || manual || registration : "run".equals(method) && "()V".equals(desc);
                    if (!match) {
                        return target;
                    }
                    return new MethodVisitor(Opcodes.ASM9, target) {
                        // The game's frames drop the packet argument before dispatch.
                        private static final int PACKET = 64;

                        @Override
                        public void visitCode() {
                            super.visitCode();
                            if (redirect) {
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitVarInsn(Opcodes.ASTORE, PACKET);
                            }
                        }

                        @Override
                        public void visitFrame(int type, int count, Object[] locals, int stackCount, Object[] stack) {
                            if (redirect) {
                                int slots = count;
                                for (int i = 0; i < count; i++) {
                                    if (locals[i] == Opcodes.LONG || locals[i] == Opcodes.DOUBLE) {
                                        slots++;
                                    }
                                }
                                Object[] retained = new Object[count + PACKET - slots + 1];
                                System.arraycopy(locals, 0, retained, 0, count);
                                java.util.Arrays.fill(retained, count, retained.length - 1, Opcodes.TOP);
                                retained[retained.length - 1] = NETWORK + "au";
                                super.visitFrame(type, retained.length, retained, stackCount, stack);
                            } else {
                                super.visitFrame(type, count, locals, stackCount, stack);
                            }
                        }

                        @Override
                        public void visitMaxs(int stack, int locals) {
                            if (redirect && locals > PACKET) {
                                throw new IllegalStateException("Unexpected reconnect packet locals");
                            }
                            super.visitMaxs(stack, locals);
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String field, String descriptor) {
                            if (direct && opcode == Opcodes.PUTFIELD && SETTINGS.equals(owner)
                                    && "lastNetworkIP".equals(field) && "Ljava/lang/String;".equals(descriptor)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "saveDirectAddress",
                                        "(Ljava/lang/Object;Ljava/lang/String;)V", false);
                                replacements[3]++;
                                return;
                            }
                            super.visitFieldInsn(opcode, owner, field, descriptor);
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String owner, String called, String descriptor,
                                                    boolean itf) {
                            if (direct && opcode == Opcodes.INVOKEVIRTUAL && "java/lang/String".equals(owner)
                                    && "trim".equals(called) && "()Ljava/lang/String;".equals(descriptor)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "prepareDirectAddress",
                                        "(Ljava/lang/String;)Ljava/lang/String;", false);
                                replacements[4]++;
                                return;
                            }
                            if (logAddress && opcode == Opcodes.INVOKEVIRTUAL && "java/lang/StringBuilder".equals(owner)
                                    && "append".equals(called) && "(Ljava/lang/String;)Ljava/lang/StringBuilder;".equals(descriptor)) {
                                // The first append writes the log label and the second writes the address.
                                if (++replacements[5] == 2) {
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "describeAddress",
                                            "(Ljava/lang/String;)Ljava/lang/String;", false);
                                }
                            }
                            if (registration && opcode == Opcodes.INVOKEVIRTUAL && (NETWORK + "ad").equals(owner)
                                    && "a".equals(called) && SEND.equals(descriptor)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "register",
                                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", false);
                                replacements[2]++;
                                return;
                            }
                            if (root && opcode == Opcodes.INVOKEVIRTUAL && (NETWORK + "g").equals(owner)
                                    && "e".equals(called) && "()Ljava/lang/String;".equals(descriptor)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "address",
                                        "(Ljava/lang/Object;)Ljava/lang/String;", false);
                            } else if (redirect && opcode == Opcodes.INVOKEVIRTUAL && (NETWORK + "ad").equals(owner)
                                    && "a".equals(called) && REDIRECT.equals(descriptor)) {
                                super.visitVarInsn(Opcodes.ALOAD, PACKET);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "reconnect",
                                        "(Ljava/lang/Object;Ljava/util/ArrayList;ZLjava/lang/Object;)V", false);
                            } else if (!root && (!network || manual) && opcode == Opcodes.INVOKESTATIC
                                    && (NETWORK + "ad").equals(owner)
                                    && "b".equals(called) && DIAL.equals(descriptor)) {
                                if (manual) {
                                    super.visitVarInsn(Opcodes.ALOAD, 1);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "manualReconnect",
                                            "(Ljava/lang/String;ZLjava/net/Socket;)Ljava/net/Socket;", false);
                                    replacements[1]++;
                                    return;
                                }
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, ADAPTER, "connect", DIAL, false);
                            } else {
                                super.visitMethodInsn(opcode, owner, called, descriptor, itf);
                                return;
                            }
                            replacements[0]++;
                        }
                    };
                }
            }, ClassReader.EXPAND_FRAMES);
            if (replacements[0] != 1 || (network && (replacements[1] != 1 || replacements[2] != 1))
                    || (root && (replacements[3] != 1 || replacements[4] != 1 || replacements[5] != 2))) {
                return null;
            }
            byte[] transformed = writer.toByteArray();
            if (root) {
                popup = true;
            } else if (network) {
                reconnect = true;
                manualReconnect = true;
                register = true;
            } else {
                worker = true;
            }
            return transformed;
        }
    }
}
