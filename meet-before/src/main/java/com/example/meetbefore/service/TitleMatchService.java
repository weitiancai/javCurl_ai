package com.example.meetbefore.service;

import com.example.meetbefore.db.Db;
import com.example.meetbefore.repository.MenuRepository;
import com.example.meetbefore.util.CodeNormalizer;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 批量去重判断（只查 menu 表 = 已下载入库的影片）。
 *
 * <p>判定顺序：
 * <ol>
 *   <li>番号归一化（CodeNormalizer：紧缩 + 小写）；</li>
 *   <li>EXACT：code_norm IN (...) 一次查一批，走普通索引；</li>
 *   <li>FULLTEXT：未命中的番号用 ngram 全文索引兜底，并要求候选包含查询番号（防误判）；</li>
 *   <li>LIKE：提取不到番号的标题（如欧美片名）按原文 LOWER(title) LIKE 兜底；</li>
 *   <li>都没有 → 不存在，需要采集。</li>
 * </ol>
 */
public final class TitleMatchService {

    private final AppConfig config;
    private final CodeNormSyncService syncService;

    public TitleMatchService(AppConfig config, CodeNormSyncService syncService) {
        this.config = config;
        this.syncService = syncService;
    }

    /** 单个标题的判定结果 */
    public static final class Result {
        public final String input;
        public final String code;
        public final boolean exists;
        public final String matchType;
        public final String matchedTitle;

        Result(String input, String code, boolean exists, String matchType, String matchedTitle) {
            this.input = input;
            this.code = (code == null || code.isEmpty()) ? null : code;
            this.exists = exists;
            this.matchType = matchType;
            this.matchedTitle = matchedTitle;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("input", input);
            m.put("code", code);
            m.put("exists", exists);
            m.put("matchType", matchType);
            m.put("matchedTitle", matchedTitle);
            return m;
        }
    }

    public List<Result> check(List<String> titles) throws Exception {
        // 先把 collect.py 刚写入、还没归一化的记录补上，保证判断是最新状态
        syncService.syncIncremental();

        int size = titles.size();
        String[] codes = new String[size];
        List<List<String>> candidates = new ArrayList<>(size);
        Set<String> allCodes = new LinkedHashSet<>();

        for (int i = 0; i < size; i++) {
            String code = CodeNormalizer.normalize(titles.get(i));
            codes[i] = code;
            List<String> cands = new ArrayList<>(2);
            if (!code.isEmpty()) {
                cands.add(code);
                if (config.ignoreNumericPrefix) {
                    String core = CodeNormalizer.core(code);
                    if (!core.isEmpty() && !core.equals(code)) {
                        cands.add(core);
                    }
                }
                if (config.stripLeadingZeros) {
                    String stripped = CodeNormalizer.stripLeadingZeros(code);
                    if (!stripped.isEmpty() && !cands.contains(stripped)) {
                        cands.add(stripped);
                    }
                }
                allCodes.addAll(cands);
            }
            candidates.add(cands);
        }

        try (Connection conn = Db.getConnection()) {
            // 1) 精确批量查询
            Map<String, String> exact = allCodes.isEmpty()
                    ? new HashMap<>() : MenuRepository.findByCodes(conn, allCodes);

            List<Result> results = new ArrayList<>(size);
            Map<String, String> fulltextCache = new HashMap<>();

            for (int i = 0; i < size; i++) {
                String input = titles.get(i);
                String code = codes[i];
                String matchedTitle = null;
                String matchType = "NONE";

                // 2) 精确命中
                for (String cand : candidates.get(i)) {
                    if (exact.containsKey(cand)) {
                        matchedTitle = exact.get(cand);
                        matchType = "EXACT";
                        break;
                    }
                }

                // 3) 全文检索兜底（候选番号必须“包含”查询番号才认可）
                if (matchedTitle == null && config.fulltextEnabled) {
                    for (String cand : candidates.get(i)) {
                        String hit = fulltextCache.get(cand);
                        if (hit == null && !fulltextCache.containsKey(cand)) {
                            hit = fulltextLookup(conn, cand);
                            fulltextCache.put(cand, hit);
                        }
                        if (hit != null) {
                            matchedTitle = hit;
                            matchType = "FULLTEXT";
                            break;
                        }
                    }
                }

                // 4) 无番号标题走原文 LIKE
                if (matchedTitle == null && code.isEmpty()
                        && input != null && input.trim().length() >= config.likeMinLength) {
                    matchedTitle = MenuRepository.likeSearch(conn, input);
                    if (matchedTitle != null) {
                        matchType = "LIKE";
                    }
                }

                results.add(new Result(input, code, matchedTitle != null, matchType, matchedTitle));
            }
            return results;
        }
    }

    /** 全文检索 + 包含校验，返回命中的 menu.title */
    private String fulltextLookup(Connection conn, String code) throws Exception {
        if (code.length() < 2) {
            return null;
        }
        Map<String, String> candidates = MenuRepository.fulltextSearch(conn, code);
        for (Map.Entry<String, String> entry : candidates.entrySet()) {
            String candidate = entry.getKey();
            // 只认“以查询番号结尾”的候选：
            //   300maan571 命中 maan571（同一支影片的不同前缀写法，避免重复采集）
            //   abf0990   不命中 abf09  （位数不同的其实是另一支影片，避免误判）
            if (candidate != null && candidate.endsWith(code)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
