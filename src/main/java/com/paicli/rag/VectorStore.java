package com.paicli.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * SQLite 向量存储 + 代码关系图谱持久化
 * <p>
 * 向量以 JSON 数组形式存储在 SQLite 中，检索时在内存计算余弦相似度。
 * 对于代码库规模（通常几百到几千个块），此方案足够；规模再大可换 FAISS / pgvector 等。
 */
public class VectorStore implements AutoCloseable {
    private static final ObjectMapper mapper = new ObjectMapper();
    private final Connection connection;
    private final String projectPath;
    private volatile List<IndexedVector> inMemoryIndex;
    private volatile boolean inMemoryIndexDisabled;

    public VectorStore(String projectPath) throws SQLException {
        this.projectPath = projectPath;
        String dbDir = System.getProperty("paicli.rag.dir",
                System.getProperty("user.home") + "/.paicli/rag");
        java.io.File dir = new java.io.File(dbDir);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        String dbPath = dir.getAbsolutePath() + "/codebase.db";
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        initTables();
    }

    private void initTables() throws SQLException {
        // 代码块表：存储分块内容和向量
        String createChunks = """
                CREATE TABLE IF NOT EXISTS code_chunks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    project_path TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    chunk_type TEXT NOT NULL,
                    name TEXT NOT NULL,
                    content TEXT NOT NULL,
                    embedding_json TEXT,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """;

        // 代码关系表：存储类/方法间的依赖关系
        String createRelations = """
                CREATE TABLE IF NOT EXISTS code_relations (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    project_path TEXT NOT NULL,
                    from_file TEXT NOT NULL,
                    from_name TEXT NOT NULL,
                    to_file TEXT,
                    to_name TEXT,
                    relation_type TEXT NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """;

        String createManifest = """
                CREATE TABLE IF NOT EXISTS code_file_manifest (
                    project_path TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    content_hash TEXT NOT NULL,
                    embedding_key TEXT NOT NULL,
                    chunker_version TEXT NOT NULL,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (project_path, file_path)
                )
                """;

        // 索引加速查询
        String createIdxProject = "CREATE INDEX IF NOT EXISTS idx_project ON code_chunks(project_path)";
        String createIdxFile = "CREATE INDEX IF NOT EXISTS idx_file ON code_chunks(file_path)";
        String createIdxType = "CREATE INDEX IF NOT EXISTS idx_type ON code_chunks(chunk_type)";
        String createIdxRelProject = "CREATE INDEX IF NOT EXISTS idx_rel_project ON code_relations(project_path)";
        String createIdxRelFrom = "CREATE INDEX IF NOT EXISTS idx_rel_from ON code_relations(from_name)";
        String createIdxRelTo = "CREATE INDEX IF NOT EXISTS idx_rel_to ON code_relations(to_name)";

        try (Statement stmt = connection.createStatement()) {
            stmt.execute(createChunks);
            stmt.execute(createRelations);
            stmt.execute(createManifest);
            stmt.execute(createIdxProject);
            stmt.execute(createIdxFile);
            stmt.execute(createIdxType);
            stmt.execute(createIdxRelProject);
            stmt.execute(createIdxRelFrom);
            stmt.execute(createIdxRelTo);
        }
    }

    /**
     * 清空指定项目的索引数据
     */
    public void clearProject() throws SQLException {
        String deleteChunks = "DELETE FROM code_chunks WHERE project_path = ?";
        String deleteRelations = "DELETE FROM code_relations WHERE project_path = ?";
        String deleteManifest = "DELETE FROM code_file_manifest WHERE project_path = ?";
        try (PreparedStatement ps1 = connection.prepareStatement(deleteChunks);
             PreparedStatement ps2 = connection.prepareStatement(deleteRelations);
             PreparedStatement ps3 = connection.prepareStatement(deleteManifest)) {
            ps1.setString(1, projectPath);
            ps2.setString(1, projectPath);
            ps3.setString(1, projectPath);
            ps1.executeUpdate();
            ps2.executeUpdate();
            ps3.executeUpdate();
        }
        invalidateInMemoryIndex();
    }

