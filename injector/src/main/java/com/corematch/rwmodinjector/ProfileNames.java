package com.corematch.rwmodinjector;

import java.io.IOException;
import java.util.regex.Pattern;

/** Shared lossless profile name rules for Rusted Warfare build 176. */
final class ProfileNames {
    private static final Pattern VALID_ISSUER = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern VALID_PROFILE = Pattern.compile("[a-f0-9]{32}");

    private ProfileNames() {
    }

    static boolean validIssuer(String value) {
        return value != null && VALID_ISSUER.matcher(value).matches();
    }

    static boolean validProfileId(String value) {
        return value != null && VALID_PROFILE.matcher(value).matches()
                && !"00000000000000000000000000000000".equals(value);
    }

    /**
     * Mirrors the build 176 multiplayer input transformation (trim, ASCII space
     * to underscore) and registration sanitizer (trim, replace newline,
     * carriage return, tab and NUL, ASCII space to underscore, strip leading
     * period, hyphen or underscore, drop ISO controls). A name is acceptable
     * only when both steps leave it unchanged and it measures 2 through 20
     * UTF-16 code units.
     */
    static String issue(String name) {
        if (name == null) {
            return "invalid_character";
        }
        for (int i = 0; i < name.length(); ) {
            char c = name.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= name.length() || !Character.isLowSurrogate(name.charAt(i + 1))) {
                    return "invalid_character";
                }
                int cp = Character.toCodePoint(c, name.charAt(i + 1));
                if (Character.isISOControl(cp)) {
                    return "control_character";
                }
                i += 2;
                continue;
            }
            if (Character.isLowSurrogate(c) || Character.isISOControl(c)) {
                return Character.isISOControl(c) ? "control_character" : "invalid_character";
            }
            i++;
        }
        if (!name.isEmpty()) {
            int first = name.codePointAt(0);
            int last = name.codePointBefore(name.length());
            if (nativeWhitespace(first) || nativeWhitespace(last)
                    || !name.equals(nativeTrim(name))) {
                return "edge_whitespace";
            }
        }
        if (name.indexOf(' ') >= 0) {
            return "space";
        }
        if (!name.isEmpty()) {
            int first = name.codePointAt(0);
            if (first == '.' || first == '-' || first == '_') {
                return "leading_punctuation";
            }
        }
        int length = name.length();
        if (length < 2) {
            return "too_short";
        }
        if (length > 20) {
            return "too_long";
        }
        if (!name.equals(sanitize(name))) {
            return "non_round_trip";
        }
        return "";
    }

    static boolean eligible(String name) {
        return issue(name).isEmpty();
    }

    static void require(String name) throws IOException {
        String issue = issue(name);
        if (!issue.isEmpty()) {
            throw new IOException("Online profile name is not compatible with Rusted Warfare build 176 ("
                    + issue + "). Rename the profile in Armorial before launching. "
                    + "角色名不兼容铁锈战争 build 176，请先在 Armorial 中重命名。");
        }
    }

    /** Unicode White_Space matching Go's strings.TrimSpace. */
    private static boolean nativeWhitespace(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85;
    }

    /** Java String.trim() removes code units at or below U+0020. */
    private static String nativeTrim(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) <= ' ') {
            end--;
        }
        return value.substring(start, end);
    }

    /** Exact build 176 registration sanitizer (gameFramework.j.ad::p). */
    private static String sanitize(String value) {
        String out = nativeTrim(value);
        out = out.replace("\n", ".").replace("\r", ".").replace("\t", ".").replace("\0", ".").replace(" ", "_");
        while (out.startsWith(".") || out.startsWith("-") || out.startsWith("_")) {
            out = out.substring(1);
        }
        StringBuilder filtered = new StringBuilder(out.length());
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (!Character.isISOControl(c)) {
                filtered.append(c);
            }
        }
        return filtered.toString();
    }
}
