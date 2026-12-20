package com.corematch.rwmodinjector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Per-installation, per-issuer and per-profile Rusted Warfare preferences.
 * The Original file is never modified. All online reads and writes are
 * redirected to the isolated file through the SettingsEngine hook.
 */
final class RwPreferences {
    private static final String SETTINGS_CLASS = "com/corrodinggames/rts/gameFramework/SettingsEngine";
    private static final String NETWORK_CLASS = "com/corrodinggames/rts/gameFramework/j/ad";
    private static final String MULTIPLAYER_CLASS = "com/corrodinggames/librocket/scripts/Multiplayer";
    private static final String HOOKS = "com/corematch/rwmodinjector/RwPreferences";
    private static final Pattern SECTION = Pattern.compile("^\\s*\\[([^\\]]*)\\]\\s*$");
    private static final Pattern ENTRY = Pattern.compile("^\\s*([^=:]*)(?:=|:)(.*)$");
    private static final String PLAYER_NAME = "lastNetworkPlayerName";
    private static final String CLIENT_ID = "networkClientId";
    private static final String MACHINE_KEY = "networkClientIdMachineKey";

    private static volatile RwPreferences active;
    private static boolean hooksInstalled;

    private final Path original;
    private final Path originalLexical;
    private final Path isolated;
    private final String name;
    private final String uuid;
    private final FileChannel lockChannel;
    private final FileLock lock;

    private RwPreferences(Path original, Path originalLexical, Path isolated, String name, String uuid,
                          FileChannel lockChannel, FileLock lock) {
        this.original = original;
        this.originalLexical = originalLexical;
        this.isolated = isolated;
        this.name = name;
        this.uuid = uuid;
        this.lockChannel = lockChannel;
        this.lock = lock;
    }

    static RwPreferences prepare(String issuer, String profileId, String canonicalName) throws IOException {
        if (!ProfileNames.validIssuer(issuer) || !ProfileNames.validProfileId(profileId)) {
            throw new IOException("Invalid online profile selection");
        }
        ProfileNames.require(canonicalName);
        return prepareAt(Paths.get(System.getProperty("user.dir", ".")), issuer, profileId, canonicalName);
    }

    static RwPreferences prepareAt(Path installation, String issuer, String profileId, String canonicalName)
            throws IOException {
        synchronized (RwPreferences.class) {
            if (active != null) {
                throw new IOException("Online preferences are already active in this process");
            }
            RwPreferences prepared = open(installation, issuer, profileId, canonicalName);
            active = prepared;
            return prepared;
        }
    }

