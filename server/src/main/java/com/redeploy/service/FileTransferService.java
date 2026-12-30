package com.redeploy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class FileTransferService {

    private static final Logger log = LoggerFactory.getLogger(FileTransferService.class);
    private static final int CHUNK_SIZE = 5 * 1024 * 1024; // 5MB
    private static final long SESSION_TTL_MS = 60L * 60 * 1000; // 与 agent 端 1 小时会话 TTL 对齐

    @Autowired
    private AgentHttp agentHttp;

    // 仅用于 chunk 分片上传：multipart 明文直发，严禁带 X-Payload-Version（agent 端 /chunk 豁免加密）
    private final RestTemplate restTemplate;

    /**
     * 未完成的上传会话：(agent host:port | 文件 md5 | 文件名) → 会话。
     * 只存在 server 内存中，server 重启即丢失（下次自然退回全量上传）。agent 端会话 1 小时过期。
     */
    private final Map<String, UploadSessionState> resumableSessions = new ConcurrentHashMap<>();

    public FileTransferService() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(120_000);
        this.restTemplate = new RestTemplate(factory);
    }

    public boolean uploadFileToAgent(String agentHost, int agentPort, String agentToken,
                                     File file, String filename, boolean resume) {
        try {
            String baseUrl = String.format("http://%s:%d", agentHost, agentPort);
            String md5 = calculateMD5(file);
            long fileSize = file.length();
            String key = agentHost + ":" + agentPort + "|" + md5 + "|" + filename;

            purgeExpiredSessions();

            if (resume) {
                ResumeOutcome outcome = tryResume(baseUrl, agentToken, key, file, filename, md5, fileSize);
                if (outcome == ResumeOutcome.DONE) {
                    return true;
                }
                if (outcome == ResumeOutcome.FAILED) {
                    return false;
                }
                log.info("[Upload] 未找到可续传会话，{} 改为全量上传", filename);
            }

            return startFreshUpload(baseUrl, agentToken, key, file, filename, md5, fileSize);
        } catch (Exception e) {
            log.error("Failed to upload file to agent", e);
            return false;
        }
    }

    /** 全新上传：init → 全部分片 → complete。失败时保留会话，供下次勾选「断点续传」时续传。 */
    private boolean startFreshUpload(String baseUrl, String agentToken, String key,
                                     File file, String filename, String md5, long fileSize) {
        Map<String, Object> initRequest = new HashMap<>();
        initRequest.put("filename", filename);
        initRequest.put("file_size", fileSize);
        initRequest.put("md5", md5);

        String initUrl = baseUrl + "/api/upload/init";
        log.info("[Upload] POST {} filename={} size={} md5={}", initUrl, filename, fileSize, md5);
        UploadInitResponse init = agentHttp.postJson(initUrl, agentToken, initRequest, UploadInitResponse.class);
        String uploadId = init.getUploadId();
        int chunkSize = init.getChunkSize() > 0 ? init.getChunkSize() : CHUNK_SIZE;
        log.info("[Upload] Init response uploadId={} chunkSize={}", uploadId, chunkSize);

        UploadSessionState state = new UploadSessionState(uploadId, chunkSize, filename, fileSize, md5);
        state.inUse = true;
        resumableSessions.put(key, state);
        try {
            uploadChunks(file, baseUrl, agentToken, uploadId, chunkSize, new HashSet<>());
            agentHttp.postEmpty(baseUrl + "/api/upload/" + uploadId + "/complete", agentToken);
            resumableSessions.remove(key, state);
            log.info("Successfully uploaded file {} to agent", filename);
            return true;
        } catch (Exception e) {
            // 分片失败后不再用同一 seq 重试：agent 的 Received 是 append 列表且 complete 按 len(Received) 重组，
            // 重复 seq 会让重组算错。这里保留会话，由下次续传先查 status 再只补缺失分片。
            log.warn("[Upload] 上传中断，保留会话可续传 uploadId={} filename={} error={}",
                    uploadId, filename, e.getMessage());
            return false;
        } finally {
            state.inUse = false;
        }
    }

    /** 续传：查 agent 会话状态 → 校验 → 只补缺失分片 → complete。 */
    private ResumeOutcome tryResume(String baseUrl, String agentToken, String key,
                                    File file, String filename, String md5, long fileSize) {
        UploadSessionState state = resumableSessions.get(key);
        if (state == null) {
            return ResumeOutcome.NOT_RESUMABLE;
        }
        synchronized (state) {
            if (state.inUse) {
                // 同一目标机同一构建物已有正在进行的上传，本次退回全量
                return ResumeOutcome.NOT_RESUMABLE;
            }
            state.inUse = true;
        }

        try {
            String statusUrl = baseUrl + "/api/upload/" + state.uploadId + "/status";
            Map<?, ?> status;
            try {
                status = agentHttp.getJson(statusUrl, agentToken, Map.class);
            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 404) {
                    // agent 重启或会话超过 1 小时：会话已不存在，重新全量
                    log.info("[Upload] 续传会话已失效（agent 重启或超过 1 小时），改为全量上传");
                    resumableSessions.remove(key, state);
                    return ResumeOutcome.NOT_RESUMABLE;
                }
                log.warn("[Upload] 续传状态查询失败 HTTP {}，保留会话供下次重试", e.getStatusCode().value());
                return ResumeOutcome.FAILED;
            } catch (Exception e) {
                log.warn("[Upload] 续传状态查询失败，保留会话供下次重试: {}", e.getMessage());
                return ResumeOutcome.FAILED;
            }

            if (!matchesStatus(status, state)) {
                log.info("[Upload] 续传会话与当前构建物不一致，改为全量上传");
                resumableSessions.remove(key, state);
                return ResumeOutcome.NOT_RESUMABLE;
            }
            if (Boolean.TRUE.equals(status.get("complete"))) {
                // 上次 complete 实际已成功只是响应丢了：agent 已删除分片，不能再调 complete
                log.info("[Upload] agent 已完成该文件上传，跳过续传 uploadId={}", state.uploadId);
                resumableSessions.remove(key, state);
                return ResumeOutcome.DONE;
            }

            int totalChunks = (int) Math.ceil((double) fileSize / state.chunkSize);
            Set<Integer> received = parseReceived(status, totalChunks);
            if (received == null) {
                // 已收分片重复/越界，agent 的 len(Received) 会与总分片数不符，无法安全续传
                log.info("[Upload] agent 会话分片记录异常，改为全量上传 uploadId={}", state.uploadId);
                resumableSessions.remove(key, state);
                return ResumeOutcome.NOT_RESUMABLE;
            }

            log.info("[Upload] 续传 uploadId={} 已收 {}/{} 个分片", state.uploadId, received.size(), totalChunks);
            uploadChunks(file, baseUrl, agentToken, state.uploadId, state.chunkSize, received);

            // 补传后再向 agent 确认一次：agent 的 status 读取未加锁，若查到的已收分片不完整/有重复，
            // 直接调 complete 会按 len(Received) 重组出错，所以宁可退回全量。
            Map<?, ?> afterStatus;
            try {
                afterStatus = agentHttp.getJson(statusUrl, agentToken, Map.class);
            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 404) {
                    log.info("[Upload] 续传会话在补传后失效，改为全量上传");
                    resumableSessions.remove(key, state);
                    return ResumeOutcome.NOT_RESUMABLE;
                }
                log.warn("[Upload] 补传后状态确认失败 HTTP {}，保留会话供下次重试", e.getStatusCode().value());
                return ResumeOutcome.FAILED;
            } catch (Exception e) {
                log.warn("[Upload] 补传后状态确认失败，保留会话供下次重试: {}", e.getMessage());
                return ResumeOutcome.FAILED;
            }
            Set<Integer> afterReceived = parseReceived(afterStatus, totalChunks);
            if (!matchesStatus(afterStatus, state)
                    || afterReceived == null
                    || afterReceived.size() != totalChunks) {
                log.warn("[Upload] agent 分片记录不完整或有重复，放弃该会话改为全量上传 uploadId={}", state.uploadId);
                resumableSessions.remove(key, state);
                return ResumeOutcome.NOT_RESUMABLE;
            }

            agentHttp.postEmpty(baseUrl + "/api/upload/" + state.uploadId + "/complete", agentToken);
            resumableSessions.remove(key, state);
            log.info("Successfully uploaded file {} to agent (resumed)", filename);
            return ResumeOutcome.DONE;
        } catch (Exception e) {
            log.warn("[Upload] 续传中断，保留会话供下次重试 uploadId={} error={}", state.uploadId, e.getMessage());
            return ResumeOutcome.FAILED;
        } finally {
            state.inUse = false;
        }
    }

    private boolean matchesStatus(Map<?, ?> status, UploadSessionState state) {
        if (status == null) {
            return false;
        }
        Object size = status.get("file_size");
        return state.filename.equals(status.get("filename"))
                && state.md5.equals(status.get("md5"))
                && size instanceof Number
                && ((Number) size).longValue() == state.fileSize;
    }

    /** 解析已收分片；出现重复、越界或非数字时返回 null（不能安全续传）。 */
    private Set<Integer> parseReceived(Map<?, ?> status, int totalChunks) {
        Object raw = status.get("received");
        if (!(raw instanceof List)) {
            return null;
        }
        Set<Integer> seqs = new HashSet<>();
        for (Object item : (List<?>) raw) {
            if (!(item instanceof Number)) {
                return null;
            }
            int seq = ((Number) item).intValue();
            if (seq < 0 || seq >= totalChunks || !seqs.add(seq)) {
                return null;
            }
        }
        return seqs;
    }

    /**
     * 上传缺失分片。收到的分片仍然顺序读文件跳到对应偏移，但不发送。
     * 失败直接抛出，不做同 seq 重试（避免 agent 端 Received 重复）。
     */
    private void uploadChunks(File file, String baseUrl, String agentToken, String uploadId,
                              int chunkSize, Set<Integer> received) throws IOException {
        long fileSize = file.length();
        int totalChunks = (int) Math.ceil((double) fileSize / chunkSize);
        Set<Integer> have = new HashSet<>(received);

        if (have.size() < totalChunks) {
            try (InputStream is = Files.newInputStream(file.toPath());
                 BufferedInputStream bis = new BufferedInputStream(is)) {
                for (int seq = 0; seq < totalChunks; seq++) {
                    byte[] chunk = bis.readNBytes(chunkSize);
                    if (chunk.length == 0) {
                        break;
                    }
                    if (have.contains(seq)) {
                        continue;
                    }
                    sendChunk(baseUrl, agentToken, uploadId, seq, chunk);
                    have.add(seq);
                    log.debug("[Upload] Uploaded chunk {}/{} to agent", seq + 1, totalChunks);
                }
            }
        }

        for (int seq = 0; seq < totalChunks; seq++) {
            if (!have.contains(seq)) {
                throw new IOException("分片缺失: " + seq);
            }
        }
    }

    private void sendChunk(String baseUrl, String agentToken, String uploadId, int seq, byte[] chunk) {
        MultiValueMap<String, Object> chunkRequest = new LinkedMultiValueMap<>();
        chunkRequest.add("chunk", new ByteArrayResource(chunk) {
            @Override
            public String getFilename() {
                return "chunk";
            }
        });
        chunkRequest.add("seq", String.valueOf(seq));

        HttpHeaders chunkHeaders = createHeaders(agentToken);
        chunkHeaders.setContentType(MediaType.MULTIPART_FORM_DATA);
        HttpEntity<MultiValueMap<String, Object>> chunkEntity = new HttpEntity<>(chunkRequest, chunkHeaders);
        String chunkUrl = baseUrl + "/api/upload/" + uploadId + "/chunk";
        log.debug("[Upload] POST {} seq={} bytes={}", chunkUrl, seq, chunk.length);
        ResponseEntity<String> chunkResponse = restTemplate.exchange(
                chunkUrl,
                HttpMethod.POST,
                chunkEntity,
                String.class
        );
        if (!chunkResponse.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("chunk " + seq + " 上传失败: " + chunkResponse.getStatusCode());
        }
    }

    private void purgeExpiredSessions() {
        long now = System.currentTimeMillis();
        resumableSessions.forEach((key, state) -> {
            if (now - state.createdAt > SESSION_TTL_MS) {
                resumableSessions.remove(key, state);
            }
        });
    }

    private HttpHeaders createHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + token);
        return headers;
    }

    private String calculateMD5(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] buffer = new byte[8192];
        int bytesRead;

        try (InputStream is = Files.newInputStream(file.toPath());
             BufferedInputStream bis = new BufferedInputStream(is)) {

            while ((bytesRead = bis.read(buffer)) != -1) {
                md.update(buffer, 0, bytesRead);
            }
        }

        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private enum ResumeOutcome {
        DONE, NOT_RESUMABLE, FAILED
    }

    private static class UploadSessionState {
        final String uploadId;
        final int chunkSize;
        final String filename;
        final long fileSize;
        final String md5;
        final long createdAt = System.currentTimeMillis();
        volatile boolean inUse;

        UploadSessionState(String uploadId, int chunkSize, String filename, long fileSize, String md5) {
            this.uploadId = uploadId;
            this.chunkSize = chunkSize;
            this.filename = filename;
            this.fileSize = fileSize;
            this.md5 = md5;
        }
    }

    static class UploadInitResponse {
        private String upload_id;
        private int chunk_size;

        @JsonProperty("upload_id")
        public String getUploadId() {
            return upload_id;
        }

        public void setUploadId(String uploadId) {
            this.upload_id = uploadId;
        }

        @JsonProperty("chunk_size")
        public int getChunkSize() {
            return chunk_size;
        }

        public void setChunkSize(int chunkSize) {
            this.chunk_size = chunkSize;
        }
    }
}
