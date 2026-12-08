package io.github.wxmyyds.discordautotranslate.core;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Private, bounded, content-addressed disk cache. Only the translation is stored.
 * Every disk operation runs on a single owned worker; lookups block translation workers,
 * never the UI. Atomic replacement and serialized deletion prevent stale queued writes
 * from resurrecting a rejected translation.
 */
final class PersistentTranslationCache {
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final long MAX_VALUE_BYTES = 1024L * 1024;
    private final File directory;
    private final int maxEntries;
    private final long maxBytes;
    private final LinkedHashMap<String, Long> sizes = new LinkedHashMap<>(16, 0.75f, true);
    private long totalBytes;
    private boolean initialized;
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1024), runnable -> {
                Thread thread = new Thread(runnable, "DAT-cache");
                thread.setDaemon(true);
                return thread;
            });

    PersistentTranslationCache(File directory, int maxEntries, long maxBytes) {
        this.directory = directory;
        this.maxEntries = Math.max(1, maxEntries);
        this.maxBytes = Math.max(1, maxBytes);
        io.allowCoreThreadTimeOut(true);
    }

    private static boolean validKey(String key) {
        return key != null && HASH.matcher(key).matches();
    }

    @Nullable
    String get(String key) throws InterruptedException {
        if (!validKey(key)) return null;
        Future<String> result = submit(() -> read(key));
        if (result == null) return null;
        try {
            return result.get();
        } catch (InterruptedException interrupted) {
            result.cancel(false);
            throw interrupted;
        } catch (ExecutionException failure) {
            warn(failure.getCause());
            return null;
        }
    }

    void put(String key, String value) {
        if (!validKey(key) || value == null || value.isEmpty()) return;
        // Bound the memory held in the IO queue as well as the size of an individual entry.
        if (value.length() > MAX_VALUE_BYTES) return;
        submit(() -> {
            write(key, value);
            return null;
        });
    }

    void remove(String key) {
        if (!validKey(key)) return;
        submit(() -> {
            initialize();
            delete(key);
            return null;
        });
    }

    private <T> Future<T> submit(Callable<T> operation) {
        try {
            return io.submit(() -> {
                try {
                    return operation.call();
                } catch (IOException | RuntimeException failure) {
                    warn(failure);
                    return null;
                }
            });
        } catch (RejectedExecutionException rejected) {
            warn(rejected);
            return null;
        }
    }

    private static void warn(Throwable failure) {
        ProjectLog.warnOnce("cache.disk." + failure.getClass().getName(),
                "cache.disk failure=" + failure.getClass().getSimpleName());
    }

    private void ensureDirectory() throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Cache directory unavailable");
        }
    }

    private void initialize() throws IOException {
        if (initialized && directory.isDirectory()) return;
        ensureDirectory();
        sizes.clear();
        totalBytes = 0;
        File[] entries = directory.listFiles();
        if (entries == null) throw new IOException("Cache listing unavailable");
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        for (File file : entries) {
            String key = file.getName();
            if (key.startsWith(".pending-") && file.isFile()) {
                Files.deleteIfExists(file.toPath());
                continue;
            }
            if (!validKey(key) || !file.isFile()) continue;
            long length = file.length();
            if (length <= 0 || length > MAX_VALUE_BYTES) {
                Files.deleteIfExists(file.toPath());
                continue;
            }
            sizes.put(key, length);
            totalBytes += length;
        }
        initialized = true;
        prune();
    }

    @Nullable
    private String read(String key) throws IOException {
        initialize();
        File file = new File(directory, key);
        if (!file.isFile()) {
            forget(key);
            return null;
        }
        long length = file.length();
        if (length <= 0 || length > MAX_VALUE_BYTES) {
            delete(key);
            return null;
        }
        byte[] bytes;
        // Read a bounded amount even if the file is modified concurrently.
        try (java.io.InputStream in = Files.newInputStream(file.toPath());
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) length)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > MAX_VALUE_BYTES) {
                    throw new IOException("Cache entry exceeds size limit");
                }
                out.write(buffer, 0, count);
            }
            bytes = out.toByteArray();
        }
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (value.trim().isEmpty()) {
            delete(key);
            return null;
        }
        remember(key, bytes.length);
        file.setLastModified(System.currentTimeMillis());
        return value;
    }

    private void write(String key, String value) throws IOException {
        initialize();
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_VALUE_BYTES || bytes.length > maxBytes) return;
        File target = new File(directory, key);
        // An identical persistent hit must not rewrite the file.
        if (target.isFile() && target.length() == bytes.length
                && Arrays.equals(Files.readAllBytes(target.toPath()), bytes)) {
            remember(key, bytes.length);
            target.setLastModified(System.currentTimeMillis());
            prune();
            return;
        }
        File temporary = File.createTempFile(".pending-", ".tmp", directory);
        try {
            try (java.io.FileOutputStream output = new java.io.FileOutputStream(temporary)) {
                output.write(bytes);
                output.getFD().sync();
            }
            try {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            remember(key, bytes.length);
            prune();
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private void remember(String key, long length) {
        Long previous = sizes.put(key, length);
        totalBytes += length - (previous == null ? 0 : previous);
    }

    private void forget(String key) {
        Long previous = sizes.remove(key);
        if (previous != null) totalBytes -= previous;
    }

    private void delete(String key) throws IOException {
        Files.deleteIfExists(new File(directory, key).toPath());
        forget(key);
    }

    private void prune() throws IOException {
        Iterator<Map.Entry<String, Long>> iterator = sizes.entrySet().iterator();
        while ((sizes.size() > maxEntries || totalBytes > maxBytes) && iterator.hasNext()) {
            Map.Entry<String, Long> oldest = iterator.next();
            Files.deleteIfExists(new File(directory, oldest.getKey()).toPath());
            totalBytes -= oldest.getValue();
            iterator.remove();
        }
    }

    boolean closeAndAwait(long timeoutMs) {
        io.shutdown();
        try {
            return io.awaitTermination(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
