package com.example.meetbefore.service;

import com.example.meetbefore.db.Db;
import com.example.meetbefore.repository.NeedViewRepository;
import com.example.meetbefore.util.CodeNormalizer;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 采集记录写入（need_view：标题 + 番号 + 磁力链接 + 来源页）。
 * 仅作记录/审计，不参与去重；同一番号/标题只保留一条。
 */
public final class NeedViewService {

    public static final class Item {
        public final String title;
        public final String magnet;
        public final String sourceUrl;

        public Item(String title, String magnet, String sourceUrl) {
            this.title = title;
            this.magnet = magnet;
            this.sourceUrl = sourceUrl;
        }
    }

    /** @return [received, inserted, skipped] */
    public int[] save(List<Item> items) throws Exception {
        if (items == null || items.isEmpty()) {
            return new int[]{0, 0, 0};
        }

        List<Item> valid = new ArrayList<>();
        Set<String> titles = new LinkedHashSet<>();
        Set<String> codes = new LinkedHashSet<>();
        Set<String> seenTitles = new HashSet<>();
        Set<String> seenCodes = new HashSet<>();

        for (Item item : items) {
            if (item == null || item.title == null || item.title.trim().isEmpty()) {
                continue;
            }
            String title = item.title.trim();
            if (title.length() > 100) {
                title = title.substring(0, 100); // need_view.title 为 varchar(100)
            }
            String code = CodeNormalizer.normalize(title);
            if (!seenTitles.add(title)) {
                continue;
            }
            if (!code.isEmpty() && !seenCodes.add(code)) {
                continue;
            }
            valid.add(new Item(title, truncate(item.magnet, 1024), truncate(item.sourceUrl, 512)));
            titles.add(title);
            if (!code.isEmpty()) {
                codes.add(code);
            }
        }

        int received = items.size();
        if (valid.isEmpty()) {
            return new int[]{received, 0, received};
        }

        try (Connection conn = Db.getConnection()) {
            Set<String> existingTitles = NeedViewRepository.findExistingTitles(conn, titles);
            Set<String> existingCodes = NeedViewRepository.findExistingCodes(conn, codes);

            List<Object[]> args = new ArrayList<>();
            for (Item item : valid) {
                String code = CodeNormalizer.normalize(item.title);
                if (existingTitles.contains(item.title)) {
                    continue;
                }
                if (!code.isEmpty() && existingCodes.contains(code)) {
                    continue;
                }
                args.add(new Object[]{item.title, code, item.magnet, item.sourceUrl});
            }

            int inserted = args.isEmpty() ? 0 : NeedViewRepository.batchInsert(conn, args);
            return new int[]{received, inserted, received - inserted};
        }
    }

    /** 解析请求体 items 数组 */
    public static List<Item> parseItems(Object parsed) {
        List<Item> items = new ArrayList<>();
        if (!(parsed instanceof Map)) {
            return items;
        }
        Object raw = ((Map<?, ?>) parsed).get("items");
        if (!(raw instanceof List)) {
            return items;
        }
        for (Object o : (List<?>) raw) {
            if (!(o instanceof Map)) {
                continue;
            }
            Map<?, ?> m = (Map<?, ?>) o;
            items.add(new Item(str(m.get("title")), str(m.get("magnet")), str(m.get("sourceUrl"))));
        }
        return items;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
