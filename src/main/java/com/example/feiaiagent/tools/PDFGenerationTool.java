package com.example.feiaiagent.tools;



import cn.hutool.core.io.FileUtil;
import com.example.feiaiagent.constant.FileConstant;
import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.layout.Document;

import com.itextpdf.layout.element.Paragraph;
import com.itextpdf.layout.element.Image;
import com.itextpdf.io.image.ImageDataFactory;
import java.util.List;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import com.itextpdf.io.font.PdfEncodings;

/**
 * PDF 生成工具
 */
public class PDFGenerationTool {

    public String generatePDF(String fileName, String content) {
        return generatePDF(fileName, content, null);
    }

    @Tool(description = "Generate the final PDF once all text and optional local images are ready. Embeds imagePaths into the PDF. Do not call again after success unless explicitly correcting a failure.", returnDirect = false)
    public String generatePDF(
            @ToolParam(description = "Name of the file to save the generated PDF") String fileName,
            @ToolParam(description = "Complete final content to be included in the PDF") String content,
            @ToolParam(description = "Optional downloaded local image paths; omit for text-only PDF", required = false) List<String> imagePaths) {
        if (content == null || content.isBlank()) return "Error generating PDF: 正文不能为空，请先整理完整内容再生成 PDF";
        if (fileName == null || fileName.isBlank() || fileName.contains("\\") || !Path.of(fileName).getFileName().toString().equals(fileName)) {
            return "Error generating PDF: 请提供有效的 PDF 文件名，不要包含目录";
        }
        Path temporary = null;
        String artifactId = java.util.UUID.randomUUID().toString();
        String fileDir = FileConstant.FILE_SAVE_DIR + "/pdf/" + artifactId;
        String filePath = fileDir + "/" + fileName;
        try {
            // 创建目录
            FileUtil.mkdir(fileDir);
            PdfFont font = loadFont();
            temporary = Files.createTempFile(Path.of(fileDir), "pdf-", ".tmp");
            // 创建 PdfWriter 和 PdfDocument 对象
            try (PdfWriter writer = new PdfWriter(temporary.toString());
                 PdfDocument pdf = new PdfDocument(writer);
                 Document document = new Document(pdf)) {

                // 嵌入中文字体

                document.setFont(font);
                // 创建段落
                Paragraph paragraph = new Paragraph(content);
                // 添加段落并关闭文档
                document.add(paragraph);
                if (imagePaths != null) {
                    for (String imagePath : imagePaths) {
                        if (imagePath == null || !Files.isRegularFile(Path.of(imagePath))) {
                            throw new IOException("图片文件不存在：" + imagePath);
                        }
                        Image image = new Image(ImageDataFactory.create(imagePath));
                        image.scaleToFit(480, 640);
                        document.add(image);
                    }
                }
            }
            Files.move(temporary, Path.of(filePath), StandardCopyOption.REPLACE_EXISTING);
            return "PDF generated successfully. imagesEmbedded: " + (imagePaths == null ? 0 : imagePaths.size())
                    + " fileName: " + fileName
                    + " downloadUrl: /files/pdf/" + artifactId + "/"
                    + java.net.URLEncoder.encode(fileName, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
        } catch (Exception e) {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            }
            return "Error generating PDF: " + e.getMessage();
        }
    }
    private PdfFont loadFont() throws IOException {
        String configured = System.getProperty("pdf.font.path", System.getenv("PDF_FONT_PATH"));
        String[] candidates = configured != null ? new String[]{configured} : new String[]{
                "/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
                "/Library/Fonts/Arial Unicode.ttf",
                "/usr/share/fonts/truetype/arphic/uming.ttc,0",
                "C:/Windows/Fonts/simsun.ttc,0"
        };
        for (String candidate : candidates) {
            String physicalPath = candidate.replaceFirst(",\\d+$", "");
            if (Files.isRegularFile(Path.of(physicalPath))) {
                return PdfFontFactory.createFont(candidate, PdfEncodings.IDENTITY_H,
                        PdfFontFactory.EmbeddingStrategy.FORCE_EMBEDDED);
            }
        }
        throw new IOException("未找到可嵌入的中文字体，请设置 PDF_FONT_PATH 为中文 TTF 字体路径（TTC 需附加 ,0）");
    }
}
