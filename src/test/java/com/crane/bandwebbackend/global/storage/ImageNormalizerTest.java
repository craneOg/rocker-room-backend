package com.crane.bandwebbackend.global.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

public class ImageNormalizerTest {

    public static final String EXIF_MARK = "EXIF-TEST-MARK";

    // SOI 바로 뒤에 회전 방향 태그와 식별 문자열이 든 APP1(Exif) 구간을 넣는다
    public static byte[] withExif(byte[] jpg, int orientation, ByteOrder order) {
        ByteBuffer tiff = ByteBuffer.allocate(26 + EXIF_MARK.length()).order(order);
        tiff.putShort((short) (order == ByteOrder.LITTLE_ENDIAN ? 0x4949 : 0x4D4D));
        tiff.putShort((short) 42).putInt(8).putShort((short) 1);
        tiff.putShort((short) 0x0112).putShort((short) 3).putInt(1);
        tiff.putShort((short) orientation).putShort((short) 0).putInt(0);
        tiff.put(EXIF_MARK.getBytes(StandardCharsets.US_ASCII));
        ByteBuffer out = ByteBuffer.allocate(jpg.length + 10 + tiff.capacity());
        out.put(jpg, 0, 2);
        out.put((byte) 0xFF).put((byte) 0xE1).putShort((short) (8 + tiff.capacity()));
        out.put("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        out.put(tiff.array());
        out.put(jpg, 2, jpg.length - 2);
        return out.array();
    }

    private static byte[] encode(BufferedImage image, String format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, format, out);
        return out.toByteArray();
    }

    private static final Color[] QUADRANTS = {Color.RED, Color.GREEN, Color.BLUE, Color.WHITE};

    // 좌상·우상·좌하·우하를 다른 색으로 칠한 2:1 사진
    private static byte[] quadrantJpg(int w, int h) throws IOException {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        for (int i = 0; i < 4; i++) {
            g.setColor(QUADRANTS[i]);
            g.fillRect((i % 2) * w / 2, (i / 2) * h / 2, w / 2, h / 2);
        }
        g.dispose();
        return encode(image, "jpg");
    }

