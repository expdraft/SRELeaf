package com.sreleaf.agent.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

@Configuration
public class ModelManager {

    private static final Logger logger = LoggerFactory.getLogger(ModelManager.class);
    private static final String MODEL_RESOURCE = "ms-marco-MiniLM-L-6/model.onnx";
    private static final String TOKENIZER_RESOURCE = "ms-marco-MiniLM-L-6/tokenizer.json";

    @Value("${sreleaf.onnx.cache-dir:}")
    private String configuredCacheDir;

    private String modelPath;
    private String tokenizerPath;

    @PostConstruct
    public void extractModels() throws IOException {
        Path cacheDir = resolveCacheDir();
        Files.createDirectories(cacheDir);

        Path modelFile = ensureExtracted(MODEL_RESOURCE, cacheDir.resolve("model.onnx"));
        Path tokenizerFile = ensureExtracted(TOKENIZER_RESOURCE, cacheDir.resolve("tokenizer.json"));

        this.modelPath = modelFile.toAbsolutePath().toString();
        this.tokenizerPath = tokenizerFile.toAbsolutePath().toString();
    }

    private Path resolveCacheDir() {
        if (configuredCacheDir != null && !configuredCacheDir.isBlank()) {
            return Path.of(configuredCacheDir.trim()).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "sreleaf-onnx-cache", "ms-marco-MiniLM-L-6")
                .toAbsolutePath()
                .normalize();
    }

    private Path ensureExtracted(String resourcePath, Path targetFile) throws IOException {
        ClassLoader cl = getClass().getClassLoader();
        URL resourceUrl = cl.getResource(resourcePath);
        if (resourceUrl == null) {
            throw new IOException("Classpath ONNX resource not found: " + resourcePath);
        }

        long expectedSize = resourceUrl.openConnection().getContentLengthLong();
        if (Files.isRegularFile(targetFile)) {
            long existingSize = Files.size(targetFile);
            if (existingSize > 0 && (expectedSize < 0 || existingSize == expectedSize)) {
                logger.info("Reusing cached ONNX resource {} ({} bytes)", targetFile, existingSize);
                return targetFile;
            }
        }

        Path tmpFile = targetFile.resolveSibling(targetFile.getFileName() + ".tmp");
        try (InputStream is = resourceUrl.openStream()) {
            Files.copy(is, tmpFile, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
        logger.info("Extracted ONNX resource {} to {}", resourcePath, targetFile);
        return targetFile;
    }

    public String getModelPath() {
        return modelPath;
    }

    public String getTokenizerPath() {
        return tokenizerPath;
    }
}
