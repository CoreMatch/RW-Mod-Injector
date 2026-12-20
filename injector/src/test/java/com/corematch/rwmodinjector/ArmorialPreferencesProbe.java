package com.corematch.rwmodinjector;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

/**
 * Real build 176 JVM probe for isolated online preferences and protected
 * identity hooks. It loads every game type reflectively so the agent
 * transformer sees SettingsEngine before any other class touches it.
 */
public final class ArmorialPreferencesProbe {
    private static final String PROFILE_ID = "0123456789abcdef0123456789abcdef";
    private static final String PROFILE_UUID = "01234567-89ab-cdef-0123-456789abcdef";
    private static final String PROFILE_NAME = "星🐬";
    private static final String SETTINGS = "com.corrodinggames.rts.gameFramework.SettingsEngine";
    private static final String GAME = "com.corrodinggames.rts.gameFramework.l";
    private static final String ENGINE = "com.corrodinggames.librocket.scripts.ScriptEngine";
    private static final String ROOT = "com.corrodinggames.librocket.scripts.Root";
    private static Path installation;
    private static Path isolated;
    private static byte[] original;
    private static long deadline;

    public static void premain(String args, Instrumentation instrumentation) {
        try {
            installation = Paths.get(System.getProperty("user.dir", ".")).toRealPath();
            isolated = installation.resolve(".armorial-rw/profiles/gyllir.test/" + PROFILE_ID
                    + "/preferences.ini");
            original = Files.readAllBytes(installation.resolve("preferences.ini"));
            RwPreferences.installHooks(instrumentation);
            RwPreferences.prepareAt(installation, "gyllir.test", PROFILE_ID, PROFILE_NAME);
        } catch (Throwable failure) {
            fail(failure);
            return;
        }
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        Thread driver = new Thread(() -> {
            try {
                ClassLoader loader = ArmorialPreferencesProbe.class.getClassLoader();
                Class<?> engine = Class.forName(ENGINE, true, loader);
                Method instance = engine.getMethod("getInstance");
                Object ui;
                while ((ui = instance.invoke(null)) == null) {
                    if (System.nanoTime() > deadline) {
                        throw new IllegalStateException("timed out waiting for the game UI");
                    }
                    Thread.sleep(50);
                }
                final Object script = ui;
                engine.getMethod("addRunnableToQueue", Runnable.class).invoke(script,
                        (Runnable) () -> verify(script));
            } catch (Throwable failure) {
                fail(failure);
            }
        }, "armorial-preferences-probe");
        driver.setDaemon(true);
        driver.start();
    }

