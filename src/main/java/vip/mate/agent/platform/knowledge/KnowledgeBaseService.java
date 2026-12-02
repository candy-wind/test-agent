package vip.mate.agent.platform.knowledge;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import vip.mate.agent.platform.knowledge.dto.ChunkView;
import vip.mate.agent.platform.knowledge.dto.DocumentView;
import vip.mate.agent.platform.knowledge.dto.KbRequest;
import vip.mate.agent.platform.knowledge.dto.KbView;
import vip.mate.agent.platform.knowledge.dto.SearchResult;
import vip.mate.agent.platform.common.AuditLogService;
import vip.mate.agent.platform.model.ModelConfigService;
import vip.mate.agent.platform.model.dto.ModelEndpoint;
import vip.mate.agent.platform.workspace.WorkspaceService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识库主流程：知识库/文档管理、解析切分、向量化、检索。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseService {

    private final KbKnowledgeBaseRepository kbRepository;
    private final KbDocumentRepository documentRepository;
    private final KbChunkRepository chunkRepository;
    private final TextExtractor textExtractor;
    private final TextChunker textChunker;
    private final EmbeddingClient embeddingClient;
    private final VectorStore vectorStore;
    private final WorkspaceService workspaceService;
    private final ModelConfigService modelConfigService;
    private final AuditLogService auditLogService;

    @Value("${platform.knowledge.storage-dir:./data/kb}")
    private String storageDir;

    @Value("${platform.knowledge.default-top-k:5}")
    private int defaultTopK;

    @Value("${platform.knowledge.max-top-k:20}")
    private int maxTopK;

    @Value("${platform.knowledge.max-context-chars:8000}")
    private int maxContextChars;

    /** 英文/数字关键词，如 mysql、spring、java8（不含 LIKE 通配符 _ %） */
    private static final Pattern ASCII_TERM = Pattern.compile("\\p{Alnum}{2,}");
    /** 连续汉字短语 */
    private static final Pattern HAN_RUN = Pattern.compile("\\p{IsHan}{2,}");
    /** 疑问/口语化片段，不作为检索关键词 */
    private static final Set<String> QUESTION_WORDS = Set.of(
            "什么", "怎么", "如何", "哪些", "哪个", "是否", "可以", "能否", "主要",
            "介绍", "一下", "这个", "那个", "一个", "我们", "你们", "他们", "它们",
            "的是", "是什", "么是", "有什", "为什", "区别", "作用", "用法");
    private static final int MAX_KEYWORD_TERMS = 16;

    // ==================== 知识库 ====================

    @Transactional(readOnly = true)
    public List<KbView> list() {
        Long workspaceId = workspaceService.defaultWorkspaceId();
        String embeddingRoute = embeddingRouteText();
        return kbRepository.findByWorkspaceIdOrderByIdDesc(workspaceId).stream()
                .map(kb -> toView(kb, embeddingRoute))
                .toList();
    }

    @Transactional
    public KbView create(KbRequest request) {
        Long workspaceId = workspaceService.defaultWorkspaceId();
        int chunkSize = normalizeChunkSize(request.chunkSize());
        int overlap = normalizeOverlap(request.chunkOverlap(), chunkSize);
        KbKnowledgeBase kb = KbKnowledgeBase.builder()
                .workspaceId(workspaceId)
                .name(request.name().trim())
                .description(request.description())
                .chunkSize(chunkSize)
                .chunkOverlap(overlap)
                .status("ACTIVE")
                .createdAt(Instant.now())
                .build();
        KbKnowledgeBase saved = kbRepository.save(kb);
        auditLogService.record("KB_CREATE", "KB_KNOWLEDGE_BASE", String.valueOf(saved.getId()),
                "name=" + saved.getName());
        return toView(saved, embeddingRouteText());
    }

    @Transactional
    public KbView update(Long id, KbRequest request) {
        KbKnowledgeBase kb = requireKb(id);
        int chunkSize = normalizeChunkSize(request.chunkSize());
        kb.setName(request.name().trim());
        kb.setDescription(request.description());
        kb.setChunkSize(chunkSize);
        kb.setChunkOverlap(normalizeOverlap(request.chunkOverlap(), chunkSize));
        return toView(kbRepository.save(kb), embeddingRouteText());
    }

    @Transactional
    public void delete(Long id) {
        KbKnowledgeBase kb = requireKb(id);
        vectorStoreCleanup(kb.getId());
        documentRepository.deleteByKbId(kb.getId());
        kbRepository.deleteById(kb.getId());
        deleteStoredDirectory(kb);
        auditLogService.record("KB_DELETE", "KB_KNOWLEDGE_BASE", String.valueOf(id), "删除知识库");
    }

    // ==================== 文档 ====================

    @Transactional(readOnly = true)
    public List<DocumentView> listDocuments(Long kbId) {
        requireKb(kbId);
        return documentRepository.findByKbIdOrderByIdDesc(kbId).stream()
                .map(this::toView)
                .toList();
    }

    /**
     * 上传并同步完成解析、切分，并在配置了 EMBEDDING 路由时自动写入向量。
     * 解析/切分失败时文档保留为 FAILED；向量化失败只降级为关键词检索，文档仍可用。
     */
    public DocumentView upload(Long kbId, MultipartFile file) {
        KbKnowledgeBase kb = requireKb(kbId);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的文件");
        }
        String originalName = sanitizeFileName(file.getOriginalFilename());
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new IllegalArgumentException("读取上传文件失败: " + e.getMessage(), e);
        }

        // 不信任客户端提交的 Content-Type：类型完全由净化后的扩展名决定
        String text = textExtractor.extract(originalName, null, bytes);
        String objectKey = storeFile(kb, originalName, bytes);

        KbDocument document = KbDocument.builder()
                .kbId(kb.getId())
                .workspaceId(kb.getWorkspaceId())
                .name(originalName)
                .sourceType("UPLOAD")
                .objectKey(objectKey)
                .mime(guessMime(originalName))
                .size((long) bytes.length)
                .checksum(sha256(bytes))
                .status(KbDocument.STATUS_PENDING)
                .createdAt(Instant.now())
                .build();
        document = documentRepository.save(document);

        try {
            List<String> pieces = textChunker.chunk(text, kb.getChunkSize(), kb.getChunkOverlap());
            if (pieces.isEmpty()) {
                throw new IllegalArgumentException("切分后没有有效文本");
            }
            List<KbChunk> chunks = new ArrayList<>(pieces.size());
            for (int i = 0; i < pieces.size(); i++) {
                chunks.add(KbChunk.builder()
                        .kbId(kb.getId())
                        .documentId(document.getId())
                        .seq(i)
                        .content(pieces.get(i))
                        .tokenCount(textChunker.estimateTokens(pieces.get(i)))
                        .build());
            }
            chunks = chunkRepository.saveAll(chunks);

            document.setStatus(KbDocument.STATUS_READY);
            document.setErrorMsg(null);
            // 配好 EMBEDDING 路由就自动写入向量；失败只降级检索方式，不影响文档可用
            embedChunks(kb.getId(), document, chunks);
        } catch (Exception e) {
            document.setStatus(KbDocument.STATUS_FAILED);
            document.setErrorMsg(truncate(messageOf(e), 1000));
            log.warn("[kb] 文档处理失败: kb={} doc={} name={}", kb.getId(), document.getId(), originalName, e);
        }
        document = documentRepository.save(document);
        return toView(document);
    }

    @Transactional
    public void deleteDocument(Long kbId, Long documentId) {
        requireKb(kbId);
        KbDocument document = documentRepository.findByIdAndKbId(documentId, kbId)
                .orElseThrow(() -> new NoSuchElementException("文档不存在: " + documentId));
        vectorStore.deleteByDocument(documentId);
        chunkRepository.deleteByDocumentId(documentId);
        documentRepository.deleteById(documentId);
        deleteStoredFile(document);
        auditLogService.record("KB_DOCUMENT_DELETE", "KB_DOCUMENT", String.valueOf(documentId),
                "name=" + document.getName());
    }

    @Transactional(readOnly = true)
    public List<ChunkView> listChunks(Long kbId, Long documentId) {
        requireKb(kbId);
        documentRepository.findByIdAndKbId(documentId, kbId)
                .orElseThrow(() -> new NoSuchElementException("文档不存在: " + documentId));
        return chunkRepository.findByDocumentIdOrderBySeqAsc(documentId).stream()
                .map(c -> new ChunkView(c.getId(), c.getSeq(), c.getContent(), c.getTokenCount()))
                .toList();
    }

    /**
     * 重新向量化（换 embedding 模型后可用），复用已有分块。
     */
    public DocumentView reindex(Long kbId, Long documentId) {
        requireKb(kbId);
        KbDocument document = documentRepository.findByIdAndKbId(documentId, kbId)
                .orElseThrow(() -> new NoSuchElementException("文档不存在: " + documentId));
        List<KbChunk> chunks = chunkRepository.findByDocumentIdOrderBySeqAsc(documentId);
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("该文档没有可重建的分块，请删除后重新上传");
        }
        if (!embeddingClient.isAvailable()) {
            throw new IllegalArgumentException(
                    "未配置 EMBEDDING 路由，无法重建向量。请先在「模型配置」把 EMBEDDING 路由指向一个 1024 维的向量化模型");
        }
        try {
            vectorStore.deleteByDocument(documentId);
            List<float[]> vectors = embeddingClient.embed(
                    chunks.stream().map(KbChunk::getContent).toList());
            for (int i = 0; i < chunks.size(); i++) {
                vectorStore.upsert(chunks.get(i).getId(), vectors.get(i));
            }
            document.setStatus(KbDocument.STATUS_READY);
            document.setErrorMsg(null);
        } catch (Exception e) {
            document.setStatus(KbDocument.STATUS_FAILED);
            document.setErrorMsg(truncate(messageOf(e), 1000));
        }
        return toView(documentRepository.save(document));
    }

    // ==================== 检索 ====================

    public List<SearchResult> search(Long kbId, String query, Integer topK) {
        requireKb(kbId);
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("检索内容不能为空");
        }
        int limit = topK == null ? defaultTopK : Math.max(1, Math.min(topK, maxTopK));
        String trimmed = query.trim();
        if (embeddingClient.isAvailable()) {
            try {
                float[] queryVector = embeddingClient.embedOne(trimmed);
                List<SearchResult> hits = vectorStore.search(kbId, queryVector, limit).stream()
                        .map(c -> new SearchResult(c.chunkId(), c.documentId(), c.documentName(),
                                c.seq(), c.content(), round(c.score())))
                        .toList();
                if (!hits.isEmpty()) {
                    return hits;
                }
                // 多见于启用向量化之前上传、还没「重建」过的旧文档，用关键词兜底
                log.info("[kb] 向量检索无命中，回退关键词: kb={} query={}", kbId, trimmed);
            } catch (Exception e) {
                log.warn("[kb] 向量检索失败，回退关键词: kb={} query={}", kbId, trimmed, e);
            }
        }
        return keywordSearch(kbId, trimmed, limit);
    }

    private List<SearchResult> keywordSearch(Long kbId, String query, int limit) {
        String terms = String.join("|", extractKeywordTerms(query));
        return chunkRepository.keywordSearch(kbId, terms, limit).stream()
                .map(row -> new SearchResult(
                        ((Number) row[0]).longValue(),
                        ((Number) row[1]).longValue(),
                        (String) row[2],
                        ((Number) row[3]).intValue(),
                        (String) row[4],
                        0d))
                .toList();
    }

    /**
     * 从自然语言问题里抽取检索关键词：英文/数字整词 + 汉字双字词。
     * 例如“mysql主要什么” → [mysql, 要什]，避免整句 LIKE 几乎匹配不到内容。
     */
    private List<String> extractKeywordTerms(String query) {
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        Matcher ascii = ASCII_TERM.matcher(query);
        while (ascii.find() && terms.size() < MAX_KEYWORD_TERMS) {
            terms.add(ascii.group());
        }
        Matcher han = HAN_RUN.matcher(query);
        while (han.find() && terms.size() < MAX_KEYWORD_TERMS) {
            String run = han.group();
            for (int i = 0; i + 2 <= run.length() && terms.size() < MAX_KEYWORD_TERMS; i++) {
                String bigram = run.substring(i, i + 2);
                if (!QUESTION_WORDS.contains(bigram)) {
                    terms.add(bigram);
                }
            }
        }
        if (terms.isEmpty()) {
            terms.add(query);
        }
        return new ArrayList<>(terms);
    }

    /**
     * 供 RAG 问答使用：返回检索结果和拼装好的上下文字符串。
     */
    public RagContext retrieve(Long kbId, String query, Integer topK) {
        List<SearchResult> results = search(kbId, query, topK);
        String context = buildContext(results);
        return new RagContext(results, context);
    }

    private String buildContext(List<SearchResult> results) {
        if (results.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            SearchResult r = results.get(i);
            String match = r.score() != null && r.score() > 0 ? "相似度 " + r.score() : "关键词命中";
            String block = "\n[资料" + (i + 1) + "] 文档：" + r.documentName()
                    + "（片段 #" + r.seq() + "，" + match + "）\n"
                    + r.content() + "\n";
            if (sb.length() + block.length() > maxContextChars) {
                // 首个资料就超长时也要放入截断后的内容，避免"命中却提示没有资料"
                int remaining = maxContextChars - sb.length();
                if (sb.length() == 0) {
                    sb.append(block, 0, Math.min(block.length(), maxContextChars));
                } else if (remaining > 0) {
                    sb.append(block, 0, Math.min(block.length(), remaining));
                }
                break;
            }
            sb.append(block);
        }
        return sb.toString();
    }

    public record RagContext(List<SearchResult> results, String context) {
    }

    // ==================== 内部方法 ====================

    private KbKnowledgeBase requireKb(Long id) {
        Long workspaceId = workspaceService.defaultWorkspaceId();
        return kbRepository.findByIdAndWorkspaceId(id, workspaceId)
                .orElseThrow(() -> new NoSuchElementException("知识库不存在: " + id));
    }

    private int normalizeChunkSize(Integer size) {
        if (size == null) {
            return 600;
        }
        return Math.max(100, Math.min(size, 4000));
    }

    private int normalizeOverlap(Integer overlap, int chunkSize) {
        if (overlap == null) {
            return Math.min(80, chunkSize / 2);
        }
        return Math.max(0, Math.min(overlap, chunkSize / 2));
    }

    /**
     * 为分块写入向量。没有 EMBEDDING 路由时只建立关键词索引；
     * 调用失败也只把检索降级为关键词，不把已切分好的文档标成失败。
     */
    private boolean embedChunks(Long kbId, KbDocument document, List<KbChunk> chunks) {
        if (!embeddingClient.isAvailable()) {
            log.info("[kb] 未配置 EMBEDDING 路由，仅建立关键词索引: kb={} doc={} chunks={}",
                    kbId, document.getId(), chunks.size());
            return false;
        }
        long start = System.currentTimeMillis();
        try {
            List<float[]> vectors = embeddingClient.embed(
                    chunks.stream().map(KbChunk::getContent).toList());
            for (int i = 0; i < chunks.size(); i++) {
                vectorStore.upsert(chunks.get(i).getId(), vectors.get(i));
            }
            log.info("[kb] 文档向量化完成: kb={} doc={} chunks={} cost={}ms",
                    kbId, document.getId(), chunks.size(), System.currentTimeMillis() - start);
            return true;
        } catch (Exception e) {
            log.warn("[kb] 向量化失败，已降级为关键词检索: kb={} doc={} chunks={}",
                    kbId, document.getId(), chunks.size(), e);
            document.setErrorMsg(truncate("向量化失败：" + messageOf(e)
                    + "（分块已保留，检索时自动降级为关键词）", 1000));
            return false;
        }
    }

    private String embeddingRouteText() {
        try {
            ModelEndpoint endpoint = modelConfigService.resolveEndpoint("EMBEDDING");
            return endpoint == null ? null : endpoint.providerName() + " / " + endpoint.modelKey();
        } catch (Exception e) {
            return null;
        }
    }

    private KbView toView(KbKnowledgeBase kb, String embeddingRoute) {
        return new KbView(
                kb.getId(),
                kb.getName(),
                kb.getDescription(),
                kb.getChunkSize(),
                kb.getChunkOverlap(),
                documentRepository.countByKbId(kb.getId()),
                chunkRepository.countByKbId(kb.getId()),
                embeddingClient.isAvailable(),
                embeddingRoute,
                kb.getCreatedAt());
    }

    private DocumentView toView(KbDocument document) {
        return new DocumentView(
                document.getId(),
                document.getKbId(),
                document.getName(),
                document.getMime(),
                document.getSize(),
                document.getStatus(),
                document.getErrorMsg(),
                chunkRepository.countByDocumentId(document.getId()),
                document.getCreatedAt());
    }

    private String storeFile(KbKnowledgeBase kb, String originalName, byte[] bytes) {
        try {
            Path root = Paths.get(storageDir).toAbsolutePath().normalize();
            Path dir = root.resolve(String.valueOf(kb.getWorkspaceId())).resolve(String.valueOf(kb.getId()));
            Files.createDirectories(dir);
            String extension = extensionOf(originalName);
            String storedName = UUID.randomUUID().toString().replace("-", "") + extension;
            Files.copy(new java.io.ByteArrayInputStream(bytes), dir.resolve(storedName),
                    StandardCopyOption.REPLACE_EXISTING);
            return kb.getWorkspaceId() + "/" + kb.getId() + "/" + storedName;
        } catch (IOException e) {
            throw new IllegalStateException("保存上传文件失败: " + e.getMessage(), e);
        }
    }

    private void deleteStoredFile(KbDocument document) {
        if (document.getObjectKey() == null) {
            return;
        }
        try {
            Path root = Paths.get(storageDir).toAbsolutePath().normalize();
            Path target = root.resolve(document.getObjectKey()).normalize();
            // objectKey 来自数据库，若被篡改可能包含 ../，必须确认解析后仍在根目录内
            if (!target.startsWith(root) || target.equals(root)) {
                log.warn("[kb] 拒绝删除越界路径: {}", document.getObjectKey());
                return;
            }
            if (Files.exists(target) && !Files.isRegularFile(target)) {
                log.warn("[kb] 拒绝删除非文件对象: {}", document.getObjectKey());
                return;
            }
            Files.deleteIfExists(target);
        } catch (Exception e) {
            log.warn("[kb] 删除原文件失败: {}", document.getObjectKey(), e);
        }
    }

    private void deleteStoredDirectory(KbKnowledgeBase kb) {
        try {
            Path root = Paths.get(storageDir).toAbsolutePath().normalize();
            Path dir = root.resolve(String.valueOf(kb.getWorkspaceId())).resolve(String.valueOf(kb.getId()));
            if (Files.exists(dir)) {
                try (var stream = Files.walk(dir)) {
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                        }
                    });
                }
            }
        } catch (Exception e) {
            log.warn("[kb] 删除知识库文件目录失败: {}", kb.getId(), e);
        }
    }

    private void vectorStoreCleanup(Long kbId) {
        try {
            var documentIds = documentRepository.findByKbIdOrderByIdDesc(kbId).stream()
                    .map(KbDocument::getId).toList();
            documentIds.forEach(vectorStore::deleteByDocument);
            chunkRepository.deleteByKbId(kbId);
        } catch (Exception e) {
            log.warn("[kb] 清理知识库向量失败: {}", kbId, e);
        }
    }

    /** 文件名只保留纯文件名部分，去掉路径与控制字符，避免路径注入与存储型 XSS 面。 */
    private String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "未命名文档";
        }
        String value = raw.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        if (slash >= 0) {
            value = value.substring(slash + 1);
        }
        value = value.replaceAll("[\\p{Cntrl}<>\"']", "_").trim();
        if (value.length() > 200) {
            int dot = value.lastIndexOf('.');
            value = dot > 0 && dot > value.length() - 20
                    ? value.substring(0, 190) + value.substring(dot)
                    : value.substring(0, 200);
        }
        return value.isBlank() ? "未命名文档" : value;
    }

    private String guessMime(String filename) {
        String name = filename.toLowerCase(Locale.ROOT);
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".html") || name.endsWith(".htm")) return "text/html";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".xml")) return "application/xml";
        if (name.endsWith(".csv")) return "text/csv";
        if (name.endsWith(".md") || name.endsWith(".markdown")) return "text/markdown";
        return "text/plain";
    }

    private String extensionOf(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        String ext = filename.substring(dot).toLowerCase(Locale.ROOT);
        return ext.matches("\\.[a-z0-9]{1,10}") ? ext : "";
    }

    private String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception e) {
            return null;
        }
    }

    private double round(double value) {
        return Math.round(value * 10000d) / 10000d;
    }

    private String messageOf(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
