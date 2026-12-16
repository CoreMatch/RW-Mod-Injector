package com.corematch.rwmodinjector;

import android.content.ServerContext;
import android.os.Looper;
import com.corrodinggames.rts.game.i;
import com.corrodinggames.rts.gameFramework.l;
import java.io.BufferedReader;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline compatibility test for the exact game build pinned by the Arena lobby draft. */
public final class ArenaListProbe {
    static final String HEADER = "CORRODINGGAMES\n";
    // The obfuscated JAR has both a package named ".j" and a class named ".j".
    private static final String NETWORK = "com.corrodinggames.rts.gameFramework.j.";
    static final String A = "mca-a,,176,lobby.example.invalid,,5123,true,CoreMatch,false,"
            + "Lobby,skirmish,chat,1.15,false,,3,10,false,mca-a,false,,0";
    static final String B = "mca-b,,176,second.example.invalid,,5124,true,CoreMatch B,"
            + "false,Lobby,skirmish,chat,1.15,false,,3,10,false,mca-b,false,,0";

    public static void main(String[] args) throws Exception {
        Looper.a();
        l engine = new i(new ServerContext());
        Field singleton = l.class.getDeclaredField("al");
        singleton.setAccessible(true);
        singleton.set(null, engine);
        Class<?> network = Class.forName(NETWORK + "ad");
        Object state = network.getConstructor().newInstance();
        l.class.getField("bX").set(engine, state);
        Collection<?> rows = (Collection<?>) network.getField("bi").get(state);

        check(parse(engine, 1, HEADER + A + "\n" + B + "\n") == 1, "initial callback");
        check(rows.size() == 2, "two initial rows");
        row("mca-a", "CoreMatch", "lobby.example.invalid:5123", 3);
        row("mca-b", "CoreMatch B", "second.example.invalid:5124", 3);

        check(parse(engine, 2, HEADER + A.replace(",,3,10,", ",,4,10,") + "\n") == 1,
                "replacement callback");
        check(rows.size() == 1 && find("mca-b") == null, "stale row removed");
        row("mca-a", "CoreMatch", "lobby.example.invalid:5123", 4);

        check(parse(engine, 3, HEADER) == 1 && rows.isEmpty(), "empty refresh");
        check(parse(engine, 4, HEADER + A.substring(0, A.lastIndexOf(',')) + "\n") == 1
                && rows.isEmpty(), "short row skipped");
        check(parse(engine, 5, "invalid header\n" + A + "\n") == 0 && rows.isEmpty(),
                "invalid header rejected");
        System.out.println("PASS: stock list parser, refresh cleanup, and native join targets");
    }

    static int parse(l engine, int generation, String response) throws Exception {
        // Call the stock reader directly; never run the network loader.
        Class<?> loader = Class.forName(NETWORK + "q");
        Class<?> reader = Class.forName(loader.getName() + "$1");
        Constructor<?> loaderConstructor = loader.getDeclaredConstructor(Runnable.class);
        Constructor<?> readerConstructor = reader.getDeclaredConstructor(loader, int.class, l.class);
        Method read = reader.getDeclaredMethod("a", BufferedReader.class, int.class, String.class);
        loaderConstructor.setAccessible(true);
        readerConstructor.setAccessible(true);
        read.setAccessible(true);
        AtomicInteger callbacks = new AtomicInteger();
        Object worker = loaderConstructor.newInstance((Runnable) callbacks::incrementAndGet);
        Object parser = readerConstructor.newInstance(worker, generation, engine);
        read.invoke(parser, new BufferedReader(new StringReader(response)), 0, "offline-fixture");
        return callbacks.get();
    }

    private static void row(String id, String label, String target, int players) throws Exception {
        Object entry = find(id);
        check(entry != null, "missing row: " + id);
        Class<?> model = entry.getClass();
        check(label.equals(model.getField("n").get(entry)), "row label: " + id);
        check(target.equals(model.getMethod("e").invoke(entry)), "join target: " + id);
        check(model.getField("v").getInt(entry) == players && model.getField("w").getInt(entry) == 10,
                "population: " + id);
    }

    private static Object find(String id) throws Exception {
        return Class.forName(NETWORK + "n").getMethod("b", String.class).invoke(null, id);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
