package io.github.wxmyyds.discordautotranslate.core;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;

import static org.junit.Assert.*;

public class PersistentTranslationCacheTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static String key(String source) {
        return Scheduler.contentHash(source, "configuration-v1");
    }

    @Test
    public void translationSurvivesWorkerRestartAndRejectedEntriesStayDeleted() throws Exception {
        File path = folder.newFolder("cache");
        String a = key("hello");
        String b = key("world");
        PersistentTranslationCache first = new PersistentTranslationCache(path, 10, 4096);
        first.put(a, "你好");
        first.put(b, "世界");
        assertEquals("你好", first.get(a));
        assertTrue(first.closeAndAwait(5000L));

        PersistentTranslationCache second = new PersistentTranslationCache(path, 10, 4096);
        assertEquals("你好", second.get(a));
        assertEquals("世界", second.get(b));
        assertNull(second.get(Scheduler.contentHash("hello", "configuration-v2")));
        second.put(a, "旧结果");
        second.remove(a);
        assertNull(second.get(a));
        assertTrue(second.closeAndAwait(5000L));

        PersistentTranslationCache third = new PersistentTranslationCache(path, 10, 4096);
        assertNull(third.get(a));
        assertEquals("世界", third.get(b));
        assertTrue(third.closeAndAwait(5000L));
    }

    @Test
    public void enforcesLruCountAndByteLimits() throws Exception {
        File path = folder.newFolder("bounded");
        PersistentTranslationCache cache = new PersistentTranslationCache(path, 2, 8);
        String a = key("a"), b = key("b"), c = key("c");
        cache.put(a, "aaa");
        cache.put(b, "bbb");
        assertEquals("aaa", cache.get(a));
        cache.put(c, "ccc");
        assertNull(cache.get(b));
        assertEquals("aaa", cache.get(a));
        assertEquals("ccc", cache.get(c));
        cache.put(key("oversized"), "0123456789");
        assertNull(cache.get(key("oversized")));
        assertTrue(cache.closeAndAwait(5000L));
        assertEquals(2, path.listFiles().length);
    }

    @Test
    public void refusesNonHashPathsAndReadsMissAfterAndroidClearsFiles() throws Exception {
        File path = folder.newFolder("cleared");
        PersistentTranslationCache cache = new PersistentTranslationCache(path, 2, 4096);
        cache.put("../not-a-key", "unsafe");
        assertNull(cache.get("../not-a-key"));
        String a = key("a");
        cache.put(a, "你好");
        assertEquals("你好", cache.get(a));
        assertTrue(new File(path, a).delete());
        assertNull(cache.get(a));
        cache.put(a, "新译文");
        assertEquals("新译文", cache.get(a));
        assertTrue(cache.closeAndAwait(5000L));
    }
}
