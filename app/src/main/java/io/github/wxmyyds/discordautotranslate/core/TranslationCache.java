package io.github.wxmyyds.discordautotranslate.core;

import androidx.annotation.Nullable;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 翻译缓存（需求 §5.6）。
 *
 * <p>键为 {@link Scheduler#contentHash(String, String)} 的结果，即
 * {@code SHA-256(正文 + 配置版本)}。配置版本包含 API URL、模型名、目标语言、
 * 供应商协议、系统提示词与凭据指纹，因此：
 * <ul>
 *   <li>同一内容重复出现（滚动回看、重复进入频道）时直接复用，减少请求与费用。</li>
 *   <li>任一影响结果的配置变化后，旧条目自然不再命中，不会错误复用。</li>
 *   <li>消息编辑后正文变化 → 哈希变化 → 不会命中旧译文。</li>
 * </ul>
 *
 * <p>容量有上限（LRU 淘汰），避免无限增长。</p>
 *
 * <p>线程安全：所有访问都加锁。翻译结果回写发生在主线程，读取可能发生在渲染路径，
 * 但两者都不在锁内做耗时操作。</p>
 */
public final class TranslationCache {

    /** 缓存条目上限。 */
    private static final int MAX_ENTRIES = 512;

    private static volatile TranslationCache sInstance;

    public static TranslationCache get() {
        TranslationCache c = sInstance;
        if (c == null) {
            synchronized (TranslationCache.class) {
                c = sInstance;
                if (c == null) {
                    c = new TranslationCache(MAX_ENTRIES);
                    sInstance = c;
                }
            }
        }
        return c;
    }

    /** Enable a persistent tier under the scoped app's private Android cache directory. */
    public static void attachDisk(File directory) {
        TranslationCache cache = get();
        synchronized (cache) {
            if (cache.disk == null && directory != null) {
                cache.disk = new PersistentTranslationCache(directory, 20000, 64L * 1024 * 1024);
            }
        }
    }

    /** Finish queued cache mutations before unloading the module; never delete disk entries. */
    public static boolean resetAndAwait(long timeoutMs) {
        synchronized (TranslationCache.class) {
            TranslationCache cache = sInstance;
            if (cache == null) return true;
            PersistentTranslationCache disk = cache.disk;
            if (disk != null && !disk.closeAndAwait(timeoutMs)) return false;
            sInstance = null;
            return true;
        }
    }

    public static void reset() {
        if (!resetAndAwait(2000L)) throw new IllegalStateException("Cache worker did not stop");
    }

    private volatile PersistentTranslationCache disk;

    private final int maxEntries;
    private final LinkedHashMap<String, String> lru;

    TranslationCache(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        // accessOrder=true 实现 LRU
        this.lru = new LinkedHashMap<String, String>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > TranslationCache.this.maxEntries;
            }
        };
    }

    @Nullable
    public synchronized String get(String key) {
        return lru.get(key);
    }

    /** Worker-only lookup: check memory again, then consult the serialized disk tier. */
    @Nullable
    public String getPersistent(String key) throws InterruptedException {
        String cached = get(key);
        if (cached != null) return cached;
        PersistentTranslationCache backend = disk;
        return backend == null ? null : backend.get(key);
    }

    public synchronized void put(String key, String translated) {
        if (key == null || translated == null || translated.isEmpty()) {
            return;
        }
        String previous = lru.put(key, translated);
        PersistentTranslationCache backend = disk;
        if (backend != null && !translated.equals(previous)) backend.put(key, translated);
    }

    public synchronized void remove(String key) {
        if (key != null) {
            lru.remove(key);
            PersistentTranslationCache backend = disk;
            if (backend != null) backend.remove(key);
        }
    }

    /** Only the runtime tier is cleared on config/scope changes. The disk key already namespaces requests. */
    public synchronized void clear() {
        lru.clear();
    }
}
