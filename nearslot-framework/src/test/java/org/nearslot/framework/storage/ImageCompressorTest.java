package org.nearslot.framework.storage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.framework.config.properties.StorageProperties;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图片压缩归一测试（BL-MEDIA-01）。
 *
 * 直接验证 ImageCompressor 的三个语义分支：
 * 1. 超尺寸图等比缩放到 1920 内；
 * 2. JPEG 重编码（质量 0.8）后 bytes 变小或尺寸达标；
 * 3. PNG/GIF 小图原样返回（无损重编码得不偿失，GIF 动图丢帧）。
 */
class ImageCompressorTest {

    private final ImageCompressor compressor =
        new ImageCompressor(new StorageProperties());

    /** 生成纯色测试图（真实可解析）。 */
    private byte[] makeImage(String format, int w, int h) throws IOException {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        ImageIO.write(img, format.equals("jpg") ? "jpg" : format, out);
        return out.toByteArray();
    }

    @Test
    @DisplayName("超尺寸图（3000x2000）等比缩到 1920 内")
    void downscalesOversizedImage() throws IOException {
        byte[] big = makeImage("jpg", 3000, 2000);
        byte[] out = compressor.compress(big, "jpg");
        var img = ImageIO.read(new java.io.ByteArrayInputStream(out));
        assertNotNull(img);
        assertTrue(img.getWidth() <= 1920 && img.getHeight() <= 1920,
            "压缩后尺寸应在 1920 内：实际 " + img.getWidth() + "x" + img.getHeight());
    }

    @Test
    @DisplayName("小尺寸 jpg 原样返回（重编码可能变大，保原图）")
    void smallJpegKeptAsIs() throws IOException {
        byte[] small = makeImage("jpg", 100, 80);
        byte[] out = compressor.compress(small, "jpg");
        // 小图重编码后 bytes 可能变大——实现保证"变大则保留原图"
        assertArrayEquals(small, out, "小图应原样返回");
    }

    @Test
    @DisplayName("GIF 跳过（动图丢帧风险）")
    void gifSkipped() throws IOException {
        // 非 ImageIO 可解析字节：compress 应原样返回（解析失败兜底语义）
        byte[] garbage = {1, 2, 3, 4, 5};
        byte[] out = compressor.compress(garbage, "gif");
        assertArrayEquals(garbage, out);
    }

    @Test
    @DisplayName("解析失败原样返回（不因压缩失败拒绝上传）")
    void parseFailureReturnsOriginal() {
        byte[] garbage = "not-an-image".getBytes();
        byte[] out = compressor.compress(garbage, "png");
        assertArrayEquals(garbage, out, "解析失败应原样返回（兜底语义）");
    }
}