    private static void verify(Object ui) {
        try {
            ClassLoader loader = ArmorialPreferencesProbe.class.getClassLoader();
            Class<?> gameClass = Class.forName(GAME, false, loader);
            Object game = gameClass.getMethod("B").invoke(null);
            if (game == null) {
                retry(ui, () -> verify(ui));
                return;
            }
            Object settings = gameClass.getField("bQ").get(game);
            if (settings == null) {
                retry(ui, () -> verify(ui));
                return;
            }
            if (!PROFILE_NAME.equals(field(settings, "lastNetworkPlayerName"))) {
                if (System.nanoTime() < deadline) {
                    retry(ui, () -> verify(ui));
                    return;
                }
                throw new AssertionError("canonical player name was not loaded");
            }
            check(PROFILE_UUID.equals(field(settings, "networkClientId")), "profile UUID was not loaded");
            check("stale-machine-key".equals(field(settings, "networkClientIdMachineKey")),
                    "machine key changed unexpectedly");
            String path = (String) settings.getClass().getMethod("getPreferencesPath").invoke(settings);
            check(canonical(path).equals(isolated), "preferences path was not redirected: " + path);

            Object network = gameClass.getField("bX").get(game);
            Field server = network.getClass().getDeclaredField("S");
            server.setAccessible(true);
            server.set(network, "probe-server-uuid");
            network.getClass().getMethod("Z").invoke(network);
            check(PROFILE_UUID.equals(field(settings, "networkClientId")),
                    "stale machine key rotated the selected client UUID");
            String enforced = (String) network.getClass().getMethod("a", String.class)
                    .invoke(network, "Hacked");
            check(PROFILE_NAME.equals(enforced), "registration name enforcement failed");
            check(PROFILE_NAME.equals(field(settings, "lastNetworkPlayerName")),
                    "registration save changed the player name");

            Object root = ui.getClass().getMethod("getRoot").invoke(ui);
            Class<?> rootClass = Class.forName(ROOT, false, loader);
            rootClass.getMethod("open", String.class, Object.class).invoke(root, "multiplayerLobby.rml", null);
            retry(ui, () -> verifyUi(ui, settings, root));
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    private static void verifyUi(Object ui, Object settings, Object root) {
        try {
            Class<?> rootClass = root.getClass();
            Object multiplayer = rootClass.getField("multiplayer").get(root);
            if (multiplayer == null) {
                retry(ui, () -> verifyUi(ui, settings, root));
                return;
            }
            Object element = username(multiplayer);
            if (element == null) {
                retry(ui, () -> verifyUi(ui, settings, root));
                return;
            }
            Method load = multiplayer.getClass().getMethod("loadUsername");
            Method read = multiplayer.getClass().getMethod("getUsernameFromInterface");
            load.invoke(multiplayer);
            element = username(multiplayer);
            check(PROFILE_NAME.equals(value(element)), "nickname field did not show the profile name");
            check(attribute(element, "readonly") && attribute(element, "disabled"),
                    "nickname field is editable");
            setValue(element, "Hacked");
            read.invoke(multiplayer);
            String interfaceValue = (String) rootClass.getMethod("getValueById", String.class)
                    .invoke(root, "username");
            check(PROFILE_NAME.equals(interfaceValue) && PROFILE_NAME.equals(value(element)),
                    "alternate nickname save path kept an edited value");
            check(PROFILE_NAME.equals(field(settings, "lastNetworkPlayerName"))
                    && PROFILE_UUID.equals(field(settings, "networkClientId")),
                    "nickname save changed the pinned identity");

            check(Boolean.TRUE.equals(settings.getClass().getMethod("save").invoke(settings)),
                    "preferences save failed");
            check(java.util.Arrays.equals(original, Files.readAllBytes(installation.resolve("preferences.ini"))),
                    "Original preferences changed during the run");
            RwPreferences.Document saved = RwPreferences.parse(Files.readAllBytes(isolated));
            check(PROFILE_NAME.equals(saved.playerName) && PROFILE_UUID.equals(saved.clientId),
                    "isolated preferences lost the pinned identity after save");
            String text = new String(Files.readAllBytes(isolated), StandardCharsets.UTF_8);
            check(text.contains("networkServerId:probe-server-id") && text.contains("autosaving:false")
                    && text.contains("enableSounds:false"), "unrelated preferences were not preserved");
            finish("PASS: isolated preferences, pinned identity and read-only nickname verified on build 176");
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    private static Object username(Object multiplayer) throws ReflectiveOperationException {
        Field rocketField = findField(multiplayer.getClass(), "libRocket");
        rocketField.setAccessible(true);
        Object rocket = rocketField.get(multiplayer);
        if (rocket == null) {
            return null;
        }
        Method active = findMethod(rocket.getClass(), "getActiveElementById", String.class);
        return active.invoke(rocket, "username");
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static String value(Object element) throws ReflectiveOperationException {
        return (String) element.getClass().getMethod("getValue").invoke(element);
    }

    private static boolean attribute(Object element, String name) throws ReflectiveOperationException {
        return Boolean.TRUE.equals(element.getClass()
                .getMethod("getAttributeBoolean", String.class, boolean.class).invoke(element, name, false));
    }

    private static void setValue(Object element, String value) throws ReflectiveOperationException {
        element.getClass().getMethod("setValue", String.class).invoke(element, value);
    }

    private static void retry(Object ui, Runnable next) {
        if (System.nanoTime() >= deadline) {
            throw new IllegalStateException("timed out waiting for game state");
        }
        try {
            ui.getClass().getMethod("addRunnableToQueue", Runnable.class).invoke(ui, next);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path canonical(String value) throws IOException {
        return Paths.get(value).toAbsolutePath().normalize().toRealPath();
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

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void finish(String message) throws IOException {
        String result = System.getProperty("armorial.probe.result");
        if (result != null) {
            Files.write(Paths.get(result), message.getBytes(StandardCharsets.UTF_8));
        }
        System.out.println(message);
        System.exit(0);
    }

    private static void fail(Throwable failure) {
        try {
            String result = System.getProperty("armorial.probe.result");
            if (result != null) {
                String text = "FAIL: " + failure;
                Files.write(Paths.get(result), text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            // Preserve the original failure.
        }
        failure.printStackTrace();
        System.exit(1);
    }
}
