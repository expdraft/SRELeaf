package com.sreleaf.agent.services;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sreleaf.agent.entity.KbDocument;
import com.sreleaf.agent.mapper.KbDocumentMapper;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import com.sreleaf.agent.observability.TraceContext;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.parser.apache.pdfbox.ApachePdfBoxDocumentParser;
import dev.langchain4j.data.document.splitter.DocumentByParagraphSplitter;
import dev.langchain4j.data.segment.TextSegment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Service
public class FilesProcessor {

    private static final Logger logger = LoggerFactory.getLogger(FilesProcessor.class);
    private static final int CHUNK_SIZE = 1000;
    private static final int CHUNK_OVERLAP = 100;
    private static final int MIN_MULTI_SEGMENT_LENGTH = 20;
    private static final int MAX_ERROR_MSG_LEN = 980;
    private static final int MAX_WARMUP_DOCS = 200;

    private final KbDocumentMapper kbDocumentMapper;
    private final MemoryService memoryService;
    private final LocalKnowledgeFallbackStore localKnowledgeFallbackStore;
    private final AiMetricsRecorder aiMetricsRecorder;

    public FilesProcessor(KbDocumentMapper kbDocumentMapper,
                          MemoryService memoryService,
                          LocalKnowledgeFallbackStore localKnowledgeFallbackStore,
                          AiMetricsRecorder aiMetricsRecorder) {
        this.kbDocumentMapper = kbDocumentMapper;
        this.memoryService = memoryService;
        this.localKnowledgeFallbackStore = localKnowledgeFallbackStore;
        this.aiMetricsRecorder = aiMetricsRecorder;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Async("kbIngestionExecutor")
    public void warmUpLocalFallbackIndex() {
        try {
            List<KbDocument> readyDocs = kbDocumentMapper.selectList(new LambdaQueryWrapper<KbDocument>()
                    .eq(KbDocument::getStatus, KbDocument.STATUS_READY)
                    .isNotNull(KbDocument::getStoragePath)
                    .orderByDesc(KbDocument::getUpdatedAt)
                    .last("LIMIT " + MAX_WARMUP_DOCS));
            if (readyDocs == null || readyDocs.isEmpty()) {
                return;
            }
            int loadedDocs = 0;
            int loadedChunks = 0;
            for (KbDocument doc : readyDocs) {
                try {
                    if (doc.getStoragePath() == null || !Files.isRegularFile(Path.of(doc.getStoragePath()))) {
                        continue;
                    }
                    List<String> formattedChunks = parseAndFormatChunks(doc);
                    if (!formattedChunks.isEmpty()) {
                        List<String> sanitized = formattedChunks.stream()
                                .map(this::sanitizeChunkForIndex)
                                .toList();
                        localKnowledgeFallbackStore.replaceDocChunks(doc.getId(), sanitized);
                        loadedDocs++;
                        loadedChunks += sanitized.size();
                    }
                } catch (Exception ex) {
                    logger.warn("Skipped warm-up for READY KB docId={} ({}): {}",
                            doc.getId(), doc.getFileName(), ex.getMessage());
                }
            }
            if (loadedDocs > 0) {
                logger.info("Warmed up local KB fallback index on startup: {} docs, {} chunks.", loadedDocs, loadedChunks);
            }
        } catch (Exception ex) {
            logger.warn("Startup warm-up for local KB fallback index skipped (DB unavailable or error): {}", ex.getMessage());
        }
    }

    @Async("kbIngestionExecutor")
    public void ingestDocumentAsync(Long docId, String traceId) {
        String effectiveTraceId = (traceId != null && !traceId.isBlank()) ? traceId : TraceContext.generateTraceId();
        TraceContext.runWithTrace(effectiveTraceId, () -> processDocument(docId));
    }

    private void processDocument(Long docId) {
        if (docId == null) {
            return;
        }
        KbDocument doc = kbDocumentMapper.selectById(docId);
        if (doc == null) {
            logger.warn("Skipping KB ingestion because document id={} no longer exists.", docId);
            return;
        }

        String fileType = resolveExtension(doc.getFileName());
        long startNanos = System.nanoTime();
        String finalStatus = KbDocument.STATUS_FAILED;
        int storedChunks = 0;

        try {
            updateStatus(docId, KbDocument.STATUS_PARSING, 0, null);
            logger.info("Started async KB ingestion: docId={}, userId={}, fileName={}",
                    docId, doc.getUserId(), doc.getFileName());

            List<String> formattedChunks = parseAndFormatChunks(doc);
            for (int i = 0; i < formattedChunks.size(); i++) {
                memoryService.storeKnowledgeBaseChunk(doc.getId(), doc.getUserId(), i + 1, formattedChunks.get(i));
                storedChunks++;
            }

            if (kbDocumentMapper.selectById(docId) == null) {
                logger.info("KB document id={} was deleted during ingestion; skipping READY update.", docId);
                return;
            }

            updateStatus(docId, KbDocument.STATUS_READY, storedChunks, null);
            finalStatus = KbDocument.STATUS_READY;
            logger.info("Completed async KB ingestion: docId={}, fileName={}, chunks={}",
                    docId, doc.getFileName(), storedChunks);
        } catch (Exception ex) {
            String errMsg = summarizeError(ex);
            logger.error("Async KB ingestion failed for docId={} ({}): {}", docId, doc.getFileName(), errMsg, ex);
            if (kbDocumentMapper.selectById(docId) != null) {
                updateStatus(docId, KbDocument.STATUS_FAILED, storedChunks, errMsg);
            }
        } finally {
            aiMetricsRecorder.recordKbIngestion(fileType, finalStatus, System.nanoTime() - startNanos);
        }
    }

    public List<String> parseAndFormatChunks(KbDocument doc) throws IOException {
        String fileType = resolveExtension(doc.getFileName());
        Path filePath = resolveStoragePath(doc);
        Document parsed = parseDocument(filePath, fileType);
        if (parsed == null || parsed.text() == null || parsed.text().isBlank()) {
            throw new IllegalStateException("文档内容为空或未能提取到有效文本");
        }
        List<String> validChunks = splitAndFilter(parsed);
        if (validChunks.isEmpty()) {
            throw new IllegalStateException("文档切片结果为空，无法入库");
        }
        int total = validChunks.size();
        List<String> result = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            result.add(formatSegmentWithMetadata(
                    validChunks.get(i), doc.getId(), doc.getUserId(), doc.getFileName(), i + 1, total
            ));
        }
        return result;
    }

