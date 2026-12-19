package com.paicli.benchmark;

import com.paicli.agent.AgentBudget;
import com.paicli.agent.AgentExecutionKernel;
import com.paicli.config.PaiCliConfig;
import com.paicli.history.ConversationLedger;
import com.paicli.llm.AgnesClient;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;
import com.paicli.memory.MemoryEntry;
import com.paicli.rag.CodeChunk;
import com.paicli.rag.VectorStore;
import com.paicli.tool.ToolRegistry;
import com.paicli.tool.TurnToolPolicy;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reproducible local baselines for the final optimization tranche. */
class FinalPerformanceBenchmarkTest {

    @Test
    void vectorStoreReportsCachedAndBoundedScanP50P95(@TempDir Path tempDir) throws Exception {
        String oldDir = System.getProperty("paicli.rag.dir");
        String oldLimit = System.getProperty("paicli.rag.max-in-memory-chunks");
        System.setProperty("paicli.rag.dir", tempDir.resolve("rag").toString());
        try {
            List<VectorStore.CodeChunkEntry> entries = vectorEntries(2000);
            float[] query = {1.0f, 0.0f, 0.0f, 0.0f};
            long[] cached;
            long[] bounded;
            long cacheHeapBefore = stableUsedHeap();
            long cacheHeapAfter;
            try (VectorStore store = new VectorStore("perf-project")) {
                store.insertChunks(entries);
                cached = measureSearch(store, query, 10, 30);
                cacheHeapAfter = stableUsedHeap();
            }
            System.setProperty("paicli.rag.max-in-memory-chunks", "10");
            try (VectorStore store = new VectorStore("perf-project")) {
                bounded = measureSearch(store, query, 10, 30);
            }
            System.out.printf("FINAL_BENCH vectorstore cached_p50_ms=%d cached_p95_ms=%d "
                            + "bounded_scan_p50_ms=%d bounded_scan_p95_ms=%d chunks=%d%n",
                    nanosToMillis(percentile(cached, 0.50)), nanosToMillis(percentile(cached, 0.95)),
                    nanosToMillis(percentile(bounded, 0.50)), nanosToMillis(percentile(bounded, 0.95)), entries.size());
            System.out.printf("FINAL_BENCH vectorstore cached_p50_us=%.2f cached_p95_us=%.2f "
                            + "bounded_scan_p50_us=%.2f bounded_scan_p95_us=%.2f%n",
                    percentile(cached, 0.50) / 1000.0, percentile(cached, 0.95) / 1000.0,
                    percentile(bounded, 0.50) / 1000.0, percentile(bounded, 0.95) / 1000.0);
            System.out.printf("FINAL_BENCH vectorstore cache_heap_delta_kb=%d%n",
                    (cacheHeapAfter - cacheHeapBefore) / 1024);
            System.out.printf("FINAL_BENCH vectorstore cache_vector_bytes_est=%d%n",
                    entries.size() * 16L * Float.BYTES);
        } finally {
            restoreProperty("paicli.rag.dir", oldDir);
            restoreProperty("paicli.rag.max-in-memory-chunks", oldLimit);
        }
    }

    @Test
    void ledgerReportsBatchedAndFrequentFsyncP50P95(@TempDir Path tempDir) throws Exception {
        String oldInterval = System.getProperty("paicli.ledger.fsync.interval.millis");
        try {
            long[] batched = measureLedger(tempDir, 100L, 20);
            long[] frequent = measureLedger(tempDir, 1L, 20);
            System.out.printf("FINAL_BENCH ledger batched_p50_ms=%d batched_p95_ms=%d "
                            + "frequent_fsync_p50_ms=%d frequent_fsync_p95_ms=%d%n",
                    percentile(batched, 0.50), percentile(batched, 0.95),
                    percentile(frequent, 0.50), percentile(frequent, 0.95));
            assertTrue(batched.length == frequent.length);
        } finally {
            restoreProperty("paicli.ledger.fsync.interval.millis", oldInterval);
        }
    }

    @Test
    void executionKernelReportsP50P95AndTokenBaseline() {
        ToolRegistry registry = new ToolRegistry();
        long[] samples = new long[30];
        int inputTokens = 0;
        int outputTokens = 0;
        long heapBefore = stableUsedHeap();
        for (int i = 0; i < samples.length; i++) {
            List<LlmClient.Message> history = new ArrayList<>();
            history.add(LlmClient.Message.system("You are a local benchmark agent."));
            history.add(LlmClient.Message.user("Inspect the current task and respond concisely."));
            FakeFinalClient client = new FakeFinalClient();
            long start = System.nanoTime();
            AgentExecutionKernel.Result result = AgentExecutionKernel.run(
                    client,
                    registry,
                    history,
                    new AgentBudget(100_000, 3, AgentBudget.UNLIMITED_ITERATIONS),
                    TurnToolPolicy.forExplicitTask("分析当前任务", false, false),
                    LlmClient.StreamListener.NO_OP,
                    AgentExecutionKernel.Hooks.NO_OP);
            samples[i] = System.nanoTime() - start;
            assertEquals(AgentExecutionKernel.ChatState.COMPLETED, result.state());
            inputTokens += client.lastInputTokens;
            outputTokens += client.lastOutputTokens;
        }
        System.out.printf("FINAL_BENCH kernel p50_us=%.2f p95_us=%.2f avg_input_tokens=%.1f avg_output_tokens=%.1f%n",
                percentile(samples, 0.50) / 1000.0, percentile(samples, 0.95) / 1000.0,
                inputTokens / (double) samples.length, outputTokens / (double) samples.length);
        System.out.printf("FINAL_BENCH kernel heap_delta_kb=%d%n",
                (stableUsedHeap() - heapBefore) / 1024);
    }

