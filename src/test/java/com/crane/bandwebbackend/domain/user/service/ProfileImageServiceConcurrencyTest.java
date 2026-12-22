package com.crane.bandwebbackend.domain.user.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.crane.bandwebbackend.global.error.BusinessException;
import com.crane.bandwebbackend.global.error.RateLimitedException;
import com.crane.bandwebbackend.global.storage.InMemoryImageStorage;
import com.crane.bandwebbackend.global.storage.StorageProperties;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

class ProfileImageServiceConcurrencyTest {

    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final CountDownLatch entered = new CountDownLatch(2);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        executor.shutdownNow();
    }

    private static ProfileImageService service(InMemoryImageStorage storage) {
        StorageProperties properties = new StorageProperties(
                "http://localhost", "bucket", "id", "value", InMemoryImageStorage.PUBLIC_BASE, Duration.ofHours(1));
        return new ProfileImageService(
                storage,
                properties,
                Clock.systemUTC(),
                new ImageUploadRateLimiter(Clock.systemUTC(), 20, Duration.ofMinutes(10)));
    }

    private static byte[] png() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private static MultipartFile file() throws IOException {
        return new MockMultipartFile("file", "p", "image/png", png());
    }

    private void awaitRelease() {
        entered.countDown();
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("2건이 처리 중이면 세 번째는 5초쯤 기다린 뒤 거절하고, 끝나면 다시 받는다")
    void thirdRequestRejected() throws Exception {
        ProfileImageService service = service(new InMemoryImageStorage());
        MultipartFile blocking = new MockMultipartFile("file", "p", "image/png", png()) {
            @Override
            public byte[] getBytes() throws IOException {
                awaitRelease();
                return super.getBytes();
            }
        };
        List<Future<?>> running = List.of(
                executor.submit(() -> service.upload(1, blocking, null)),
                executor.submit(() -> service.upload(2, blocking, null)));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        long start = System.nanoTime();
        assertThatThrownBy(() -> service.upload(3, file(), null))
                .isInstanceOfSatisfying(
                        RateLimitedException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(5));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(4_500));

        release.countDown();
        for (Future<?> upload : running) {
            upload.get(5, TimeUnit.SECONDS);
        }
        assertThat(service.upload(3, file(), null).getImageKey()).endsWith(".png");
    }

    @Test
    @DisplayName("저장소 전송이 느려도 다른 사진 처리를 막지 않는다")
    void slowStorageDoesNotHoldPermit() throws Exception {
        ProfileImageService service = service(new InMemoryImageStorage() {
            @Override
            public void put(String key, byte[] bytes, String contentType) {
                if (key.startsWith("tmp/users/1/") || key.startsWith("tmp/users/2/")) {
                    awaitRelease();
                }
                super.put(key, bytes, contentType);
            }
        });
        MultipartFile file = file();
        executor.submit(() -> service.upload(1, file, null));
        executor.submit(() -> service.upload(2, file, null));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(service.upload(3, file, null).getImageKey()).endsWith(".png");
    }

    @Test
    @DisplayName("읽기나 검사에 실패한 요청도 허가를 반환한다")
    void failureReleasesPermit() throws Exception {
        ProfileImageService service = service(new InMemoryImageStorage());
        MultipartFile unreadable = new MockMultipartFile("file", "p", "image/png", png()) {
            @Override
            public byte[] getBytes() throws IOException {
                throw new IOException("read failed");
            }
        };
        MultipartFile invalid = new MockMultipartFile("file", "p", "image/png", new byte[] {1});
        for (MultipartFile bad : List.of(unreadable, invalid, unreadable)) {
            assertThatThrownBy(() -> service.upload(1, bad, null)).isInstanceOf(BusinessException.class);
        }
        assertThat(service.upload(1, file(), null).getImageKey()).endsWith(".png");
    }
}
