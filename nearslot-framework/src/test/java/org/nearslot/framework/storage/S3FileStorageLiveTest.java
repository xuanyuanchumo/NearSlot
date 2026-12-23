package org.nearslot.framework.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.framework.config.properties.StorageProperties;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * S3FileStorage live 测试（BL-MEDIA-03）：连接真实 MinIO 容器
 * （fw-minio，localhost:9000，nearslot/nearslot-dev-123）做 store/load/delete 往返。
 *
 * 若 MinIO 未运行则整体跳过（Assumptions.assumeTrue）——单元层不被容器强绑定，
 * 容器化验证走 docker compose（minio 服务）。
 */
class S3FileStorageLiveTest {

    private static final String ENDPOINT = "http://localhost:9000";
    private S3FileStorage storage;
    private static boolean minioUp;

    @BeforeEach
    void setUp() {
        minioUp = pingMinio();
        if (!minioUp) return;
        StorageProperties props = new StorageProperties();
        props.setOssEndpoint(ENDPOINT);
        props.setOssAccessKey("nearslot");
        props.setOssSecretKey("nearslot-dev-123");
        props.setOssBucket("nearslot-test");
        props.setVerifyMagicNumber(true);
        storage = new S3FileStorage(props);
    }

    private static boolean pingMinio() {
        try {
            var conn = new java.net.URL(ENDPOINT + "/minio/health/live").openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            try (var in = conn.getInputStream()) {
                return in.read() != -1 || true;
            }
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    @DisplayName("store/load/delete 往返（真实 MinIO）")
    void roundTrip() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(minioUp, "MinIO 容器未运行，跳过 live 测试");
        String key = storage.store("test.png", "image/png",
            new ByteArrayInputStream(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 0, 1, 2, 3}));
        assertNotNull(key);
        assertTrue(key.matches("\\d{4}/\\d{2}/\\d{2}/\\d+\\.png"), "key 形如日期目录/雪花.png：" + key);
        try (InputStream in = storage.load(key)) {
            assertNotNull(in, "load 返回流");
            byte[] back = in.readAllBytes();
            assertEquals(11, back.length);
        }
        storage.delete(key);
        assertNull(storage.load(key), "删除后 load 返回 null");
    }

    @Test
    @DisplayName("扩展名白名单拒绝 .jsp")
    void rejectsBadExtension() {
        org.junit.jupiter.api.Assumptions.assumeTrue(minioUp, "MinIO 容器未运行，跳过 live 测试");
        assertThrows(org.nearslot.common.exception.BaseException.class,
            () -> storage.store("shell.jsp", "application/octet-stream",
                new ByteArrayInputStream(new byte[]{1, 2, 3})));
    }

    @Test
    @DisplayName("魔数不符拒绝（改扩展名上传脚本）")
    void rejectsMagicMismatch() {
        org.junit.jupiter.api.Assumptions.assumeTrue(minioUp, "MinIO 容器未运行，跳过 live 测试");
        assertThrows(org.nearslot.common.exception.BaseException.class,
            () -> storage.store("fake.png", "image/png",
                new ByteArrayInputStream("<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8))));
    }
}
