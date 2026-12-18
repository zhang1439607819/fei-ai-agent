package com.example.feiaiagent.tools;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 网页抓取工具
 */
public class WebScrapingTool {
    @Tool(description = "Scrape information from a web page")
    public String scrapeWebPage(@ToolParam(description = "The URL of the web page to scrape") String url){
        Document document = null;
        try {
            document = Jsoup.connect(url).timeout(12000).get();
            return document.html();
        } catch (Exception e) {
            return "Error scraping web page: " + e.getMessage();
        }

    }
}
