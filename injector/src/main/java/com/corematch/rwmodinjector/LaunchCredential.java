package com.corematch.rwmodinjector;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

final class LaunchCredential {
    final String issuer;
    final String profileId;
    final String launchId;
    private final String bearer;

    private LaunchCredential(String issuer, String profileId, String launchId, String bearer) {
        this.issuer = issuer;
        this.profileId = profileId;
        this.launchId = launchId;
        this.bearer = bearer;
    }

    String authorization() {
        return "Bearer " + bearer;
    }

    static boolean validIssuer(String issuer) {
        return issuer.matches("[a-z0-9][a-z0-9._-]{0,63}");
    }

    static boolean validProfileId(String profileId) {
        return profileId.matches("[a-f0-9]{32}") && !profileId.equals("00000000000000000000000000000000");
    }

    static LaunchCredential parse(String json, String expectedIssuer) throws IOException {
        try {
            Map<String, Object> frame = Json.asObject(Json.parse(json));
            if (frame.size() != 6 || !frame.keySet().containsAll(
                    Arrays.asList("v", "type", "issuer", "profile_id", "launch_id", "rw_token"))
                    || !Long.valueOf(1).equals(frame.get("v")) || !"rw.launch".equals(frame.get("type"))) {
                throw invalid();
            }
            String issuer = Json.asString(frame.get("issuer"));
            String profileId = Json.asString(frame.get("profile_id"));
            String launchId = Json.asString(frame.get("launch_id"));
            String bearer = Json.asString(frame.get("rw_token"));
            if (!validIssuer(issuer) || !issuer.equals(expectedIssuer) || !validProfileId(profileId)
                    || !LaunchChannel.isCanonicalOpaque(launchId) || !LaunchChannel.isCanonicalOpaque(bearer)) {
                throw invalid();
            }
            return new LaunchCredential(issuer, profileId, launchId, bearer);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static IOException invalid() {
        return new IOException("invalid Armorial RW launch credential");
    }
}
