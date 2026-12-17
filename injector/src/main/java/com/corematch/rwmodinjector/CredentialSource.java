package com.corematch.rwmodinjector;

import java.io.IOException;
import java.net.URI;

/** Supplies one selected-profile credential before the game starts. */
interface CredentialSource {
    LaunchCredential acquire(LaunchContext context) throws IOException;

    final class LaunchContext {
        final URI apiRoot;
        final String issuer;
        final int gameVersion;
        final long deadlineNanos;

        LaunchContext(URI apiRoot, String issuer, int gameVersion, long deadlineNanos) {
            this.apiRoot = apiRoot;
            this.issuer = issuer;
            this.gameVersion = gameVersion;
            this.deadlineNanos = deadlineNanos;
        }
    }
}