    public boolean isFileCurrent(String filePath, String contentHash, String embeddingKey,
                                 String chunkerVersion) throws SQLException {
        String sql = """
                SELECT 1 FROM code_file_manifest
                WHERE project_path = ? AND file_path = ? AND content_hash = ?
                  AND embedding_key = ? AND chunker_version = ?
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, projectPath);
            ps.setString(2, filePath);
            ps.setString(3, contentHash);
            ps.setString(4, embeddingKey);
            ps.setString(5, chunkerVersion);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public void replaceFile(String filePath,
                            List<CodeChunkEntry> chunks,
                            List<CodeRelation> relations,
                            String contentHash,
                            String embeddingKey,
                            String chunkerVersion) throws SQLException {
        String deleteChunks = "DELETE FROM code_chunks WHERE project_path = ? AND file_path = ?";
        String deleteRelations = "DELETE FROM code_relations WHERE project_path = ? AND from_file = ?";
        String deleteManifest = "DELETE FROM code_file_manifest WHERE project_path = ? AND file_path = ?";
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (PreparedStatement ps1 = connection.prepareStatement(deleteChunks);
             PreparedStatement ps2 = connection.prepareStatement(deleteRelations);
             PreparedStatement ps3 = connection.prepareStatement(deleteManifest)) {
            ps1.setString(1, projectPath);
            ps1.setString(2, filePath);
            ps2.setString(1, projectPath);
            ps2.setString(2, filePath);
            ps3.setString(1, projectPath);
            ps3.setString(2, filePath);
            ps1.executeUpdate();
            ps2.executeUpdate();
            ps3.executeUpdate();
            if (contentHash != null && !contentHash.isBlank()) {
                insertChunksInternal(chunks == null ? List.of() : chunks);
                insertRelationsInternal(relations == null ? List.of() : relations);
                String insertManifest = """
                        INSERT INTO code_file_manifest
                            (project_path, file_path, content_hash, embedding_key, chunker_version, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """;
                try (PreparedStatement ps = connection.prepareStatement(insertManifest)) {
                    ps.setString(1, projectPath);
                    ps.setString(2, filePath);
                    ps.setString(3, contentHash);
                    ps.setString(4, embeddingKey);
                    ps.setString(5, chunkerVersion);
                    ps.setString(6, Instant.now().toString());
                    ps.executeUpdate();
                }
            }
            connection.commit();
            invalidateInMemoryIndex();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    public void removeMissingFiles(Collection<String> currentFiles) throws SQLException {
        String select = """
                SELECT file_path FROM code_file_manifest WHERE project_path = ?
                UNION
                SELECT file_path FROM code_chunks WHERE project_path = ?
                """;
        List<String> stale = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(select)) {
            ps.setString(1, projectPath);
            ps.setString(2, projectPath);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String file = rs.getString(1);
                    if (currentFiles == null || !currentFiles.contains(file)) {
                        stale.add(file);
                    }
                }
            }
        }
        for (String file : stale) {
            replaceFile(file, List.of(), List.of(), "", "", "");
        }
    }

    /**
     * 批量插入代码块（事务保护）
     */
    public void insertChunks(List<CodeChunkEntry> entries) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            insertChunksInternal(entries);
            connection.commit();
            invalidateInMemoryIndex();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private void insertChunksInternal(List<CodeChunkEntry> entries) throws SQLException {
        String sql = """
                INSERT INTO code_chunks (project_path, file_path, chunk_type, name, content, embedding_json)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (CodeChunkEntry entry : entries) {
                ps.setString(1, projectPath);
                ps.setString(2, entry.chunk.filePath());
                ps.setString(3, entry.chunk.chunkType());
                ps.setString(4, entry.chunk.name());
                ps.setString(5, entry.chunk.content());
                ps.setString(6, embeddingToJson(entry.embedding));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /**
     * 批量插入代码关系（事务保护）
     */
    public void insertRelations(List<CodeRelation> relations) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            insertRelationsInternal(relations);
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private void insertRelationsInternal(List<CodeRelation> relations) throws SQLException {
        String sql = """
                INSERT INTO code_relations (project_path, from_file, from_name, to_file, to_name, relation_type)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (CodeRelation rel : relations) {
                ps.setString(1, projectPath);
                ps.setString(2, rel.fromFile());
                ps.setString(3, rel.fromName());
                ps.setString(4, rel.toFile());
                ps.setString(5, rel.toName());
                ps.setString(6, rel.relationType());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /**
     * 语义检索：根据查询向量返回最相似的 TopK 代码块
     */
    public List<SearchResult> search(float[] queryEmbedding, int topK) throws SQLException {
        if (queryEmbedding == null || queryEmbedding.length == 0 || topK <= 0) {
            return List.of();
        }
        List<IndexedVector> cached = loadInMemoryIndexIfEligible();
        if (cached != null) {
            return searchCached(cached, queryEmbedding, topK);
        }

        String sql = "SELECT file_path, chunk_type, name, content, embedding_json FROM code_chunks WHERE project_path = ?";
        PriorityQueue<SearchResult> top = new PriorityQueue<>(
                Comparator.comparingDouble(SearchResult::similarity));

        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, projectPath);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String embeddingJson = rs.getString("embedding_json");
                    if (embeddingJson == null || embeddingJson.isEmpty()) {
                        continue;
                    }
                    float[] embedding = jsonToEmbedding(embeddingJson);
                    double similarity = cosineSimilarity(queryEmbedding, embedding);
                    SearchResult candidate = new SearchResult(
                            rs.getString("file_path"),
                            rs.getString("chunk_type"),
                            rs.getString("name"),
                            rs.getString("content"),
                            similarity
                    );
                    top.offer(candidate);
                    if (top.size() > topK) {
                        top.poll();
                    }
                }
            }
        }
        List<SearchResult> result = new ArrayList<>(top);
        result.sort((a, b) -> Double.compare(b.similarity(), a.similarity()));
        return result;
    }

    private List<IndexedVector> loadInMemoryIndexIfEligible() throws SQLException {
        if (inMemoryIndexDisabled) {
            return null;
        }
        List<IndexedVector> cached = inMemoryIndex;
        if (cached != null) {
            return cached;
        }
        int maxChunks = readMaxInMemoryChunks();
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM code_chunks WHERE project_path = ?")) {
            count.setString(1, projectPath);
            try (ResultSet rs = count.executeQuery()) {
                if (!rs.next() || rs.getInt(1) > maxChunks) {
                    inMemoryIndexDisabled = true;
                    return null;
                }
            }
        }

        List<IndexedVector> built = new ArrayList<>();
        String sql = "SELECT file_path, chunk_type, name, content, embedding_json "
                + "FROM code_chunks WHERE project_path = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, projectPath);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String json = rs.getString("embedding_json");
                    if (json == null || json.isEmpty()) {
                        continue;
                    }
                    float[] vector = jsonToEmbedding(json);
                    built.add(new IndexedVector(
                            new SearchResult(rs.getString("file_path"), rs.getString("chunk_type"),
                                    rs.getString("name"), rs.getString("content"), 0.0),
                            vector,
                            norm(vector)));
                }
            }
        }
        inMemoryIndex = List.copyOf(built);
        return inMemoryIndex;
    }

    private List<SearchResult> searchCached(List<IndexedVector> index, float[] query, int topK) {
        double queryNorm = norm(query);
        if (queryNorm == 0.0) {
            return List.of();
        }
        PriorityQueue<SearchResult> top = new PriorityQueue<>(
                Comparator.comparingDouble(SearchResult::similarity));
        for (IndexedVector entry : index) {
            if (entry.norm() == 0.0 || entry.vector().length != query.length) {
                continue;
            }
            double dot = 0.0;
            for (int i = 0; i < query.length; i++) {
                dot += query[i] * entry.vector()[i];
            }
            SearchResult base = entry.result();
            SearchResult candidate = new SearchResult(base.filePath(), base.chunkType(), base.name(),
                    base.content(), dot / (queryNorm * entry.norm()));
            top.offer(candidate);
            if (top.size() > topK) {
                top.poll();
            }
        }
        List<SearchResult> result = new ArrayList<>(top);
        result.sort((a, b) -> Double.compare(b.similarity(), a.similarity()));
        return result;
    }

    private void invalidateInMemoryIndex() {
        inMemoryIndex = null;
        inMemoryIndexDisabled = false;
    }

    private static int readMaxInMemoryChunks() {
        String raw = System.getProperty("paicli.rag.max.in-memory-chunks", "10000");
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 10_000;
        }
    }

    private static double norm(float[] vector) {
        double value = 0.0;
        for (float item : vector) {
            value += item * item;
        }
        return Math.sqrt(value);
    }

    private record IndexedVector(SearchResult result, float[] vector, double norm) {
    }

    /**
     * 根据关键词检索代码块（不经过 Embedding，用于精确匹配类名/方法名）
     */
    public List<SearchResult> searchByKeyword(String keyword) throws SQLException {
        String sql = """
                SELECT file_path, chunk_type, name, content FROM code_chunks
                WHERE project_path = ? AND (name LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\')
                """;
        List<SearchResult> results = new ArrayList<>();
        String escaped = keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        String pattern = "%" + escaped + "%";

        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, projectPath);
            ps.setString(2, pattern);
            ps.setString(3, pattern);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new SearchResult(
                            rs.getString("file_path"),
                            rs.getString("chunk_type"),
                            rs.getString("name"),
                            rs.getString("content"),
                            0.3
                    ));
                }
            }
        }
        return results;
    }

    /**
     * 图谱检索：查询与指定名称相关的所有关系
     */
    public List<CodeRelation> getRelations(String name) throws SQLException {
        String sql = """
                SELECT from_file, from_name, to_file, to_name, relation_type FROM code_relations
                WHERE project_path = ? AND (from_name = ? OR to_name = ?)
                """;
        List<CodeRelation> results = new ArrayList<>();

        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, projectPath);
            ps.setString(2, name);
            ps.setString(3, name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new CodeRelation(
                            rs.getString("from_file"),
                            rs.getString("from_name"),
                            rs.getString("to_file"),
                            rs.getString("to_name"),
                            rs.getString("relation_type")
                    ));
                }
            }
        }
        return results;
    }

    /**
     * 获取指定类/方法的所有 outgoing 关系
     */
    public List<CodeRelation> getOutgoingRelations(String name) throws SQLException {
        String sql = """
                SELECT from_file, from_name, to_file, to_name, relation_type FROM code_relations
                WHERE project_path = ? AND from_name = ?
                """;
        List<CodeRelation> results = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, projectPath);
            ps.setString(2, name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new CodeRelation(
                            rs.getString("from_file"),
                            rs.getString("from_name"),
                            rs.getString("to_file"),
                            rs.getString("to_name"),
                            rs.getString("relation_type")
                    ));
                }
            }
        }
        return results;
    }

    /**
     * 统计当前项目的索引数据量
     */
    public IndexStats getStats() throws SQLException {
        String chunkSql = "SELECT COUNT(*) FROM code_chunks WHERE project_path = ?";
        String relSql = "SELECT COUNT(*) FROM code_relations WHERE project_path = ?";
        int chunks = 0;
        int relations = 0;

        try (PreparedStatement ps = connection.prepareStatement(chunkSql)) {
            ps.setString(1, projectPath);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) chunks = rs.getInt(1);
            }
        }
        try (PreparedStatement ps = connection.prepareStatement(relSql)) {
            ps.setString(1, projectPath);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) relations = rs.getInt(1);
            }
        }
        return new IndexStats(chunks, relations);
    }

    private double cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0.0 || normB == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private String embeddingToJson(float[] embedding) {
        try {
            return mapper.writeValueAsString(embedding);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("向量序列化失败", e);
        }
    }

    private float[] jsonToEmbedding(String json) {
        try {
            return mapper.readValue(json, float[].class);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("向量反序列化失败", e);
        }
    }

    @Override
    public void close() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            connection.close();
        }
    }

    /**
     * 带向量的代码块条目
     */
    public record CodeChunkEntry(CodeChunk chunk, float[] embedding) {}

    /**
     * 检索结果
     */
    public record SearchResult(String filePath, String chunkType,
                                String name, String content, double similarity) {}

    /**
     * 索引统计
     */
    public record IndexStats(int chunkCount, int relationCount) {}
}