    private static BufferedImage decode(byte[] bytes) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(bytes));
    }

    // 네 구역 가운데 색을 R·G·B·W 문자로 읽는다
    private static String corners(BufferedImage image) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            Color c = new Color(
                    image.getRGB((1 + 2 * (i % 2)) * image.getWidth() / 4, (1 + 2 * (i / 2)) * image.getHeight() / 4));
            boolean r = c.getRed() > 128;
            boolean g = c.getGreen() > 128;
            boolean b = c.getBlue() > 128;
            result.append(r && g && b ? 'W' : r ? 'R' : g ? 'G' : 'B');
        }
        return result.toString();
    }

    @Test
    @DisplayName("긴 변이 1024를 넘으면 비율을 유지해 줄이고, 이하면 크기를 유지한다")
    void resize() throws Exception {
        BufferedImage large = decode(ImageNormalizer.reencode(quadrantJpg(4_032, 3_024), "jpg"));
        assertThat(large.getWidth()).isEqualTo(1_024);
        assertThat(large.getHeight()).isEqualTo(768);

        BufferedImage small = decode(ImageNormalizer.reencode(quadrantJpg(640, 320), "jpg"));
        assertThat(small.getWidth()).isEqualTo(640);
        assertThat(small.getHeight()).isEqualTo(320);
    }

    @ParameterizedTest(name = "방향 {0}")
    @CsvSource({"1,RGBW", "2,GRWB", "3,WBGR", "4,BWRG", "5,RBGW", "6,BRWG", "7,WGBR", "8,GWRB"})
    @DisplayName("EXIF 회전 방향을 적용하고 EXIF는 남기지 않는다")
    void orientation(int orientation, String expected) throws Exception {
        for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            byte[] result = ImageNormalizer.reencode(withExif(quadrantJpg(64, 32), orientation, order), "jpg");

            BufferedImage image = decode(result);
            assertThat(image.getWidth()).isEqualTo(orientation >= 5 ? 32 : 64);
            assertThat(corners(image)).isEqualTo(expected);
            assertThat(new String(result, StandardCharsets.ISO_8859_1))
                    .doesNotContain("Exif")
                    .doesNotContain(EXIF_MARK);
        }
    }

    @Test
    @DisplayName("깨진 EXIF는 방향 1로 처리한다")
    void brokenExif() throws Exception {
        byte[] jpg = withExif(quadrantJpg(64, 32), 6, ByteOrder.BIG_ENDIAN);
        jpg[16] = 0x7F; // TIFF의 첫 IFD 위치를 범위 밖으로 바꾼다
        assertThat(corners(decode(ImageNormalizer.reencode(jpg, "jpg")))).isEqualTo("RGBW");
    }

    @Test
    @DisplayName("PNG의 투명도를 유지한다")
    void pngAlpha() throws Exception {
        BufferedImage source = new BufferedImage(2_000, 1_000, BufferedImage.TYPE_INT_ARGB);
        BufferedImage result = decode(ImageNormalizer.reencode(encode(source, "png"), "png"));
        assertThat(result.getColorModel().hasAlpha()).isTrue();
        assertThat(result.getRGB(10, 10) >>> 24).isZero();
    }

    private static byte[] chunk(String type, byte... data) {
        ByteBuffer b = ByteBuffer.allocate(8 + data.length + data.length % 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put(type.getBytes(StandardCharsets.US_ASCII)).putInt(data.length).put(data);
        return b.array();
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static byte[] riff(byte[]... chunks) {
        byte[] body = join(chunks);
        ByteBuffer b = ByteBuffer.allocate(12 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(body.length + 4);
        b.put("WEBP".getBytes(StandardCharsets.US_ASCII)).put(body);
        return b.array();
    }

    private static byte[] vp8x(int flags) {
        return chunk(
                "VP8X",
                (byte) flags,
                (byte) 0,
                (byte) 0,
                (byte) 0,
                (byte) 1,
                (byte) 0,
                (byte) 0,
                (byte) 1,
                (byte) 0,
                (byte) 0);
    }

    @Test
    @DisplayName("WebP의 EXIF·XMP·알 수 없는 청크를 없애고 VP8X 플래그와 RIFF 길이를 맞춘다")
    void stripWebp() {
        byte[] icc = chunk("ICCP", (byte) 1, (byte) 2, (byte) 3);
        byte[] pixels = chunk("VP8L", (byte) 0x2F, (byte) 0, (byte) 0);
        byte[] input = riff(
                vp8x(0x2C),
                icc,
                pixels,
                chunk("EXIF", (byte) 1, (byte) 2, (byte) 3),
                chunk("XMP ", (byte) 4),
                chunk("JUNK", (byte) 5, (byte) 6));

        assertThat(ImageNormalizer.stripWebp(input)).isEqualTo(riff(vp8x(0x20), icc, pixels));
    }

    @Test
    @DisplayName("WebP 애니메이션 프레임 안의 메타데이터도 없앤다")
    void stripAnimationFrame() {
        byte[] frameHeader = new byte[16];
        byte[] pixels = chunk("VP8 ", (byte) 1, (byte) 2);
        byte[] input = riff(chunk("ANMF", join(frameHeader, pixels, chunk("EXIF", (byte) 9))));

        assertThat(ImageNormalizer.stripWebp(input)).isEqualTo(riff(chunk("ANMF", join(frameHeader, pixels))));
    }

    @Test
    @DisplayName("메타데이터가 없는 WebP는 그대로 두고, 청크 길이가 잘못되면 거절한다")
    void cleanAndBrokenWebp() {
        byte[] clean = riff(vp8x(0x10), chunk("ALPH", (byte) 1), chunk("VP8 ", (byte) 2, (byte) 3));
        assertThat(ImageNormalizer.stripWebp(clean)).isEqualTo(clean);

        byte[] broken = riff(chunk("VP8L", (byte) 0x2F, (byte) 0));
        broken[16] = 0x7F;
        assertThatThrownBy(() -> ImageNormalizer.stripWebp(broken)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("가장 큰 크기의 PNG도 원본 크기 그대로 메모리에 올리지 않고 처리한다")
    void boundedAllocation() throws Exception {
        byte[] png = encode(new BufferedImage(4_096, 4_096, BufferedImage.TYPE_INT_ARGB), "png");
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

        long before = threads.getCurrentThreadAllocatedBytes();
        UploadedImage.validate(png, "image/png");
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertThat(allocated).isLessThan(80L * 1024 * 1024);
    }
}
