package com.example.feiaiagent.tools;

import com.example.feiaiagent.controller.FileController;
import com.itextpdf.kernel.pdf.*;
import com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PDFGenerationToolTest {
    @Test
    void generatedPdfCanBeDownloadedWithChineseContent() throws Exception {
        String content = "约会地点推荐：信息未核实，请确认距离。";
        String result = new PDFGenerationTool().generatePDF("约会建议.pdf", content);
        assertTrue(result.startsWith("PDF generated successfully"), result);
        assertTrue(result.contains("imagesEmbedded: 0"), result);
        String url = result.substring(result.indexOf("downloadUrl: ") + "downloadUrl: ".length());
        String[] parts = url.split("/");
        var response = new FileController().download(parts[3], URLDecoder.decode(parts[4], StandardCharsets.UTF_8));
        assertEquals(200, response.getStatusCode().value());
        try (PdfDocument pdf = new PdfDocument(new PdfReader(response.getBody().getInputStream()))) {
            assertTrue(PdfTextExtractor.getTextFromPage(pdf.getPage(1)).contains(content));
        }
        var resource = response.getBody();
        java.nio.file.Files.deleteIfExists(resource.getFile().toPath());
        java.nio.file.Files.deleteIfExists(resource.getFile().toPath().getParent());
    }

    @Test
    void embedsDownloadedImageAndReportsActualCount() throws Exception {
        var imagePath = java.nio.file.Files.createTempFile("pdf-image-test-", ".png");
        java.nio.file.Path generated = null;
        try {
            var image = new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB);
            javax.imageio.ImageIO.write(image, "png", imagePath.toFile());
            String result = new PDFGenerationTool().generatePDF("配图测试.pdf", "测试地点图片", List.of(imagePath.toString()));
            assertTrue(result.contains("PDF generated successfully"), result);
            assertTrue(result.contains("imagesEmbedded: 1"), result);
            String url = result.substring(result.indexOf("downloadUrl: ") + "downloadUrl: ".length());
            String[] parts = url.split("/");
            var download = new FileController().download(parts[3], URLDecoder.decode(parts[4], StandardCharsets.UTF_8));
            assertEquals(200, download.getStatusCode().value());
            generated = download.getBody().getFile().toPath();
            try (PdfDocument pdf = new PdfDocument(new PdfReader(download.getBody().getInputStream()))) {
                boolean foundImage = false;
                for (int i = 1; i <= pdf.getNumberOfPages(); i++) {
                    var objects = pdf.getPage(i).getResources().getResource(PdfName.XObject);
                    if (objects == null) continue;
                    for (PdfName key : objects.keySet()) {
                        if (PdfName.Image.equals(objects.getAsStream(key).getAsName(PdfName.Subtype))) foundImage = true;
                    }
                }
                assertTrue(foundImage, "PDF must contain an embedded image, not just an image URL");
            }
        } finally {
            java.nio.file.Files.deleteIfExists(imagePath);
            if (generated != null) {
                java.nio.file.Files.deleteIfExists(generated);
                java.nio.file.Files.deleteIfExists(generated.getParent());
            }
        }
    }

    @Test
    void rejectsEmptyTextMissingImageAndInvalidDownloadPaths() {
        var tool = new PDFGenerationTool();
        assertTrue(tool.generatePDF("empty.pdf", " ").startsWith("Error"));
        assertTrue(tool.generatePDF("bad.pdf", "正文", List.of("/missing/image.png")).startsWith("Error"));
        assertEquals(400, new FileController().download("invalid", "test.pdf").getStatusCode().value());
        assertEquals(400, new FileController().download("12345678-1234-1234-1234-123456789abc", "../test.pdf").getStatusCode().value());
    }
}
