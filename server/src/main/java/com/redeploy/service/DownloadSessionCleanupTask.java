package com.redeploy.service;

import com.redeploy.model.DownloadSession;
import com.redeploy.repository.DownloadSessionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;

/**
 * 远端文件下载清理：
 *  - 启动期（10 分钟一次轮询）扫 stale downloading 标 failed（崩溃恢复）
 *  - 只保留最近 N 条会话（默认 30），更早的记录连同落盘文件一起删除
 *  - 每次下载成功后立即执行一次，避免超出上限的记录长时间滞留
 */
@Component
public class DownloadSessionCleanupTask {

    private static final Logger log = LoggerFactory.getLogger(DownloadSessionCleanupTask.class);

    private final DownloadSessionMapper sessionMapper;
    private final int retentionCount;

    public DownloadSessionCleanupTask(DownloadSessionMapper sessionMapper,
                                       @Value("${redeploy.download.retention-count:30}") int retentionCount) {
        this.sessionMapper = sessionMapper;
        this.retentionCount = retentionCount;
    }

    /**
     * 启动期 + 10 分钟兜底：把卡在 downloading 状态超过 1 小时的 session 标 failed。
     * 避免 agent 崩了 server 不知道，session 永远不结束。
     */
    @Scheduled(initialDelay = 60_000, fixedDelay = 600_000)
    public void markStaleAsFailed() {
        try {
            LocalDateTime cutoff = LocalDateTime.now().minusHours(1);
            int n = sessionMapper.markStaleDownloadingAsFailed(cutoff);
            if (n > 0) {
                log.warn("已把 {} 个 stale downloading session 标为 FAILED（updated_at < {}）", n, cutoff);
            }
        } catch (Exception e) {
            log.error("扫描 stale downloading session 失败", e);
        }
    }

    @Scheduled(cron = "0 0 4 * * ?")
    public void scheduledCleanup() {
        pruneToLatest();
    }

    /** 只保留最近 retentionCount 条会话，其余记录和落盘文件全部删除。 */
    public void pruneToLatest() {
        try {
            var stale = sessionMapper.listBeyondLatest(retentionCount);
            if (stale.isEmpty()) {
                return;
            }
            int deletedFiles = 0;
            for (DownloadSession s : stale) {
                if (deleteLocalFile(s.getLocalPath())) {
                    deletedFiles++;
                }
                sessionMapper.deleteById(s.getId());
            }
            log.info("下载会话清理完成: 保留最近 {} 条，删除 {} 条记录 / {} 个文件",
                    retentionCount, stale.size(), deletedFiles);
        } catch (Exception e) {
            log.error("下载会话清理失败", e);
        }
    }

    private boolean deleteLocalFile(String localPath) {
        if (localPath == null || localPath.isBlank()) {
            return false;
        }
        try {
            Path p = Paths.get(localPath);
            boolean deleted = Files.deleteIfExists(p);
            Path parent = p.getParent();
            if (parent != null && Files.isDirectory(parent)) {
                try {
                    Files.deleteIfExists(parent);
                } catch (Exception ignored) {
                    // 目录非空（理论上不会）时忽略
                }
            }
            return deleted;
        } catch (Exception e) {
            log.warn("删除旧下载文件失败: {}", localPath, e);
            return false;
        }
    }
}
