package com.example.meetbefore.service;

import com.example.meetbefore.db.Db;
import com.example.meetbefore.repository.MenuRepository;
import com.example.meetbefore.repository.NeedViewRepository;
import com.example.meetbefore.util.CodeNormalizer;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * code_norm 归一化字段同步：
 * <ul>
 *   <li>启动时全量补齐一次（只处理 code_norm IS NULL 的记录）；</li>
 *   <li>后台线程定时增量同步（默认 5 分钟），把 collect.py 新写入的 menu 记录补上番号；</li>
 *   <li>每次批量去重前再做一次轻量增量同步，保证“刚下载完就采集”也能命中。</li>
 * </ul>
 * 提取不到番号的记录写入空串 ''，避免每次重复扫描。
 */
public final class CodeNormSyncService {

    private final AppConfig config;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile String lastSyncAt;
    private volatile long lastSyncRows;

    public CodeNormSyncService(AppConfig config) {
        this.config = config;
    }

    /** 启动后台定时同步线程 */
    public void startScheduler() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(config.syncIntervalMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    int rows = syncAll();
                    if (rows > 0) {
                        Log.info("定时同步完成，menu 新增归一化 " + rows + " 条");
                    }
                } catch (Exception e) {
                    Log.warn("定时同步失败: " + e);
                }
            }
        }, "code-norm-sync");
        t.setDaemon(true);
        t.start();
    }

    /** 全量同步（启动 / 管理接口） */
    public int syncAll() {
        int rows = syncMenu(Integer.MAX_VALUE);
        syncNeedView();
        return rows;
    }

    /** 批量去重前的轻量增量同步（有上限，避免拖慢接口） */
    public void syncIncremental() {
        try {
            syncMenu(config.syncBatchSize * 5);
        } catch (Exception e) {
            Log.warn("增量同步失败: " + e);
        }
    }

    private int syncMenu(int maxRows) {
        try {
            // 启动全量同步期间若有批量判断进来，最多等 3 秒，避免用未同步完的数据做判断
            if (!lock.tryLock(3, TimeUnit.SECONDS)) {
                return 0;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
        int total = 0;
        try (Connection conn = Db.getConnection()) {
            while (total < maxRows) {
                int limit = (int) Math.min(config.syncBatchSize, maxRows - total);
                List<Object[]> pending = MenuRepository.findPending(conn, limit);
                if (pending.isEmpty()) {
                    break;
                }
                List<Object[]> args = new ArrayList<>(pending.size());
                for (Object[] row : pending) {
                    long id = (Long) row[0];
                    String title = (String) row[1];
                    args.add(new Object[]{CodeNormalizer.normalize(title), id});
                }
                MenuRepository.batchUpdateCodeNorm(conn, args);
                total += pending.size();
                if (pending.size() < limit) {
                    break;
                }
            }
            if (total > 0) {
                lastSyncAt = String.valueOf(System.currentTimeMillis());
                lastSyncRows = total;
                Log.info("menu.code_norm 同步 " + total + " 条");
            }
            return total;
        } catch (Exception e) {
            Log.warn("menu 同步失败: " + e);
            return total;
        } finally {
            lock.unlock();
        }
    }

    private void syncNeedView() {
        try (Connection conn = Db.getConnection()) {
            List<Object[]> pending = NeedViewRepository.findPending(conn, 2000);
            if (pending.isEmpty()) {
                return;
            }
            List<Object[]> args = new ArrayList<>(pending.size());
            for (Object[] row : pending) {
                long id = (Long) row[0];
                String title = (String) row[1];
                args.add(new Object[]{CodeNormalizer.normalize(title), id});
            }
            NeedViewRepository.batchUpdateCodeNorm(conn, args);
            Log.info("need_view.code_norm 同步 " + pending.size() + " 条");
        } catch (Exception e) {
            Log.warn("need_view 同步失败: " + e);
        }
    }

    public String getLastSyncAt() {
        return lastSyncAt;
    }

    public long getLastSyncRows() {
        return lastSyncRows;
    }
}
