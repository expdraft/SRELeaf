package com.sreleaf.agent.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.*;

class ModelManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void extractModelsShouldReuseFixedCacheDirectoryAcrossRestarts() throws Exception {
        ModelManager first = new ModelManager();
        ReflectionTestUtils.setField(first, "configuredCacheDir", tempDir.toString());
        first.extractModels();

        Path modelPath = Path.of(first.getModelPath());
        Path tokenizerPath = Path.of(first.getTokenizerPath());
        assertTrue(Files.isRegularFile(modelPath));
        assertTrue(Files.isRegularFile(tokenizerPath));
        assertTrue(Files.size(modelPath) > 0);
        FileTime firstMtime = Files.getLastModifiedTime(modelPath);

        ModelManager second = new ModelManager();
        ReflectionTestUtils.setField(second, "configuredCacheDir", tempDir.toString());
        second.extractModels();

        assertEquals(first.getModelPath(), second.getModelPath());
        assertEquals(firstMtime, Files.getLastModifiedTime(modelPath));
    }
}
