package org.nearslot.framework.storage;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.config.properties.StorageProperties;
import org.nearslot.framework.id.IdGenerator;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * S3 兼容对象存储实现（BL-MEDIA-03 / FR-11）——MinIO / 云厂商 S3 均可用。
 *
 * 设计（与 LocalFileStorage 同一安全四闸，逐条对应）：
 * 1. key 由服务端生成（日期目录 + 雪花 + 规范化扩展名），**绝不拼接用户文件名**；
 *    S3 key 无文件系统路径语义，穿越天然免疫，但仍校验不含 ".."；
 * 2. 扩展名白名单（与 local 同一配置 allowedExtensions）；
 * 3. 魔数校验（verifyMagicNumber 开启时）；
 * 4. 大小上限：MinIO putObject 以已知 size 写入，超限在流读取阶段拒绝。
 *
 * 切换：nearslot.storage.type=oss 即生效（StorageProperties oss* 配置注入）。
 * 生产密钥走 .env（ADR-013）。
 */
@Slf4j
@Component
// BL-MEDIA-03：type=oss 时注册本实现；与 LocalFileStorage 互斥注册
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
    name = "nearslot.storage.type", havingValue = "oss")
public class S3FileStorage implements FileStorage {

    private static final DateTimeFormatter DATE_DIR = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G'};
    private static final byte[] GIF = {'G', 'I', 'F', '8'};
    private static final byte[] RIFF = {'R', 'I', 'F', 'F'};

    private final StorageProperties props;
    private final MinioClient client;
    /** 图片压缩归一（BL-MEDIA-01）。 */
    private final ImageCompressor imageCompressor;

    public S3FileStorage(StorageProperties props) {
        this.props = props;
        this.imageCompressor = new ImageCompressor(props);
        this.client = MinioClient.builder()
            .endpoint(props.getOssEndpoint())
            .credentials(props.getOssAccessKey(), props.getOssSecretKey())
            .build();
    }

    @Override
    public String type() {
        return "oss";
    }

    @Override
    public String store(String originalFilename, String contentType, InputStream in) {
        String ext = extensionOf(originalFilename);
        Set<String> allowed = allowedExtensions();
        if (!allowed.contains(ext)) {
            throw new BaseException(BaseCode.BAD_REQUEST,
                "不支持的文件类型 ." + ext + "（允许：" + String.join(",", allowed) + "）");
        }
        byte[] head;
        try {
            head = in.readNBytes(8);
        } catch (java.io.IOException e) {
            log.error("读取上传流前 8 字节失败 filename={} contentType={}",
                originalFilename, contentType, e);
            throw new BaseException(BaseCode.BAD_REQUEST, "读取上传内容失败");
        }
        if (props.isVerifyMagicNumber() && !looksLikeImage(head, ext)) {
            throw new BaseException(BaseCode.BAD_REQUEST, "文件内容与扩展名不符，已拒绝");
        }
        String key = LocalDate.now().format(DATE_DIR) + "/" + IdGenerator.nextId() + "." + ext;
        if (key.contains("..")) {
            throw new BaseException(BaseCode.BAD_REQUEST, "非法存储路径");
        }
        // BL-MEDIA-01：压缩归一（超尺寸缩放/JPEG 质量）——head + 剩余流合成完整数据
        byte[] rest;
        try {
            rest = in.readAllBytes();
        } catch (java.io.IOException e) {
            log.error("读取上传流剩余部分失败 filename={}", originalFilename, e);
            throw new BaseException(BaseCode.BAD_REQUEST, "读取上传内容失败");
        }
        byte[] all = new byte[head.length + rest.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(rest, 0, all, head.length, rest.length);
        byte[] processed = imageCompressor.compress(all, ext);
        InputStream body = new ByteArrayInputStream(processed);
        try {
            ensureBucket();
            client.putObject(PutObjectArgs.builder()
                .bucket(props.getOssBucket())
                .object(key)
                .stream(body, -1, props.getMaxFileSizeBytes())
                .contentType(contentType == null ? "application/octet-stream" : contentType)
                .build());
            log.info("对象已上传 bucket={} key={} type={}", props.getOssBucket(), key, type());
            return key;
        } catch (Exception e) {
            log.error("对象上传失败 bucket={} key={}", props.getOssBucket(), key, e);
            throw new BaseException(BaseCode.INTERNAL_ERROR, "文件保存失败");
        }
    }

    @Override
    public InputStream load(String key) {
        if (key == null || key.isBlank() || key.contains("..")) return null;
        try {
            return client.getObject(GetObjectArgs.builder()
                .bucket(props.getOssBucket())
                .object(key)
                .build());
        } catch (Exception e) {
            log.warn("对象读取失败 bucket={} key={} err={}", props.getOssBucket(), key, e.getMessage());
            return null;
        }
    }

    @Override
    public void delete(String key) {
        if (key == null || key.isBlank() || key.contains("..")) return;
        try {
            client.removeObject(RemoveObjectArgs.builder()
                .bucket(props.getOssBucket())
                .object(key)
                .build());
        } catch (Exception e) {
            log.warn("对象删除失败 bucket={} key={} err={}", props.getOssBucket(), key, e.getMessage());
        }
    }

    /** bucket 不存在则创建（幂等；MinIO 与 S3 均支持）。 */
    private void ensureBucket() throws Exception {
        boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(props.getOssBucket()).build());
        if (!exists) {
            client.makeBucket(MakeBucketArgs.builder().bucket(props.getOssBucket()).build());
            log.info("bucket 已创建 bucket={}", props.getOssBucket());
        }
    }

    private String extensionOf(String filename) {
        if (filename == null || !filename.contains(".")) return "";
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private Set<String> allowedExtensions() {
        return Arrays.stream(props.getAllowedExtensions().split(","))
            .map(String::trim).map(String::toLowerCase).collect(Collectors.toSet());
    }

    private boolean looksLikeImage(byte[] head, String ext) {
        if (head == null || head.length < 4) return false;
        return switch (ext) {
            case "jpg", "jpeg" -> startsWith(head, JPEG);
            case "png" -> startsWith(head, PNG);
            case "gif" -> startsWith(head, GIF);
            case "webp" -> startsWith(head, RIFF);
            default -> true; // 未登记扩展名不校验（与 LocalFileStorage 行为一致）
        };
    }

    private boolean startsWith(byte[] data, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }
}
