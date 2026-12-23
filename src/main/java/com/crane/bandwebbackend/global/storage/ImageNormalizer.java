package com.crane.bandwebbackend.global.storage;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

// 저장할 사진을 다시 만든다. JPG·PNG는 축소해 다시 인코딩하고, 디코더가 없는 WebP는 표시에 필요한 청크만 남긴다.
// 어느 쪽이든 메타데이터(촬영 위치 등)는 결과에 남지 않는다
final class ImageNormalizer {

    // 긴 변이 이 값 이하가 되도록 픽셀을 건너뛰며 읽는다. 원본 크기 그대로 메모리에 올리지 않기 위해서다
    private static final int DECODE_SIDE = 2_048;
    private static final int OUTPUT_SIDE = 1_024;
    private static final int ORIENTATION_TAG = 0x0112;
    private static final Set<String> WEBP_CHUNKS = Set.of("VP8X", "ICCP", "ANIM", "ANMF", "ALPH", "VP8 ", "VP8L");
    private static final int WEBP_EXIF_XMP_FLAGS = 0x0C;
    private static final int ANMF_HEADER = 16;

    private ImageNormalizer() {}

    // format은 jpg·png. 읽을 수 없는 사진이면 IOException 또는 RuntimeException
    static byte[] reencode(byte[] bytes, String format) throws IOException {
        BufferedImage source = read(bytes);
        double scale = Math.min(1, (double) OUTPUT_SIDE / Math.max(source.getWidth(), source.getHeight()));
        int w = Math.max(1, (int) Math.round(source.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(source.getHeight() * scale));
        int orientation = "jpg".equals(format) ? jpegOrientation(bytes) : 1;
        boolean swapped = orientation >= 5;
        BufferedImage target = new BufferedImage(
                swapped ? h : w,
                swapped ? w : h,
                "png".equals(format) ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.transform(transformFor(orientation, w, h));
            g.drawImage(source, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(target, format, out)) {
            throw new IOException("no writer for " + format);
        }
        return out.toByteArray();
    }

    private static BufferedImage read(byte[] bytes) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IOException("no reader");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                int side = Math.max(reader.getWidth(0), reader.getHeight(0));
                int step = Math.max(1, (side + DECODE_SIDE - 1) / DECODE_SIDE);
                ImageReadParam param = reader.getDefaultReadParam();
                param.setSourceSubsampling(step, step, 0, 0);
                return reader.read(0, param);
            } finally {
                reader.dispose();
            }
        }
    }

    // EXIF 회전 방향(1~8). 없거나 깨졌으면 1(그대로)
    static int jpegOrientation(byte[] bytes) {
        try {
            ByteBuffer b = ByteBuffer.wrap(bytes);
            int pos = 2;
            while ((b.get(pos) & 0xFF) == 0xFF) {
                int marker = b.get(pos + 1) & 0xFF;
                if (marker == 0xDA) {
                    return 1;
                }
                int length = b.getShort(pos + 2) & 0xFFFF;
                if (marker == 0xE1 && b.getInt(pos + 4) == 0x45786966 && b.getShort(pos + 8) == 0) {
                    return tiffOrientation(b.slice(pos + 10, length - 8));
                }
                pos += 2 + length;
            }
        } catch (IndexOutOfBoundsException e) {
            // 깨진 EXIF는 방향 정보가 없는 것으로 본다
        }
        return 1;
    }

    private static int tiffOrientation(ByteBuffer tiff) {
        tiff.order(tiff.getShort(0) == 0x4949 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        int ifd = tiff.getInt(4);
        int entries = tiff.getShort(ifd) & 0xFFFF;
        for (int i = 0; i < entries; i++) {
            int entry = ifd + 2 + i * 12;
            if ((tiff.getShort(entry) & 0xFFFF) == ORIENTATION_TAG) {
                int value = tiff.getShort(entry + 8) & 0xFFFF;
                return value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    private static AffineTransform transformFor(int orientation, int w, int h) {
        return switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, w, h);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, h);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, h, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, h, w);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, w);
            default -> new AffineTransform();
        };
    }

    // ponytail: EXIF에만 방향이 있는 WebP는 회전되어 보일 수 있다. 문제가 되면 WebP 디코더를 도입한다
    static byte[] stripWebp(byte[] bytes) {
        ByteBuffer out = ByteBuffer.allocate(bytes.length + 1).order(ByteOrder.LITTLE_ENDIAN);
        out.put(bytes, 0, 12);
        copyChunks(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), 12, bytes.length, out);
        out.putInt(4, out.position() - 8);
        byte[] result = new byte[out.position()];
        out.flip().get(result);
        return result;
    }

    // 청크 길이가 범위를 벗어나면 IndexOutOfBoundsException
    private static void copyChunks(ByteBuffer in, int from, int to, ByteBuffer out) {
        int pos = from;
        while (pos < to) {
            byte[] name = new byte[4];
            in.get(pos, name);
            String type = new String(name, StandardCharsets.US_ASCII);
            int size = in.getInt(pos + 4);
            int data = pos + 8;
            if (size < 0 || size > to - data) {
                throw new IndexOutOfBoundsException("webp chunk " + size);
            }
            if (WEBP_CHUNKS.contains(type)) {
                int start = out.position();
                out.put(name).putInt(size);
                if ("ANMF".equals(type)) {
                    // 애니메이션 프레임 안에도 청크가 있다
                    out.put(in.slice(data, ANMF_HEADER));
                    copyChunks(in, data + ANMF_HEADER, data + size, out);
                    out.putInt(start + 4, out.position() - start - 8);
                } else {
                    out.put(in.slice(data, size));
                    if ("VP8X".equals(type)) {
                        out.put(start + 8, (byte) (in.get(data) & ~WEBP_EXIF_XMP_FLAGS));
                    }
                    if (size % 2 == 1) {
                        out.put((byte) 0);
                    }
                }
            }
            pos = data + size + size % 2;
        }
    }
}
