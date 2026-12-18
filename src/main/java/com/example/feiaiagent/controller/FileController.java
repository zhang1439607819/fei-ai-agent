package com.example.feiaiagent.controller;

import com.example.feiaiagent.constant.FileConstant;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;

@RestController
@RequestMapping("/files/pdf")
public class FileController {
    // Random artifact IDs isolate files with identical display names and avoid exposing server paths.
    @GetMapping("/{id}/{fileName}")
    public ResponseEntity<Resource> download(@PathVariable String id, @PathVariable String fileName) {
        try {
            if (!UUID.fromString(id).toString().equals(id)
                    || !Path.of(fileName).getFileName().toString().equals(fileName)
                    || fileName.contains("\\")) return ResponseEntity.badRequest().build();
            Path directory = Path.of(FileConstant.FILE_SAVE_DIR, "pdf", id).toAbsolutePath().normalize();
            Path file = directory.resolve(fileName).normalize();
            if (!file.startsWith(directory) || !Files.isRegularFile(file)) return ResponseEntity.notFound().build();
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_PDF)
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(fileName, StandardCharsets.UTF_8).build().toString())
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .body(new FileSystemResource(file));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }
}
