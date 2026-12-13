package de.omegazirkel.risingworld.discordconnect;

import java.util.regex.Pattern;

/** Discord Connect's legacy color setting format and game-side presentation helpers. */
public final class DiscordColors {
    private static final String HEX_DIGITS = "(?:[0-9a-f]{6}|[0-9a-f]{3})";
    private static final Pattern HEX = Pattern.compile("#" + HEX_DIGITS, Pattern.CASE_INSENSITIVE);
    private static final Pattern LEGACY = Pattern.compile(
            "<color=#?(" + HEX_DIGITS + ")>(?:</color>)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern MESSAGE_TAG = Pattern.compile(
            "</color>|<color=#?" + HEX_DIGITS + ">", Pattern.CASE_INSENSITIVE);

    private DiscordColors() {}

    static String hexValue(String value) {
        if (value == null) return null;
        String cleaned = value.strip();
        if (HEX.matcher(cleaned).matches()) return cleaned;
        var legacy = LEGACY.matcher(cleaned);
        return legacy.matches() ? "#" + legacy.group(1) : null;
    }

    private static String fullHex(String color) {
        if (color.length() != 4) return color;
        char red = color.charAt(1);
        char green = color.charAt(2);
        char blue = color.charAt(3);
        return new String(new char[] {'#', red, red, green, green, blue, blue});
    }

    public static String tag(String color) {
        return "<color=" + fullHex(color) + ">";
    }

    public static String stripTags(String message) {
        return MESSAGE_TAG.matcher(message).replaceAll("");
    }
}
