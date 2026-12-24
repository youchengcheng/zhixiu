package com.ycc.zhixiucloud.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ycc.zhixiucloud.dto.AiFormDraft;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 边收边解析工单草稿的流式 JSON：字段闭合即可交给前端，无需等整段生成完。 */
public final class DraftJsonStream {

    /** 只匹配已闭合的顶层字段值（字符串或纯数字），未写完的字段不会命中。 */
    private static final Pattern FIELD = Pattern.compile(
            "\"(categoryId|categoryPath|title|description|urgency|faultDuration|affectScope|safetyFlag|deviceInfo)\""
                    + "\\s*:\\s*(\"(?:\\\\.|[^\"\\\\])*\"|\\d+)");

    /** 匹配仍在输出、尚未闭合的字符串字段，用于把前缀实时交给前端逐字填入。 */
    private static final Pattern OPEN_FIELD = Pattern.compile(
            "\"(categoryId|categoryPath|title|description|urgency|faultDuration|affectScope|safetyFlag|deviceInfo)\""
                    + "\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)$");

    private final ObjectMapper objectMapper;
    private final StringBuilder raw = new StringBuilder();
    private final Map<String, String> fields = new LinkedHashMap<>();
    private boolean updated;

    public DraftJsonStream(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 追加一个流式分片，并收集其中已完成的字段。
     *
     * @param delta 模型返回的增量文本
     */
    public void accept(String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        raw.append(delta);
        Map<String, String> snapshot = snapshot();
        if (!snapshot.equals(fields)) {
            fields.clear();
            fields.putAll(snapshot);
            updated = true;
        }
    }

    /**
     * 当前已能看到的所有字段：闭合字段取完整值，正在输出的字段取已有前缀。
     *
     * @return 字段名到当前文本的映射
     */
    private Map<String, String> snapshot() {
        String text = raw.toString();
        Map<String, String> result = new LinkedHashMap<>();
        Matcher closed = FIELD.matcher(text);
        while (closed.find()) {
            result.put(closed.group(1), unquote(closed.group(2)));
        }
        Matcher open = OPEN_FIELD.matcher(text);
        while (open.find()) {
            result.computeIfAbsent(open.group(1), key -> decode(open.group(2)));
        }
        return result;
    }

    /**
     * 取走「自上次调用后是否有新字段完成」的标记。
     *
     * @return true 表示有新字段，可以推送前端
     */
    public boolean consumeUpdated() {
        boolean result = updated;
        updated = false;
        return result;
    }

    /**
     * 已完成字段的快照，供前端逐字段渲染。
     *
     * @return 字段名到原文的只读副本
     */
    public Map<String, String> fields() {
        return Map.copyOf(fields);
    }

    /**
     * 解析完整草稿对象。
     *
     * <p>模型可能夹带代码围栏或解释文字，这里只取第一个大括号到最后一个大括号；
     * 流被预算截断、输出非法时返回 null，由调用方用已完成字段或规则兜底。</p>
     *
     * @return 完整草稿，不可解析时为 null
     */
    public AiFormDraft parse() {
        String json = raw.toString().strip()
                .replaceAll("^```(?:json)?", "").replaceAll("```$", "").strip();
        int start = json.indexOf('{');
        int end = json.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return objectMapper.readValue(json.substring(start, end + 1), AiFormDraft.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static String unquote(String literal) {
        if (!literal.startsWith("\"")) {
            return literal;
        }
        return decode(literal.substring(1, literal.length() - 1));
    }

    /** 还原 JSON 字符串里的转义，供闭合值与未闭合前缀共用。 */
    private static String decode(String body) {
        StringBuilder builder = new StringBuilder(body.length());
        for (int index = 0; index < body.length(); index++) {
            char current = body.charAt(index);
            if (current != '\\' || index + 1 >= body.length()) {
                builder.append(current);
                continue;
            }
            char next = body.charAt(++index);
            switch (next) {
                case 'n' -> builder.append('\n');
                case 't' -> builder.append('\t');
                case 'r' -> builder.append('\r');
                case 'b' -> builder.append('\b');
                case 'f' -> builder.append('\f');
                case 'u' -> {
                    if (index + 4 >= body.length()) {
                        break;
                    }
                    try {
                        builder.append((char) Integer.parseInt(body.substring(index + 1, index + 5), 16));
                        index += 4;
                    } catch (NumberFormatException ignored) {
                        builder.append(next);
                    }
                }
                default -> builder.append(next);
            }
        }
        return builder.toString();
    }
}
