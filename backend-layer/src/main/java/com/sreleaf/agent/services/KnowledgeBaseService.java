package com.sreleaf.agent.services;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sreleaf.agent.common.BusinessException;
import com.sreleaf.agent.dto.KbDocumentPageResponse;
import com.sreleaf.agent.dto.KbDocumentResponse;
import com.sreleaf.agent.dto.KbDocumentUploadResponse;
import com.sreleaf.agent.entity.KbDocument;
import com.sreleaf.agent.mapper.KbDocumentMapper;
import com.sreleaf.agent.observability.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

@Service
public class KnowledgeBaseService {

    private static final Logger logger = LoggerFactory.getLogger(KnowledgeBaseService.class);
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("pdf", "md", "txt");
    private static final int MAX_FILENAME_LENGTH = 200;

    private final KbDocumentMapper kbDocumentMapper;
    private final FilesProcessor filesProcessor;
    private final MemoryService memoryService;

    @Value("${kb.upload.dir:../data/uploads}")
    private String uploadDir;

    public KnowledgeBaseService(KbDocumentMapper kbDocumentMapper,
                                FilesProcessor filesProcessor,
                                MemoryService memoryService) {
        this.kbDocumentMapper = kbDocumentMapper;
        this.filesProcessor = filesProcessor;
        this.memoryService = memoryService;
    }