    private static RwPreferences open(Path installation, String issuer, String profileId, String canonicalName)
            throws IOException {
        Path root = installation.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("Rusted Warfare installation directory is unavailable");
        }
        Path realRoot = root.toRealPath();
        Path original = realRoot.resolve("preferences.ini");
        Path originalLexical = root.resolve("preferences.ini");
        if (Files.isSymbolicLink(original) || Files.isSymbolicLink(originalLexical)) {
            throw new IOException("Original Rusted Warfare preferences must not be a symbolic link");
        }
        Path base = realRoot.resolve(".armorial-rw").resolve("profiles");
        Path dir = base.resolve(issuer).resolve(profileId);
        if (!dir.normalize().startsWith(realRoot)) {
            throw new IOException("Online preferences path escapes the installation");
        }
        createSafeDirectories(realRoot, dir);
        Path realDir = dir.toRealPath();
        if (!realDir.equals(dir) || !realDir.startsWith(realRoot)) {
            throw new IOException("Online preferences path is aliased");
        }
        Path isolated = realDir.resolve("preferences.ini");
        if (isolated.equals(original) || Files.isSymbolicLink(isolated)) {
            throw new IOException("Online preferences path aliases the Original profile");
        }
        if (Files.exists(isolated) && !isolated.toRealPath().equals(isolated)) {
            throw new IOException("Online preferences path aliases another profile");
        }
        FileChannel channel = null;
        FileLock lock = null;
        try {
            channel = FileChannel.open(realDir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) {
                throw new IOException("Another Rusted Warfare launch is already using this online profile");
            }
            String uuid = hyphenate(profileId);
            byte[] content;
            boolean sourceExists;
            if (Files.exists(isolated)) {
                content = Files.readAllBytes(isolated);
                sourceExists = true;
            } else if (Files.exists(original)) {
                content = Files.readAllBytes(original);
                sourceExists = true;
            } else {
                content = "[settings]\n[keys]\n".getBytes(StandardCharsets.UTF_8);
                sourceExists = false;
            }
            Document document = parse(content);
            boolean already = canonicalName.equals(document.playerName) && uuid.equals(document.clientId)
                    && document.playerName != null && document.clientId != null;
            if (!already) {
                document.set(PLAYER_NAME, escapeNative(canonicalName));
                document.set(CLIENT_ID, uuid);
                byte[] output = document.render();
                if (sourceExists && Files.exists(isolated)) {
                    backup(isolated, realDir);
                }
                writeAtomically(realDir, isolated, output, canonicalName, uuid);
            }
            return new RwPreferences(original, originalLexical, isolated, canonicalName, uuid, channel, lock);
        } catch (IOException | RuntimeException e) {
            if (lock != null) {
                try {
                    lock.release();
                } catch (IOException ignored) {
                    // Preserve the original failure.
                }
            }
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // Preserve the original failure.
                }
            }
            throw e;
        }
    }

    private static void createSafeDirectories(Path root, Path target) throws IOException {
        Path current = root;
        Path relative = root.relativize(target);
        for (Path part : relative) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Online preferences directory must not be a symbolic link");
            }
            if (Files.exists(current)) {
                if (!Files.isDirectory(current)) {
                    throw new IOException("Online preferences directory is blocked");
                }
            } else {
                Files.createDirectory(current);
            }
        }
    }

    private static void backup(Path isolated, Path dir) throws IOException {
        Path backup = dir.resolve("preferences.previous.ini");
        if (Files.isSymbolicLink(backup)) {
            throw new IOException("Online preferences backup path is aliased");
        }
        Files.copy(isolated, backup, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writeAtomically(Path dir, Path target, byte[] output,
                                        String canonicalName, String uuid) throws IOException {
        Path temp = Files.createTempFile(dir, ".preferences-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystems keep their default permissions.
            }
            Files.write(temp, output, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE);
            try {
                channel.force(true);
            } finally {
                channel.close();
            }
            Document staged = parse(Files.readAllBytes(temp));
            if (!canonicalName.equals(staged.playerName) || !uuid.equals(staged.clientId)) {
                throw new IOException("Staged online preferences failed verification");
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("Online preferences cannot be replaced atomically");
            }
            Document readBack = parse(Files.readAllBytes(target));
            if (!canonicalName.equals(readBack.playerName) || !uuid.equals(readBack.clientId)) {
                throw new IOException("Online preferences read-back verification failed");
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static String hyphenate(String compact) {
        return compact.substring(0, 8) + "-" + compact.substring(8, 12) + "-" + compact.substring(12, 16)
                + "-" + compact.substring(16, 20) + "-" + compact.substring(20);
    }

    static String escapeNative(String value) {
        return value.replace("\\", "\\\\").replace("\n", "\\n");
    }

    static String unescapeNative(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char next = value.charAt(i + 1);
                if (next == '\\') {
                    out.append('\\');
                    i++;
                    continue;
                }
                if (next == 'n') {
                    out.append('\n');
                    i++;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    static Document parse(byte[] bytes) throws IOException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Online preferences are not valid UTF-8");
        }
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        String[] rawLines = text.split("\n", -1);
        List<String> lines = new ArrayList<String>();
        for (int i = 0; i < rawLines.length; i++) {
            String line = rawLines[i];
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (i == rawLines.length - 1 && line.isEmpty() && rawLines.length > 1) {
                continue;
            }
            lines.add(line);
        }
        return new Document(lines);
    }

    static final class Document {
        final List<String> lines;
        int settingsHeader = -1;
        int settingsEnd = -1;
        int keysHeader = -1;
        final Map<String, Integer> identityLines = new HashMap<String, Integer>();
        String playerName;
        String clientId;

        Document(List<String> lines) throws IOException {
            this.lines = new ArrayList<String>(lines);
            String section = null;
            for (int i = 0; i < this.lines.size(); i++) {
                String line = this.lines.get(i);
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                Matcher header = SECTION.matcher(line);
                if (header.matches()) {
                    String name = header.group(1).trim();
                    if ("settings".equals(name)) {
                        if (settingsHeader >= 0) {
                            throw new IOException("Online preferences contain duplicate settings sections");
                        }
                        settingsHeader = i;
                        settingsEnd = i + 1;
                    } else if ("keys".equals(name)) {
                        if (keysHeader >= 0) {
                            throw new IOException("Online preferences contain duplicate keys sections");
                        }
                        keysHeader = i;
                    }
                    section = name;
                    continue;
                }
                Matcher entry = ENTRY.matcher(line);
                if (entry.matches()) {
                    String key = entry.group(1).trim();
                    String raw = entry.group(2).trim();
                    if (key.isEmpty()) {
                        throw new IOException("Online preferences contain an empty key");
                    }
                    if ("settings".equals(section)) {
                        if (settingsEnd >= 0) {
                            settingsEnd = i + 1;
                        }
                        if (PLAYER_NAME.equals(key) || CLIENT_ID.equals(key) || MACHINE_KEY.equals(key)) {
                            if (identityLines.containsKey(key)) {
                                throw new IOException("Online preferences contain duplicate identity entries");
                            }
                            identityLines.put(key, i);
                            String decoded = unescapeNative(raw);
                            if (PLAYER_NAME.equals(key)) {
                                playerName = decoded;
                            } else if (CLIENT_ID.equals(key)) {
                                clientId = decoded;
                            }
                        }
                    }
                    continue;
                }
                if ("settings".equals(section) && (trimmed.contains(PLAYER_NAME) || trimmed.contains(CLIENT_ID)
                        || trimmed.contains(MACHINE_KEY))) {
                    throw new IOException("Online preferences contain a corrupt identity entry");
                }
            }
        }

        void set(String key, String rawValue) {
            Integer index = identityLines.get(key);
            if (index != null) {
                lines.set(index, key + ":" + rawValue);
                return;
            }
            if (settingsHeader < 0) {
                lines.add("[settings]");
                settingsHeader = lines.size() - 1;
                settingsEnd = lines.size();
            }
            if (settingsEnd < settingsHeader + 1) {
                settingsEnd = settingsHeader + 1;
            }
            lines.add(settingsEnd, key + ":" + rawValue);
            for (Map.Entry<String, Integer> entry : identityLines.entrySet()) {
                if (entry.getValue() >= settingsEnd) {
                    entry.setValue(entry.getValue() + 1);
                }
            }
            settingsEnd++;
            if (keysHeader >= settingsEnd) {
                keysHeader++;
            }
            identityLines.put(key, settingsEnd - 1);
            if (PLAYER_NAME.equals(key)) {
                playerName = unescapeNative(rawValue);
            } else if (CLIENT_ID.equals(key)) {
                clientId = unescapeNative(rawValue);
            }
        }

        byte[] render() {
            StringBuilder out = new StringBuilder();
            for (String line : lines) {
                out.append(line).append('\n');
            }
            return out.toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    static synchronized void installHooks(Instrumentation instrumentation) throws IOException {
        if (hooksInstalled) {
            return;
        }
        ClassLoader loader = RwPreferences.class.getClassLoader();
        PreferencesTransformer transformer = new PreferencesTransformer(loader);
        instrumentation.addTransformer(transformer, false);
        try {
            verifyGameHooks(loader);
        } catch (IOException | RuntimeException e) {
            instrumentation.removeTransformer(transformer);
            throw e;
        }
        hooksInstalled = true;
    }

    static synchronized void release() {
        if (active != null) {
            try {
                active.lock.release();
            } catch (IOException ignored) {
                // The process is stopping; the OS releases the lock.
            }
            try {
                active.lockChannel.close();
            } catch (IOException ignored) {
                // The process is stopping; the OS releases the handle.
            }
            active = null;
        }
    }

    private static void verifyGameHooks(ClassLoader loader) throws IOException {
        verifyMethod(loader, SETTINGS_CLASS, "getPreferencesPath", "()Ljava/lang/String;");
        verifyMethod(loader, NETWORK_CLASS, "a", "(Ljava/lang/String;)Ljava/lang/String;");
        verifyMethod(loader, NETWORK_CLASS, "Z", "()Ljava/lang/String;");
        verifyMethod(loader, MULTIPLAYER_CLASS, "getUsernameFromInterface", "()V");
        verifyMethod(loader, MULTIPLAYER_CLASS, "loadUsername", "()V");
        try {
            Class<?> settings = Class.forName("com.corrodinggames.rts.gameFramework.SettingsEngine", false, loader);
            settings.getDeclaredField(CLIENT_ID);
            Class<?> network = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", false, loader);
            network.getDeclaredField("by");
            Class<?> game = Class.forName("com.corrodinggames.rts.gameFramework.l", false, loader);
            game.getDeclaredField("bQ");
            Class<?> script = Class.forName("com.corrodinggames.librocket.scripts.ScriptContext", false, loader);
            script.getDeclaredField("libRocket");
            Class<?> root = Class.forName("com.corrodinggames.librocket.scripts.Root", false, loader);
            findMethod(root, "getValueById", String.class);
            findMethod(root, "setValueById", String.class, String.class);
        } catch (ReflectiveOperationException e) {
            throw new IOException("Online preferences hooks unavailable for this game build");
        }
    }

    private static void verifyMethod(ClassLoader loader, String className, String method, String descriptor)
            throws IOException {
        InputStream input = loader.getResourceAsStream(className + ".class");
        if (input == null) {
            throw new IOException("Online preferences hook class is unavailable");
        }
        try {
            final boolean[] found = {false};
            ClassReader reader = new ClassReader(readAll(input));
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                                                 String[] exceptions) {
                    if (method.equals(name) && descriptor.equals(desc)) {
                        found[0] = true;
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (!found[0]) {
                throw new IOException("Online preferences hook method unavailable for this game build");
            }
        } finally {
            input.close();
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }

    static String hookPreferencesPath(String original) {
        RwPreferences preferences = active;
        if (preferences == null) {
            return original;
        }
        Path resolved = Paths.get(original).toAbsolutePath().normalize();
        if (!resolved.equals(preferences.original) && !resolved.equals(preferences.originalLexical)) {
            throw new IllegalStateException("Online preferences path changed unexpectedly");
        }
        return preferences.isolated.toString();
    }

    static String enforcePlayerName(String input) {
        RwPreferences preferences = active;
        return preferences == null ? input : preferences.name;
    }

    static void pinClientId(Object network) {
        RwPreferences preferences = active;
        if (preferences == null) {
            return;
        }
        try {
            Class<?> gameClass = Class.forName("com.corrodinggames.rts.gameFramework.l", false,
                    RwPreferences.class.getClassLoader());
            Object game = gameClass.getMethod("B").invoke(null);
            Field settingsField = gameClass.getField("bQ");
            Object settings = settingsField.get(game);
            Field client = settings.getClass().getDeclaredField(CLIENT_ID);
            client.setAccessible(true);
            client.set(settings, preferences.uuid);
            Field machineChecked = network.getClass().getDeclaredField("by");
            machineChecked.setAccessible(true);
            machineChecked.setBoolean(network, true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Online preferences identity hook failed");
        }
    }

    static void forceUsernameUI(Object multiplayer) {
        RwPreferences preferences = active;
        if (preferences == null) {
            return;
        }
        try {
            Object root = root(multiplayer);
            findMethod(root.getClass(), "setValueById", String.class, String.class)
                    .invoke(root, "username", preferences.name);
            Object element = element(multiplayer);
            if (element != null) {
                findMethod(element.getClass(), "setValue", String.class).invoke(element, preferences.name);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Online nickname hook failed");
        }
    }

    static void lockUsernameElement(Object multiplayer) {
        RwPreferences preferences = active;
        if (preferences == null) {
            return;
        }
        try {
            Object element = element(multiplayer);
            if (element == null) {
                return;
            }
            findMethod(element.getClass(), "setValue", String.class).invoke(element, preferences.name);
            Method attribute = findMethod(element.getClass(), "setAttribute", String.class, String.class);
            attribute.invoke(element, "disabled", "true");
            attribute.invoke(element, "readonly", "true");
            findMethod(element.getClass(), "blur").invoke(element);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Online nickname hook failed");
        }
    }

    private static Object root(Object multiplayer) throws ReflectiveOperationException {
        Field field = findField(multiplayer.getClass(), "root");
        field.setAccessible(true);
        return field.get(multiplayer);
    }

    private static Object element(Object multiplayer) throws ReflectiveOperationException {
        Field rocketField = findField(multiplayer.getClass(), "libRocket");
        rocketField.setAccessible(true);
        Object rocket = rocketField.get(multiplayer);
        if (rocket == null) {
            return null;
        }
        Method active = findMethod(rocket.getClass(), "getActiveElementById", String.class);
        return active.invoke(rocket, "username");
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

    private static Method findMethod(Class<?> type, String name, Class<?>... parameters)
            throws NoSuchMethodException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, parameters);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Continue with the superclass.
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static final class PreferencesTransformer implements ClassFileTransformer {
        private final ClassLoader expected;

        PreferencesTransformer(ClassLoader expected) {
            this.expected = expected;
        }

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain,
                                byte[] original) {
            if (loader != expected || !(SETTINGS_CLASS.equals(name) || NETWORK_CLASS.equals(name)
                    || MULTIPLAYER_CLASS.equals(name))) {
                return null;
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            boolean[] changed = {false};
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String descriptor, String signature,
                                                 String[] exceptions) {
                    MethodVisitor target = super.visitMethod(access, method, descriptor, signature, exceptions);
                    if (SETTINGS_CLASS.equals(name) && "getPreferencesPath".equals(method)
                            && "()Ljava/lang/String;".equals(descriptor)) {
                        changed[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, target) {
                            @Override
                            public void visitInsn(int opcode) {
                                if (opcode == Opcodes.ARETURN) {
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "hookPreferencesPath",
                                            "(Ljava/lang/String;)Ljava/lang/String;", false);
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                    if (NETWORK_CLASS.equals(name) && "a".equals(method)
                            && "(Ljava/lang/String;)Ljava/lang/String;".equals(descriptor)) {
                        changed[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, target) {
                            @Override
                            public void visitCode() {
                                super.visitCode();
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "enforcePlayerName",
                                        "(Ljava/lang/String;)Ljava/lang/String;", false);
                                super.visitVarInsn(Opcodes.ASTORE, 1);
                            }
                        };
                    }
                    if (NETWORK_CLASS.equals(name) && "Z".equals(method)
                            && "()Ljava/lang/String;".equals(descriptor)) {
                        changed[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, target) {
                            @Override
                            public void visitCode() {
                                super.visitCode();
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "pinClientId",
                                        "(Ljava/lang/Object;)V", false);
                            }
                        };
                    }
                    if (MULTIPLAYER_CLASS.equals(name) && "getUsernameFromInterface".equals(method)
                            && "()V".equals(descriptor)) {
                        changed[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, target) {
                            @Override
                            public void visitCode() {
                                super.visitCode();
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "forceUsernameUI",
                                        "(Ljava/lang/Object;)V", false);
                            }
                        };
                    }
                    if (MULTIPLAYER_CLASS.equals(name) && "loadUsername".equals(method)
                            && "()V".equals(descriptor)) {
                        changed[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, target) {
                            @Override
                            public void visitInsn(int opcode) {
                                if (opcode == Opcodes.RETURN) {
                                    super.visitVarInsn(Opcodes.ALOAD, 0);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "lockUsernameElement",
                                            "(Ljava/lang/Object;)V", false);
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                    return target;
                }
            }, 0);
            return changed[0] ? writer.toByteArray() : null;
        }
    }

    static void resetForTests() {
        release();
    }
}
