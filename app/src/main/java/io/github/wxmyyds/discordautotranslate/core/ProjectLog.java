package io.github.wxmyyds.discordautotranslate.core;

import android.util.Log;

import androidx.annotation.Nullable;

import java.util.HashSet;
import java.util.Set;

/**
 * Sole project log output. Fixed diagnostics; explicit provider errors are the content exception.
 */
public final class ProjectLog {
    private static final String TAG = "DiscordAutoTranslate";
    private static final Set<String> REPORTED = new HashSet<>();
    private static boolean enabled;
    @Nullable private static Output framework;

    /** Optional framework destination in addition to logcat; owned by ModuleEntry. */
    public interface Output {
        void write(int priority, String tag, String message);
    }

    private ProjectLog() {}

    public static synchronized void attach(@Nullable Output output) {
        framework = output;
    }

    /** Invalid configuration cannot enable logging. Toggling never changes translation state. */
    public static synchronized void configure(Config.Snapshot snapshot) {
        boolean next = snapshot.configError == null && snapshot.loggingEnabled;
        if (enabled != next) REPORTED.clear();
        enabled = next;
    }

    public static void info(String message) {
        emit(Log.INFO, null, message);
    }

    public static void warn(String message) {
        emit(Log.WARN, null, message);
    }

    public static void infoOnce(String key, String message) {
        emit(Log.INFO, key, message);
    }

    public static void warnOnce(String key, String message) {
        emit(Log.WARN, key, message);
    }

    /** Serialize gate and both outputs: disabling waits for an already-started write. */
    private static synchronized void emit(int priority, @Nullable String key, String message) {
        if (!enabled || (key != null && !REPORTED.add(key))) return;
        if (message.length() <= 800) {
            write(priority, message);
            return;
        }
        // Android log entries have a byte limit; split without cutting a surrogate pair.
        int part = 1;
        for (int start = 0; start < message.length();) {
            int end = Math.min(start + 800, message.length());
            if (end < message.length() && Character.isHighSurrogate(message.charAt(end - 1))) end--;
            write(priority, "[part " + part++ + "] " + message.substring(start, end));
            start = end;
        }
    }

    private static void write(int priority, String message) {
        try {
            Log.println(priority, TAG, message);
        } catch (Throwable ignored) {
            // Log output must not alter the host operation.
        }
        if (framework != null) {
            try {
                framework.write(priority, TAG, message);
            } catch (Throwable ignored) {
                // Each destination is diagnostic only; failure never changes business state.
            }
        }
    }
}
