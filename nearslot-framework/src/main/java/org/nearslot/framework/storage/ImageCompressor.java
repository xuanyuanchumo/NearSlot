package org.nearslot.framework.storage;

import lombok.extern.slf4j.Slf4j;
import net.coobird.thumbnailator.Thumbnails;
import org.nearslot.framework.config.properties.StorageProperties;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 图片压缩归一（BL-MEDIA-01 / FR-11）。
 *
 * 策略（MEDIA-01 验收）：
 * - 尺寸归一：宽或高超过上限（默认 1920）等比缩到上限内（只缩不放）；
 * - 质量压缩：JPEG 有损重编码（默认质量 0.8）；PNG/WebP 保无损只做尺寸归一
 *   （PNG 重编码反而变大，GIF 动图会丢帧——跳过）；
 * - 非 图片 / 解析失败：原样返回（不能因为压缩失败而拒绝用户上传）。
 */
@Slf4j
@Component
public class ImageCompressor {

    /** 尺寸上限（最长边），超过则等比缩放。 */
    private static final int MAX_DIMENSION = 1920;
    /** JPEG 重编码质量（0-1）。 */
    private static final double JPEG_QUALITY = 0.8;

    private final StorageProperties props;

    public ImageCompressor(StorageProperties props) {
        this.props = props;
    }

    /**
     * 压缩归一。
     *
     * @param data 原始字节（含魔数头，已在安全校验后）
     * @param ext  小写扩展名
     * @return 压缩后的字节；无需压缩/不支持时原样返回
     */
    public byte[] compress(byte[] data, String ext) {
        // 尺寸不超上限且非 jpg：无需处理（png/webp 重编码得不偿失）
        boolean needsSizeNormalization = exceedsMaxDimension(data);
        boolean isJpeg = "jpg".equals(ext) || "jpeg".equals(ext);
        if (!needsSizeNormalization && !isJpeg) {
            return data;
        }
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(data));
            if (source == null) return data; // 非 ImageIO 可解析（理论不可达：魔数已校验）

            var out = new ByteArrayOutputStream();
            Thumbnails.of(source)
                .size(Math.min(source.getWidth(), MAX_DIMENSION),
                      Math.min(source.getHeight(), MAX_DIMENSION))
                .outputQuality(isJpeg ? JPEG_QUALITY : 1.0)
                .outputFormat(isJpeg ? "jpg" : ext)
                .toOutputStream(out);
            byte[] compressed = out.toByteArray();
            if (compressed.length < data.length) {
                log.info("图片压缩归一 ext={} {} -> {} bytes", ext, data.length, compressed.length);
                return compressed;
            }
            // 压缩后反而变大（小图重编码）：保留原图
            return data;
        } catch (Exception e) {
            log.warn("图片压缩失败，保留原图 ext={} err={}", ext, e.getMessage());
            return data;
        }
    }

    /** 宽或高是否超过 MAX_DIMENSION（流式探测：读图判定）。 */
    private boolean exceedsMaxDimension(byte[] data) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
            return img != null && (img.getWidth() > MAX_DIMENSION || img.getHeight() > MAX_DIMENSION);
        } catch (Exception e) {
            return false;
        }
    }
}
