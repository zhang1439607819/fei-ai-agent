package com.example.feiaiagent.agent;

import java.util.regex.Pattern;

/** Detect a file-delivery request rather than treating every mention of PDF as a task. */
final class PdfDeliveryRequirement {
    private static final Pattern EXPLANATION = Pattern.compile("(?is)^\\s*(什么是|如何|怎么|怎样|为什么|解释|介绍|what\\s+is|how\\b|why\\b)");
    private static final Pattern OPT_OUT = Pattern.compile("(?is)(不需要|不要|不用|无需).{0,8}pdf|(?:no|without)\\s+(?:a\\s+)?pdf");
    private static final Pattern REQUEST = Pattern.compile("(?is)(生成|制作|创建|导出|输出|保存|提供|整理|写|做|发送|发给|交付|转成|转换|给我|以|create|generate|export|make|produce|send|convert|save|deliver).{0,60}pdf|pdf.{0,30}(生成|制作|导出|输出|发送|发给|交付|给我)");
    static boolean isRequested(String request) {
        return request != null && !EXPLANATION.matcher(request).find() && !OPT_OUT.matcher(request).find()
                && REQUEST.matcher(request).find();
    }
    private PdfDeliveryRequirement() {}
}
