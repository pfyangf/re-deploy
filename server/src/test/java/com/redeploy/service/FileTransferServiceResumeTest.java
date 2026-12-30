package com.redeploy.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 不改 agent 的断点续传：用假 agent 覆盖续传补缺、重复分片退回全量、complete 响应丢失。 */
class FileTransferServiceResumeTest {

    private static final String FILENAME = "app.bin";
    private static final byte[] CONTENT = new byte[12]; // chunk_size=5 → 3 个分片（0、1、2）

    @TempDir
    Path tmp;

    private FakeAgent agent;
    private FileTransferService service;
    private File file;
    private String md5;

    @BeforeEach
    void setUp() throws Exception {
        file = tmp.resolve(FILENAME).toFile();
        Files.write(file.toPath(), CONTENT);
        md5 = md5(file);
        agent = new FakeAgent(md5);
        service = new FileTransferService();
        ReflectionTestUtils.setField(service, "agentHttp", new AgentHttp());
    }

    @AfterEach
    void tearDown() {
        agent.close();
    }

    @Test
    void resumeOnlyUploadsMissingChunks() {
        agent.failOnSeq = 1;
        assertFalse(service.uploadFileToAgent("127.0.0.1", agent.port(), "token", file, FILENAME, false));
        assertEquals(1, agent.initCount.get());
        assertEquals(List.of(0), agent.received);

        agent.failOnSeq = -1;
        assertTrue(service.uploadFileToAgent("127.0.0.1", agent.port(), "token", file, FILENAME, true));
        assertEquals(1, agent.initCount.get(), "续传必须复用原 uploadId，不能重新 init");
        assertEquals(1, agent.completeCount.get());
        assertEquals(List.of(0, 1, 2), agent.received, "已收分片不能重复上报");
        assertEquals(List.of("u1:0", "u1:1", "u1:2"), agent.chunkRequests);
    }

    @Test
    void duplicateReceivedFallsBackToFreshUpload() {
        agent.failOnSeq = 1;
        assertFalse(service.uploadFileToAgent("127.0.0.1", agent.port(), "token", file, FILENAME, false));
        agent.received.add(0); // 故意造重复，模拟旧行为遗留的会话
        agent.failOnSeq = -1;

        assertTrue(service.uploadFileToAgent("127.0.0.1", agent.port(), "token", file, FILENAME, true));
        assertEquals(2, agent.initCount.get(), "重复分片无法安全续传，应退回全量");
        assertEquals(List.of(0, 1, 2), agent.received);
        long oldUploadChunks = agent.chunkRequests.stream().filter(r -> r.startsWith("u1:")).count();
        assertEquals(1, oldUploadChunks, "检测到重复后不应再往旧会话补分片");
    }

    @Test
    void lostCompleteResponseIsTreatedAsDone() {
        agent.failCompleteOnce = true;
        assertFalse(service.uploadFileToAgent("127.0.0.1", agent.port(), "token", file, FILENAME, false));
        assertTrue(agent.completed);

        assertTrue(service.uploadFileToAgent("127.0.0.1", agent.port(), "token", file, FILENAME, true));
        assertEquals(1, agent.initCount.get());
        assertEquals(1, agent.completeCount.get(), "complete 响应丢失时不应再次调用 complete");
        assertEquals(List.of("u1:0", "u1:1", "u1:2"), agent.chunkRequests);
    }

    private static String md5(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] digest = md.digest(Files.readAllBytes(file.toPath()));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** 内存里的假 agent：记录收到的分片，可让指定分片/complete 失败一次。 */
    private static class FakeAgent implements AutoCloseable {

        private final HttpServer server;
        private final AtomicInteger initCount = new AtomicInteger();
        private final AtomicInteger completeCount = new AtomicInteger();
        private final List<Integer> received = Collections.synchronizedList(new ArrayList<>());
        private final List<String> chunkRequests = Collections.synchronizedList(new ArrayList<>());
        private final String md5;
        private volatile String uploadId;
        private volatile int failOnSeq = -1;
        private volatile boolean failCompleteOnce;
        private volatile boolean completed;

        FakeAgent(String md5) throws IOException {
            this.md5 = md5;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/api/upload/", this::handle);
            this.server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/api/upload/init")) {
                    String newId = "u" + initCount.incrementAndGet();
                    uploadId = newId;
                    received.clear();
                    completed = false;
                    respond(exchange, 200, "{\"upload_id\":\"" + newId + "\",\"chunk_size\":5}");
                    return;
                }
                // /api/upload/{id}/{action}
                String[] parts = path.substring("/api/upload/".length()).split("/");
                String id = parts[0];
                String action = parts[1];
                if (action.equals("chunk")) {
                    int seq = extractSeq(exchange.getRequestBody().readAllBytes());
                    if (seq == failOnSeq) {
                        respond(exchange, 500, "{\"error\":\"chunk failed\"}");
                        return;
                    }
                    received.add(seq);
                    chunkRequests.add(id + ":" + seq);
                    respond(exchange, 200, "{\"received_seq\":\"" + seq + "\"}");
                } else if (action.equals("status")) {
                    StringBuilder seqs = new StringBuilder();
                    synchronized (received) {
                        for (int i = 0; i < received.size(); i++) {
                            if (i > 0) seqs.append(",");
                            seqs.append(received.get(i));
                        }
                    }
                    respond(exchange, 200, "{\"id\":\"" + id + "\",\"filename\":\"" + FILENAME
                            + "\",\"file_size\":" + CONTENT.length + ",\"md5\":\"" + md5
                            + "\",\"received\":[" + seqs + "],\"complete\":" + completed + "}");
                } else if (action.equals("complete")) {
                    completeCount.incrementAndGet();
                    completed = true;
                    if (failCompleteOnce) {
                        failCompleteOnce = false;
                        respond(exchange, 500, "{\"error\":\"complete response lost\"}");
                        return;
                    }
                    respond(exchange, 200, "{\"status\":\"complete\"}");
                } else {
                    respond(exchange, 404, "{\"error\":\"not found\"}");
                }
            } catch (Exception e) {
                respond(exchange, 500, "{\"error\":\"" + e.getMessage() + "\"}");
            }
        }

        private static int extractSeq(byte[] body) {
            String text = new String(body, StandardCharsets.ISO_8859_1);
            int name = text.indexOf("name=\"seq\"");
            int start = text.indexOf("\r\n\r\n", name) + 4;
            int end = text.indexOf("\r\n", start);
            return Integer.parseInt(text.substring(start, end).trim());
        }

        private static void respond(HttpExchange exchange, int status, String json) throws IOException {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
