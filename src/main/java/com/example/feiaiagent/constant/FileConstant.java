package com.example.feiaiagent.constant;

/**
 * 文件常量
 */
public interface FileConstant {
    /**
     * 文件保存目录
     */
    String FILE_SAVE_DIR = System.getProperty("file.storage-dir",
            System.getenv().getOrDefault("FILE_STORAGE_DIR", System.getProperty("user.dir") + "/tmp"));
}

