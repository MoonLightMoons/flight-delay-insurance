package com.flightdelayinsurance.module.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.regex.Pattern;

/** 只解析答复与可选附件。业务事实由各入口按本轮证据核验。 */
public final class AgentReply {
    private AgentReply() {}

    public static final String CONVERSATION = """
            日常交流、能力说明和澄清直接用简短纯文本自然回复。无需检索，不列序号、日期范围或带数字的示例。
            与服务无关的任务简短说明能力边界。若同时提出业务问题，请处理实际问题。
            不要输出分类标签。无工具证据时不陈述具体业务结论、数字、金额、账户状态或引用。
            """;

    private static final ObjectMapper JSON = new ObjectMapper();

    static boolean needsEvidence(String content) {
        return direct(parse(content,JSON)).isBlank();
    }

    // 仅检查无依据的输出，不分析用户问法。
    private static final Pattern UNSUPPORTED = Pattern.compile(
            "[\\p{N}￥¥$%％]|[零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟萬億]+[元圆块角分天小时班份笔]|"
            + "百分之|免保费|已到账|已入账|已赔付|已拒赔|已支付|已投保|已退款|必赔|一定赔|保证赔|https?://");

    public static String direct(JsonNode reply) {
        String text=reply.path("answer").asText("").strip();
        if (text.length()>600 || !reply.path("citations").isMissingNode()
                && (!reply.path("citations").isArray() || !reply.path("citations").isEmpty())) return "";
        return UNSUPPORTED.matcher(java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC)).find() ? "" : text;
    }

    /** 兼容模型直接输出 JSON、带代码块或纯文本三种情况。 */
    public static ObjectNode parse(String content, ObjectMapper json) {
        if (content == null || content.isBlank()) return json.createObjectNode();
        String text = content.strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start == 0 || text.startsWith("```")) {
            if (start<0 || end<=start) return json.createObjectNode();
            try {
                JsonNode node = json.readTree(text.substring(start, end + 1));
                if (node != null && node.isObject()) return (ObjectNode) node;
            } catch (IOException ignored) {
                return json.createObjectNode();
            }
        }
        ObjectNode out = json.createObjectNode();
        out.put("answer", text);
        return out;
    }

}
