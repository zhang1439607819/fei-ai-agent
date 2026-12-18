package com.example.imagesearchmcpserver.tools;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;


@Service
public class ImageSearchTool {

    // 替换为你在 Unsplash Developers 后台获取的 Access Key
    private static final String ACCESS_KEY = System.getenv("UNSPLASH_ACCESS_KEY");

    // Unsplash 搜索照片的官方接口
    private static final String API_URL = "https://api.unsplash.com/search/photos";

    @Tool(description = "Search images from web")
    public String searchImages(@ToolParam(description = "search query keyword") String query) {
        if (StrUtil.isBlank(ACCESS_KEY)) return "Error search image: UNSPLASH_ACCESS_KEY is not configured";
        try {
            return String.join(",", searchMediumImages(query));
        } catch (Exception e) {
            return "Error search image: " + e.getMessage();
        }
    }

    /**
     * 搜索图片并返回 medium/regular 尺寸的图片 URL 列表
     */
    public List<String> searchMediumImages(String query) {
        // 1. 设置鉴权 Header：Unsplash 要求 Client-ID 格式
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Client-ID " + ACCESS_KEY);

        // 2. 设置查询参数（Unsplash 使用 query 关键字，可附加 per_page 控制数量）
        Map<String, Object> params = new HashMap<>();
        params.put("query", query);
        params.put("per_page", 10); // 建议显式指定，避免默认返回过少

        // 3. 发送 GET 请求
        String response = HttpUtil.createGet(API_URL)
                .timeout(12000)
                .addHeaders(headers)
                .form(params)
                .execute()
                .body();

        // 4. 解析响应：Unsplash 的搜索结果在 "results" 数组中
        //    每个结果是一个照片对象，包含 "urls" 字段，其中 "regular" 为中等尺寸
        return JSONUtil.parseObj(response)
                .getJSONArray("results")
                .stream()
                .map(photoObj -> (JSONObject) photoObj)
                .map(photoObj -> photoObj.getJSONObject("urls"))
                .map(urls -> urls.getStr("regular")) // 也可改为 "small" 或 "full"
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toList());
    }
}