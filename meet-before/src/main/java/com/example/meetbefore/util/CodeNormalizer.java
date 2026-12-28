package com.example.meetbefore.util;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 番号归一化工具。
 *
 * <p>规则（保持“紧缩 + 小写”，不做激进的合并）：
 * <ol>
 *   <li>转小写，去掉首尾空白；</li>
 *   <li>去掉常见视频/压缩包扩展名；</li>
 *   <li>若含 '@'，取最后一个 '@' 之后的部分（去掉 hhd800.com@、2048社区 - big2048.com@ 之类的前缀）；</li>
 *   <li>按优先级提取番号：FC2 → 日期型番号(1pondo/caribbean) → 标准番号(字母+数字)；</li>
 *   <li>提取结果去掉分隔符（- _ 空格）并小写，例如 SSIS-183 → ssis183、ipx-631ch.mp4 → ipx631；</li>
 *   <li>提取不到番号时返回空字符串（调用方走原文 LIKE 兜底）。</li>
 * </ol>
 *
 * <p>注意：不去前导 0（ABF-099 → abf099），不默认丢弃数字前缀（300MAAN-571 → 300maan571），
 * 需要时可由 {@link #core(String)} 生成“去掉数字前缀”的候选码一起参与匹配。
 */
public final class CodeNormalizer {

    private static final String[] EXTS = {
            ".mp4", ".mkv", ".avi", ".wmv", ".mov", ".rmvb", ".ts", ".m4v", ".flv",
            ".iso", ".torrent", ".mpg", ".mpeg", ".webm", ".bik", ".zip", ".rar", ".7z"
    };

    /** FC2-PPV-3182226 / FC2PPV-3182226 / fc2 ppv 3182226 */
    private static final Pattern FC2 = Pattern.compile("fc2[\\s_-]*ppv[\\s_-]*(\\d{3,10})");

    /** 1pondo / caribbean / 10musume：081614-668、103114_913 */
    private static final Pattern DATE_CODE = Pattern.compile("(?<!\\d)(\\d{6})[-_](\\d{3})(?!\\d)");

    /** 标准番号：可选数字前缀 + 2~10 位字母 + 可选分隔符 + 2~6 位数字 */
    private static final Pattern STD =
            Pattern.compile("(\\d{0,4})(?<![a-z])([a-z]{2,10})[\\s_-]?(\\d{2,6})(?!\\d)");

    private CodeNormalizer() {
    }

    /**
     * 归一化标题，提取不到番号时返回空字符串。
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return "";
        }
        s = stripExtension(s);

        // 优先用 '@' 之后的部分（去掉站点前缀），提取失败再退回整串
        int at = s.lastIndexOf('@');
        if (at >= 0 && at < s.length() - 1) {
            String tail = extract(s.substring(at + 1));
            if (!tail.isEmpty()) {
                return tail;
            }
        }
        return extract(s);
    }

    /**
     * 去掉归一化番号开头的数字前缀：300maan571 → maan571。
     * 用于“忽略数字前缀”的可选匹配模式。
     */
    public static String core(String code) {
        if (code == null || code.isEmpty()) {
            return "";
        }
        int i = 0;
        while (i < code.length() && Character.isDigit(code.charAt(i))) {
            i++;
        }
        return i >= code.length() ? code : code.substring(i);
    }

    /**
     * 去掉归一化番号数字部分的前导 0：abf099 → abf99（可选匹配模式）。
     */
    public static String stripLeadingZeros(String code) {
        if (code == null || code.isEmpty()) {
            return "";
        }
        int i = code.length();
        while (i > 0 && Character.isDigit(code.charAt(i - 1))) {
            i--;
        }
        String letters = code.substring(0, i);
        String digits = code.substring(i);
        if (digits.isEmpty()) {
            return code;
        }
        int j = 0;
        while (j < digits.length() - 1 && digits.charAt(j) == '0') {
            j++;
        }
        return letters + digits.substring(j);
    }

    private static String stripExtension(String s) {
        for (String ext : EXTS) {
            if (s.endsWith(ext) && s.length() > ext.length()) {
                return s.substring(0, s.length() - ext.length());
            }
        }
        return s;
    }

    /**
     * 在字符串中提取番号；同一条字符串里出现多个候选时取最后一个
     * （文件名里站点前缀如 hhd800.com_myba-059 会先匹配到 hhd800，取最后一个更稳）。
     */
    private static String extract(String s) {
        String last = null;

        Matcher m = FC2.matcher(s);
        while (m.find()) {
            last = "fc2ppv" + m.group(1);
        }
        if (last != null) {
            return last;
        }

        m = DATE_CODE.matcher(s);
        while (m.find()) {
            last = m.group(1) + m.group(2);
        }
        if (last != null) {
            return last;
        }

        m = STD.matcher(s);
        while (m.find()) {
            last = m.group(1) + m.group(2) + m.group(3);
        }
        return last == null ? "" : last;
    }
}