    private String sanitizeChunkForIndex(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("[\\r\\n]+", " ")
                .replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", "");
    }

    private Path resolveStoragePath(KbDocument doc) {
        if (doc.getStoragePath() == null || doc.getStoragePath().isBlank()) {
            throw new IllegalStateException("文档存储路径缺失，请重新上传");
        }
        Path path = Path.of(doc.getStoragePath());
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            throw new IllegalStateException("原始文档文件不存在，请重新上传");
        }
        return path;
    }

    private Document parseDocument(Path filePath, String fileType) throws IOException {
        if ("pdf".equals(fileType)) {
            DocumentParser pdfParser = new ApachePdfBoxDocumentParser(true);
            try (InputStream inputStream = Files.newInputStream(filePath)) {
                return pdfParser.parse(inputStream);
            }
        }
        if ("md".equals(fileType) || "txt".equals(fileType)) {
            String content = Files.readString(filePath, StandardCharsets.UTF_8);
            if (content.startsWith("\uFEFF")) {
                content = content.substring(1);
            }
            return Document.from(content);
        }
        throw new IllegalArgumentException("不支持的文档格式: " + fileType);
    }

    private List<String> splitAndFilter(Document document) {
        DocumentSplitter splitter = new DocumentByParagraphSplitter(CHUNK_SIZE, CHUNK_OVERLAP);
        List<TextSegment> segments = splitter.split(document);
        List<String> nonBlank = segments.stream()
                .map(s -> s.text() == null ? "" : s.text().trim())
                .filter(s -> !s.isEmpty())
                .toList();
        if (nonBlank.size() <= 1) {
            return nonBlank;
        }
        List<String> filtered = nonBlank.stream()
                .filter(s -> s.length() >= MIN_MULTI_SEGMENT_LENGTH)
                .toList();
        return filtered.isEmpty() ? nonBlank : filtered;
    }

    private String formatSegmentWithMetadata(String segmentText,
                                             Long docId,
                                             Long userId,
                                             String fileName,
                                             int sectionNumber,
                                             int totalSections) {
        String header = String.format(
                "[DocId: %d | User: %d | Document: %s | Section %d/%d]\n",
                docId, userId, fileName, sectionNumber, totalSections
        );
        return header + segmentText.trim();
    }

    private void updateStatus(Long docId, String status, int chunkCount, String errorMsg) {
        LambdaUpdateWrapper<KbDocument> wrapper = new LambdaUpdateWrapper<KbDocument>()
                .eq(KbDocument::getId, docId)
                .set(KbDocument::getStatus, status)
                .set(KbDocument::getChunkCount, chunkCount)
                .set(KbDocument::getErrorMsg, errorMsg)
                .set(KbDocument::getUpdatedAt, java.time.LocalDateTime.now());
        kbDocumentMapper.update(null, wrapper);
    }

    private String resolveExtension(String fileName) {
        if (fileName == null) {
            return "unknown";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "unknown";
        }
        return fileName.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
    }

    private String summarizeError(Throwable ex) {
        String msg = ex.getMessage();
        if (msg == null || msg.isBlank()) {
            msg = ex.getClass().getSimpleName();
        }
        return msg.length() > MAX_ERROR_MSG_LEN ? msg.substring(0, MAX_ERROR_MSG_LEN) + "..." : msg;
    }
}
