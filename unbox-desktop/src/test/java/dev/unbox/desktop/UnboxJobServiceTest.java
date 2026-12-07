package dev.unbox.desktop;

import dev.unbox.core.model.PreflightReport;
import dev.unbox.desktop.service.UnboxJobService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = UnboxDesktopApplication.class, properties = "spring.main.headless=true")
class UnboxJobServiceTest {

    @Autowired
    UnboxJobService jobService;

    @TempDir
    Path tempDir;

    @Test
    void springBootContextLoadsJobServiceAndChecksLocalArchive() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("hello.txt"));
            zos.write("Spring Boot Unbox Desktop".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        Path zip = tempDir.resolve("sample.zip");
        Files.write(zip, baos.toByteArray());

        PreflightReport report = jobService.checkLocal(zip, tempDir.resolve("out"), null);
        assertTrue(report.feasible());
        assertEquals(PreflightReport.ShrinkStrategy.REVERSE_TRUNCATE, report.strategy());
    }
}