    @Test
    void providerConfigReportsRequestLatencyPayloadAndTokenEstimate() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            long[] latencies = new long[20];
            int baseChars = 0;
            int configuredChars = 0;
            for (int i = 0; i < latencies.length; i++) {
                server.enqueue(textResponse());
                PaiCliConfig config = new PaiCliConfig();
                PaiCliConfig.ProviderConfig provider = new PaiCliConfig.ProviderConfig(
                        "test-key", server.url("/v1").toString(), "agnes-2.0-flash");
                if (i >= latencies.length / 2) {
                    provider.setTemperature(0.2);
                    provider.setMaxTokens(777);
                }
                config.getProviders().put("agnes", provider);
                LlmClient client = LlmClientFactory.create("agnes", config);
                long start = System.nanoTime();
                client.chat(List.of(LlmClient.Message.user("provider benchmark")), null);
                latencies[i] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                String body = server.takeRequest().getBody().readUtf8();
                if (i < latencies.length / 2) {
                    baseChars = body.length();
                } else {
                    configuredChars = body.length();
                    assertTrue(body.contains("\"temperature\":0.2"));
                    assertTrue(body.contains("\"max_tokens\":777"));
                }
            }
            System.out.printf("FINAL_BENCH provider p50_ms=%d p95_ms=%d base_payload_chars=%d "
                            + "configured_payload_chars=%d base_tokens_est=%d configured_tokens_est=%d%n",
                    percentile(latencies, 0.50), percentile(latencies, 0.95),
                    baseChars, configuredChars, baseChars / 4, configuredChars / 4);
        }
    }

    private static List<VectorStore.CodeChunkEntry> vectorEntries(int count) {
        List<VectorStore.CodeChunkEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            float[] vector = {i + 1.0f, 0.0f, 0.0f, 0.0f};
            entries.add(new VectorStore.CodeChunkEntry(
                    CodeChunk.fileChunk("f" + i + ".md", "content" + i), vector));
        }
        return entries;
    }

    private static long[] measureSearch(VectorStore store, float[] query, int topK, int repetitions)
            throws Exception {
        for (int i = 0; i < 5; i++) {
            assertEquals(topK, store.search(query, topK).size());
        }
        long[] samples = new long[repetitions];
        for (int i = 0; i < repetitions; i++) {
            long start = System.nanoTime();
            assertEquals(topK, store.search(query, topK).size());
            samples[i] = System.nanoTime() - start;
        }
        return samples;
    }

    private static long[] measureLedger(Path tempDir, long intervalMillis, int repetitions) throws Exception {
        System.setProperty("paicli.ledger.fsync.interval.millis", String.valueOf(intervalMillis));
        long[] samples = new long[repetitions];
        for (int i = 0; i < repetitions; i++) {
            ConversationLedger ledger = ConversationLedger.open(
                    tempDir.resolve("ledger-" + intervalMillis), "run-" + intervalMillis + "-" + i);
            long start = System.nanoTime();
            for (int j = 0; j < 100; j++) {
                ledger.appendMessage("react", "benchmark", "message",
                        LlmClient.Message.user("x".repeat(160)));
            }
            ledger.flush();
            ledger.close();
            samples[i] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        }
        return samples;
    }

    private static MockResponse textResponse() {
        return new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":1}}\n\n"
                        + "data: [DONE]\n\n");
    }

    private static long percentile(long[] values, double ratio) {
        long[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        int index = Math.min(sorted.length - 1, Math.max(0, (int) Math.ceil(sorted.length * ratio) - 1));
        return sorted[index];
    }

    private static long nanosToMillis(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static long stableUsedHeap() {
        System.gc();
        try {
            Thread.sleep(20L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return usedHeap();
    }

    private static final class FakeFinalClient implements LlmClient {
        private int lastInputTokens;
        private int lastOutputTokens;

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            lastInputTokens = com.paicli.memory.TokenBudget.estimateMessagesTokens(messages);
            lastOutputTokens = 8;
            return new ChatResponse("assistant", "done", List.of(), lastInputTokens, lastOutputTokens);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() { return "benchmark"; }

        @Override
        public String getProviderName() { return "benchmark"; }
    }
}
