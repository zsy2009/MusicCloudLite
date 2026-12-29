package org.musiccloud.lite;

import java.util.Locale;

/** 时长与容量的紧凑展示。 */
final class Formats {
    private Formats() { }

    static String clock(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        long hours = seconds / 3600;
        return hours == 0
                ? String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60);
    }

    static String bytes(long bytes) {
        if (bytes < 1024) return Math.max(0, bytes) + " B";
        double value = bytes / 1024.0;
        if (value < 1024) return String.format(Locale.ROOT, "%.1f KB", value);
        value /= 1024.0;
        if (value < 1024) return String.format(Locale.ROOT, "%.1f MB", value);
        value /= 1024.0;
        return String.format(Locale.ROOT, "%.2f GB", value);
    }
}
