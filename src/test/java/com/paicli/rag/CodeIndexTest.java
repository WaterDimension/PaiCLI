package com.paicli.rag;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CodeIndexTest {

    private EmbeddingClient stubEmbeddingClient() {
        return new EmbeddingClient("stub", "stub", "http://localhost", "") {
            @Override
            public float[] embed(String text) {
                return new float[]{1.0f, 0.0f, 0.0f};
            }
        };
    }

    @Test
    void testIndexNonExistentPath() {
        CodeIndex indexer = new CodeIndex(stubEmbeddingClient());
        CodeIndex.IndexResult result = indexer.index("/non/existent/path");
        assertEquals(0, result.chunkCount());
        assertTrue(result.message().contains("路径不存在"));
    }

    @Test
    void testIndexCurrentProject() {
        System.setProperty("paicli.rag.dir", "/tmp/paicli-test-rag-index");
        CodeIndex indexer = new CodeIndex(stubEmbeddingClient());
        // 索引测试资源目录
        CodeIndex.IndexResult result = indexer.index("src/test/resources/rag");
        assertTrue(result.chunkCount() > 0, "应该至少索引一个代码块");
        assertTrue(result.message().contains("索引完成"));
    }

    @Test
    void reportsProgressThroughListener() {
        List<String> messages = new ArrayList<>();
        CodeIndex indexer = new CodeIndex(stubEmbeddingClient(), messages::add);

        CodeIndex.IndexResult result = indexer.index("src/test/resources/rag");

        assertTrue(result.chunkCount() > 0, "应该至少索引一个代码块");
        assertTrue(messages.stream().anyMatch(message -> message.startsWith("🔍 开始索引")));
        assertTrue(messages.stream().anyMatch(message -> message.startsWith("📁 发现")));
        assertTrue(messages.stream().anyMatch(message -> message.startsWith("✅ 索引完成")));
    }

    @Test
    void reusesUnchangedFilesWithoutReembedding(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws Exception {
        java.nio.file.Path project = tempDir.resolve("project");
        java.nio.file.Files.createDirectories(project);
        java.nio.file.Files.copy(
                java.nio.file.Path.of("src/test/resources/rag/SampleService.java"),
                project.resolve("SampleService.java"));
        System.setProperty("paicli.rag.dir", tempDir.resolve("rag").toString());

        AtomicInteger embeddings = new AtomicInteger();
        EmbeddingClient embeddingClient = new EmbeddingClient("stub", "stub", "http://localhost", "") {
            @Override
            public float[] embed(String text) {
                embeddings.incrementAndGet();
                return new float[]{1.0f, 0.0f, 0.0f};
            }
        };
        CodeIndex indexer = new CodeIndex(embeddingClient);
        indexer.index(project.toString());
        int firstRun = embeddings.get();
        assertTrue(firstRun > 0);

        indexer.index(project.toString());
        assertEquals(firstRun, embeddings.get());

        java.nio.file.Files.writeString(project.resolve("SampleService.java"), "\n// changed\n",
                java.nio.file.StandardOpenOption.APPEND);
        indexer.index(project.toString());
        assertTrue(embeddings.get() > firstRun);
    }
}
