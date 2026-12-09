package com.redeploy.service;

import com.redeploy.model.Artifact;
import com.redeploy.repository.ArtifactMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Optional;

@Service
public class ArtifactService {

    private static final Logger log = LoggerFactory.getLogger(ArtifactService.class);

    @Autowired
    private ArtifactMapper artifactMapper;

    @Value("${redeploy.upload-dir:./data/uploads}")
    private String uploadDir;

    @Value("${redeploy.artifact.retention-count:30}")
    private int retentionCount;

    public Artifact storeArtifact(MultipartFile file) throws IOException {
        Path uploadPath = Paths.get(uploadDir);
        if (!Files.exists(uploadPath)) {
            Files.createDirectories(uploadPath);
        }

        String filename = file.getOriginalFilename();
        String storedFilename = System.currentTimeMillis() + "_" + filename;
        Path filePath = uploadPath.resolve(storedFilename);
        
        file.transferTo(filePath.toFile());

        String md5 = calculateMD5(filePath);

        Artifact artifact = new Artifact();
        artifact.setFilename(filename);
        artifact.setFilePath(filePath.toString());
        artifact.setFileSize(file.getSize());
        artifact.setMd5(md5);

        artifactMapper.insert(artifact);
        return artifact;
    }

    public void deleteArtifactFile(Artifact artifact) {
        try {
            Path filePath = Paths.get(artifact.getFilePath());
            Files.deleteIfExists(filePath);
        } catch (IOException e) {
            // Log error but don't fail
        }
    }

    /**
     * Register an already-downloaded file (e.g. from Jenkins) as an artifact in DB.
     * Skips insertion if a record with the same file path already exists.
     */
    public Artifact registerArtifact(File file) {
        try {
            String absPath = file.getAbsolutePath();
            Optional<Artifact> existing = artifactMapper.findByFilePath(absPath);
            if (existing.isPresent()) {
                // 重新下载同一个产物时刷新排序时间，避免刚登记就被保留策略当成旧产物删掉
                artifactMapper.touchUploadedAt(existing.get().getId());
                return existing.get();
            }
            Artifact artifact = new Artifact();
            artifact.setFilename(file.getName());
            artifact.setFilePath(absPath);
            artifact.setFileSize(file.length());
            artifact.setMd5(calculateMD5(file.toPath()));
            artifactMapper.insert(artifact);
            return artifact;
        } catch (Exception e) {
            // Don't fail deployment because of DB registration
            return null;
        }
    }

    /**
     * 只保留最近 retentionCount 条构建产物，更早的记录和文件一起删除。
     * 部署登记产物后立即调用；另每天凌晨兜底清理一次。
     */
    public void pruneToLatest() {
        try {
            List<Artifact> all = artifactMapper.findAll();
            int removed = 0;
            for (int i = retentionCount; i < all.size(); i++) {
                Artifact artifact = all.get(i);
                deleteArtifactFile(artifact);
                artifactMapper.deleteById(artifact.getId());
                removed++;
            }
            if (removed > 0) {
                log.info("构建产物清理完成: 保留最近 {} 条，删除 {} 条（含文件）", retentionCount, removed);
            }
        } catch (Exception e) {
            log.warn("构建产物清理失败: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "0 30 3 * * ?")
    public void scheduledPrune() {
        pruneToLatest();
    }

    private String calculateMD5(Path filePath) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] fileBytes = Files.readAllBytes(filePath);
            byte[] digest = md.digest(fileBytes);
            
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("MD5 algorithm not found", e);
        }
    }
}
