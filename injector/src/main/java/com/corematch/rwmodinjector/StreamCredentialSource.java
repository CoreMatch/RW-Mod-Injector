package com.corematch.rwmodinjector;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The Linux provider reads exactly one credential from the launcher-owned anonymous pipe. */
final class StreamCredentialSource implements CredentialSource {
    @Override
    public LaunchCredential acquire(LaunchContext context) throws IOException {
        // System.console() can be null for a terminal when stdout is redirected.
        String stdin = Files.readSymbolicLink(Paths.get("/proc/self/fd/0")).toString();
        if (!stdin.matches("pipe:\\[[0-9]+\\]")) {
            throw new IOException("Armorial RW requires an anonymous stdin pipe");
        }
        return readBefore(System.in, context);
    }

    static LaunchCredential readBefore(InputStream source, LaunchContext context) throws IOException {
        long budget = Math.min(TimeUnit.SECONDS.toNanos(5), context.deadlineNanos - System.nanoTime());
        if (budget <= 0) {
            throw new IOException("Armorial RW credential input deadline exceeded");
        }
        long deadline = System.nanoTime() + budget;
        FutureTask<LaunchCredential> task = new FutureTask<>(() -> readFrame(source, context.issuer));
        Thread reader = new Thread(task, "Armorial RW credential input");
        reader.setDaemon(true);
        reader.start();
        try {
            LaunchCredential credential = task.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (System.nanoTime() - deadline >= 0) {
                throw new TimeoutException();
            }
            return credential;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Armorial RW credential input interrupted");
        } catch (TimeoutException e) {
            throw new IOException("Armorial RW credential input deadline exceeded");
        } catch (ExecutionException e) {
            throw new IOException("invalid Armorial RW credential input");
        } finally {
            task.cancel(true);
        }
    }

    private static LaunchCredential readFrame(InputStream source, String issuer) throws IOException {
        DataInputStream input = new DataInputStream(source);
        int length = input.readInt();
        if (length < 1 || length > LaunchChannel.MAX_FRAME_BYTES) {
            throw new IOException("invalid Armorial RW credential frame length");
        }
        byte[] payload = new byte[length];
        try {
            input.readFully(payload);
            if (input.read() != -1) {
                throw new IOException("unexpected trailing Armorial RW credential input");
            }
            return LaunchCredential.parse(LaunchChannel.decodeUtf8(payload), issuer);
        } finally {
            Arrays.fill(payload, (byte) 0);
        }
    }
}
