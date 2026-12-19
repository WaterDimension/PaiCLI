package com.paicli.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lightweight repeatable benchmark for the bounded VectorStore search paths.
 * It reports timings without making wall-clock assertions that would be flaky
 * across CI hosts.
 */
class VectorStorePerformanceTest {

    @Test
    void reportsCachedSearchThroughput(@TempDir Path tempDir) throws Exception {
        String previousDir = System.getProperty("paicli.rag.dir");
        String previousLimit = System.getProperty("paicli.rag.max-in-memory-chunks");
        System.setProperty("paicli.rag.dir", tempDir.resolve("rag").toString());
        System.setProperty("paicli.rag.max-in-memory-chunks", "3000");
        try (VectorStore store = new VectorStore("benchmark-project")) {
            List<VectorStore.CodeChunkEntry> entries = new ArrayList<>();
            for (int i = 0; i < 2000; i++) {
                float[] embedding = new float[16];
                embedding[i % embedding.length] = 1.0f;
                entries.add(new VectorStore.CodeChunkEntry(
                        CodeChunk.methodChunk("src/F" + i + ".java", "F" + i + ".run",
                                "return " + i + ";", 1, 1),
                        embedding));
            }
            store.insertChunks(entries);

            float[] query = new float[16];
            query[0] = 1.0f;
            List<VectorStore.SearchResult> warmup = store.search(query, 10);
            assertEquals(10, warmup.size());

            long started = System.nanoTime();
            List<VectorStore.SearchResult> last = List.of();
            for (int i = 0; i < 100; i++) {
                last = store.search(query, 10);
            }
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;

            assertEquals(10, last.size());
            assertTrue(last.get(0).similarity() > 0.99);
            System.out.printf("VectorStore cached benchmark: chunks=%d queries=%d elapsedMs=%d avgUs=%.1f%n",
                    entries.size(), 100, elapsedMillis, elapsedMillis * 1000.0 / 100.0);
        } finally {
            restore("paicli.rag.dir", previousDir);
            restore("paicli.rag.max-in-memory-chunks", previousLimit);
        }
    }

    @Test
    void keepsLargeSearchMemoryBoundedWithTopKResults(@TempDir Path tempDir) throws Exception {
        String previousDir = System.getProperty("paicli.rag.dir");
        String previousLimit = System.getProperty("paicli.rag.max-in-memory-chunks");
        System.setProperty("paicli.rag.dir", tempDir.resolve("rag").toString());
        System.setProperty("paicli.rag.max-in-memory-chunks", "10");
        try (VectorStore store = new VectorStore("large-project")) {
            List<VectorStore.CodeChunkEntry> entries = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                float[] embedding = new float[]{i + 1.0f, 0.0f};
                entries.add(new VectorStore.CodeChunkEntry(
                        CodeChunk.fileChunk("f" + i + ".md", "content"), embedding));
            }
            store.insertChunks(entries);
            assertEquals(200, store.getStats().chunkCount());

            List<VectorStore.SearchResult> results = store.search(new float[]{1.0f, 0.0f}, 5);
            assertEquals(5, results.size());
            assertFalse(results.isEmpty());
            assertEquals("f199.md", results.get(0).filePath());
        } finally {
            restore("paicli.rag.dir", previousDir);
            restore("paicli.rag.max-in-memory-chunks", previousLimit);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
