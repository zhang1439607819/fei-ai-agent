package com.example.feiaiagent.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ResourceDownloadToolTest {

    @Test
    public void testDownloadResource() {
        ResourceDownloadTool tool = new ResourceDownloadTool();
        String url = "https://images.unsplash.com/photo-1788721739656-9feb7b519cc2?q=80&w=987&auto=format&fit=crop&ixlib=rb-4.1.0&ixid=NHwxMjA3fDA%3D";
        String fileName = "test.png";
        String result = tool.downloadResource(url, fileName);
        assertNotNull(result);
    }
}