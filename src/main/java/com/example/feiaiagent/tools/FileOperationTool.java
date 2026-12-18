package com.example.feiaiagent.tools;

import cn.hutool.core.io.FileUtil;
import com.example.feiaiagent.constant.FileConstant;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 文件操作工具类
 */

public class FileOperationTool {

    private final String FILE_DIR = FileConstant.FILE_SAVE_DIR + "/file";
    /**
     * 读取文件内容
     */
    @Tool(description = "Read content from a file")
    public  String readFile(@ToolParam(description = "The name of the file to read") String fileName) {
        String filePath = FILE_DIR + "/" + fileName;
        try {
            return FileUtil.readUtf8String(filePath);
        }catch (Exception e){
            return "Error reading file" + e.getMessage();
        }

    }

    /**
     * 写入文件内容
     */
    @Tool(description = "Write content to a file")
    public  String writeFile(@ToolParam(description = "The name of the file to write") String fileName,
                                   @ToolParam(description = "The content to write to the file") String content) {

        String filePath = FILE_DIR + "/" + fileName;

        try {
            // 创建目录
            FileUtil.mkdir(FILE_DIR);
            FileUtil.writeUtf8String(content, filePath);
            return "File written successfully to " + filePath;
        } catch (Exception e) {
            return "Error writing file to " + filePath + ": " + e.getMessage();
        }
    }

}