    public KbDocumentUploadResponse uploadDocument(Long userId, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "上传文件不能为空");
        }
        String cleanFileName = sanitizeFileName(file.getOriginalFilename());
        String extension = extractExtension(cleanFileName);
        if (!ALLOWED_EXTENSIONS.contains(extension)) {
            throw new BusinessException(400, "仅支持上传 .pdf、.md、.txt 格式文档");
        }

        byte[] contentBytes = readBytes(file);
        if (contentBytes.length == 0) {
            throw new BusinessException(400, "上传文件内容为空");
        }
        String fileHash = sha256Hex(contentBytes);
        long fileSize = contentBytes.length;

        KbDocument existing = findByFileHash(fileHash);
        if (existing != null) {
            return handleExistingDocument(userId, existing, cleanFileName, fileSize, extension, contentBytes);
        }

        Path storedPath = saveToDisk(userId, fileHash, extension, contentBytes);
        KbDocument doc = new KbDocument();
        doc.setUserId(userId);
        doc.setFileName(cleanFileName);
        doc.setFileHash(fileHash);
        doc.setFileSize(fileSize);
        doc.setStoragePath(storedPath.toString());
        doc.setStatus(KbDocument.STATUS_PENDING);
        doc.setChunkCount(0);
        doc.setErrorMsg(null);

        try {
            kbDocumentMapper.insert(doc);
        } catch (DuplicateKeyException dupEx) {
            deleteFileQuietly(storedPath);
            KbDocument concurrent = findByFileHash(fileHash);
            if (concurrent != null) {
                return handleExistingDocument(userId, concurrent, cleanFileName, fileSize, extension, contentBytes);
            }
            throw new BusinessException(409, "相同内容文档正在处理，请稍后刷新查看");
        }

        dispatchAsyncIngestion(doc.getId());
        return new KbDocumentUploadResponse(
                doc.getId(), doc.getFileName(), doc.getFileSize(),
                KbDocument.STATUS_PENDING, 0, false, "文件上传成功，已进入异步解析队列"
        );
    }

    public KbDocumentPageResponse listDocuments(Long userId, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, size));
        long offset = (long) (safePage - 1) * safeSize;

        Long total = kbDocumentMapper.selectCount(new LambdaQueryWrapper<KbDocument>()
                .eq(KbDocument::getUserId, userId));
        long safeTotal = total != null ? total : 0L;

        List<KbDocumentResponse> records = safeTotal == 0L
                ? List.of()
                : kbDocumentMapper.selectPageByUserId(userId, offset, safeSize)
                .stream()
                .map(KbDocumentResponse::from)
                .toList();

        return new KbDocumentPageResponse(records, safeTotal, safePage, safeSize);
    }

    public KbDocumentResponse getDocument(Long userId, Long docId) {
        return KbDocumentResponse.from(requireOwnedDocument(userId, docId));
    }

    public KbDocumentResponse retryDocument(Long userId, Long docId) {
        KbDocument doc = requireOwnedDocument(userId, docId);
        if (!KbDocument.STATUS_FAILED.equals(doc.getStatus())) {
            throw new BusinessException(400, "仅允许对解析失败（FAILED）的文档发起重试");
        }
        if (doc.getStoragePath() == null || doc.getStoragePath().isBlank()
                || !Files.exists(Path.of(doc.getStoragePath()))) {
            throw new BusinessException(400, "原始文档文件不存在，请删除后重新上传");
        }

        LambdaUpdateWrapper<KbDocument> wrapper = new LambdaUpdateWrapper<KbDocument>()
                .eq(KbDocument::getId, docId)
                .eq(KbDocument::getUserId, userId)
                .set(KbDocument::getStatus, KbDocument.STATUS_PENDING)
                .set(KbDocument::getChunkCount, 0)
                .set(KbDocument::getErrorMsg, null)
                .set(KbDocument::getUpdatedAt, LocalDateTime.now());
        kbDocumentMapper.update(null, wrapper);

        dispatchAsyncIngestion(docId);
        return KbDocumentResponse.from(requireOwnedDocument(userId, docId));
    }

    public void deleteDocument(Long userId, Long docId) {
        KbDocument doc = requireOwnedDocument(userId, docId);
        int chunks = doc.getChunkCount() != null ? doc.getChunkCount() : 0;
        if (chunks > 0) {
            memoryService.deleteKnowledgeBaseChunks(docId, chunks);
        }

        kbDocumentMapper.delete(new LambdaQueryWrapper<KbDocument>()
                .eq(KbDocument::getId, docId)
                .eq(KbDocument::getUserId, userId));

        if (doc.getStoragePath() != null && !doc.getStoragePath().isBlank()) {
            deleteManagedFile(Path.of(doc.getStoragePath()));
        }
        logger.info("Deleted KB document id={} (fileName={}) for userId={}", docId, doc.getFileName(), userId);
    }

    private KbDocumentUploadResponse handleExistingDocument(Long userId,
                                                            KbDocument existing,
                                                            String fileName,
                                                            long fileSize,
                                                            String extension,
                                                            byte[] contentBytes) {
        boolean owned = userId.equals(existing.getUserId());
        String status = existing.getStatus();
        boolean inProgressOrReady = KbDocument.STATUS_READY.equals(status)
                || KbDocument.STATUS_PARSING.equals(status)
                || KbDocument.STATUS_PENDING.equals(status);

        if (inProgressOrReady) {
            String msg = KbDocument.STATUS_READY.equals(status)
                    ? "相同内容的文档已在知识库中就绪，跳过重复入库"
                    : "相同内容的文档正在解析中，请勿重复上传";
            if (owned) {
                return new KbDocumentUploadResponse(
                        existing.getId(), existing.getFileName(), existing.getFileSize(),
                        existing.getStatus(), existing.getChunkCount(), true, msg
                );
            }
            return new KbDocumentUploadResponse(
                    null, fileName, fileSize, status, 0, true, msg
            );
        }

        if (!owned) {
            throw new BusinessException(409, "存在相同内容的历史失败记录，暂无法覆盖，请联系管理员处理");
        }

        Path storedPath = saveToDisk(userId, existing.getFileHash(), extension, contentBytes);
        String oldPath = existing.getStoragePath();
        LambdaUpdateWrapper<KbDocument> wrapper = new LambdaUpdateWrapper<KbDocument>()
                .eq(KbDocument::getId, existing.getId())
                .eq(KbDocument::getUserId, userId)
                .set(KbDocument::getFileName, fileName)
                .set(KbDocument::getFileSize, fileSize)
                .set(KbDocument::getStoragePath, storedPath.toString())
                .set(KbDocument::getStatus, KbDocument.STATUS_PENDING)
                .set(KbDocument::getChunkCount, 0)
                .set(KbDocument::getErrorMsg, null)
                .set(KbDocument::getUpdatedAt, LocalDateTime.now());
        kbDocumentMapper.update(null, wrapper);

        if (oldPath != null && !oldPath.isBlank() && !oldPath.equals(storedPath.toString())) {
            deleteManagedFile(Path.of(oldPath));
        }
        dispatchAsyncIngestion(existing.getId());
        return new KbDocumentUploadResponse(
                existing.getId(), fileName, fileSize,
                KbDocument.STATUS_PENDING, 0, false, "检测到历史失败记录，已重新投递异步解析队列"
        );
    }

    private KbDocument requireOwnedDocument(Long userId, Long docId) {
        if (docId == null) {
            throw new BusinessException(400, "文档 ID 不能为空");
        }
        KbDocument doc = kbDocumentMapper.selectById(docId);
        if (doc == null || !userId.equals(doc.getUserId())) {
            throw new BusinessException(404, "文档不存在");
        }
        return doc;
    }

    private KbDocument findByFileHash(String fileHash) {
        return kbDocumentMapper.selectOne(new LambdaQueryWrapper<KbDocument>()
                .eq(KbDocument::getFileHash, fileHash)
                .last("LIMIT 1"));
    }

    private void dispatchAsyncIngestion(Long docId) {
        String traceId = TraceContext.getOrGenerateTraceId();
        try {
            filesProcessor.ingestDocumentAsync(docId, traceId);
        } catch (RejectedExecutionException ex) {
            logger.warn("KB ingestion executor queue is full for docId={}: {}", docId, ex.getMessage());
            LambdaUpdateWrapper<KbDocument> wrapper = new LambdaUpdateWrapper<KbDocument>()
                    .eq(KbDocument::getId, docId)
                    .set(KbDocument::getStatus, KbDocument.STATUS_FAILED)
                    .set(KbDocument::getErrorMsg, "解析任务队列已满，请稍后点击重试")
                    .set(KbDocument::getUpdatedAt, LocalDateTime.now());
            kbDocumentMapper.update(null, wrapper);
            throw new BusinessException(503, "文档解析队列繁忙，已记录为失败状态，请稍后重试");
        }
    }

    private Path saveToDisk(Long userId, String fileHash, String extension, byte[] contentBytes) {
        try {
            Path baseDir = Path.of(uploadDir).toAbsolutePath().normalize();
            Path userDir = baseDir.resolve(String.valueOf(userId)).normalize();
            if (!userDir.startsWith(baseDir)) {
                throw new BusinessException(400, "非法存储目录");
            }
            Files.createDirectories(userDir);
            String shortHash = fileHash.substring(0, Math.min(16, fileHash.length()));
            String uniqueName = shortHash + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "." + extension;
            Path target = userDir.resolve(uniqueName).normalize();
            if (!target.startsWith(userDir)) {
                throw new BusinessException(400, "非法文件路径");
            }
            Files.write(target, contentBytes);
            return target;
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException ex) {
            logger.error("Failed to save uploaded KB file for userId={}", userId, ex);
            throw new BusinessException(500, "保存上传文件失败，请稍后重试");
        }
    }

    private void deleteManagedFile(Path target) {
        try {
            Path baseDir = Path.of(uploadDir).toAbsolutePath().normalize();
            Path normalized = target.toAbsolutePath().normalize();
            if (!normalized.startsWith(baseDir)) {
                logger.warn("Refusing to delete file outside upload directory: {}", normalized);
                return;
            }
            Files.deleteIfExists(normalized);
        } catch (IOException ex) {
            logger.warn("Failed to delete local KB file {}: {}", target, ex.getMessage());
        }
    }

    private void deleteFileQuietly(Path target) {
        try {
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            logger.debug("Ignoring cleanup failure for {}: {}", target, ex.getMessage());
        }
    }

    private byte[] readBytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException ex) {
            throw new BusinessException(400, "读取上传文件内容失败");
        }
    }

    private String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private String sanitizeFileName(String originalName) {
        if (originalName == null || originalName.isBlank()) {
            throw new BusinessException(400, "文件名不能为空");
        }
        String normalized = originalName.replace('\\', '/');
        int idx = normalized.lastIndexOf('/');
        String baseName = (idx >= 0 ? normalized.substring(idx + 1) : normalized).trim();
        baseName = baseName.replaceAll("[\\p{Cntrl}]", "");
        if (baseName.isEmpty() || ".".equals(baseName) || "..".equals(baseName)) {
            throw new BusinessException(400, "文件名不合法");
        }
        if (baseName.length() > MAX_FILENAME_LENGTH) {
            String ext = extractExtension(baseName);
            int maxBase = MAX_FILENAME_LENGTH - (ext.isEmpty() ? 0 : ext.length() + 1);
            baseName = baseName.substring(0, Math.max(1, maxBase)) + (ext.isEmpty() ? "" : "." + ext);
        }
        return baseName;
    }

    private String extractExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
    }
}
