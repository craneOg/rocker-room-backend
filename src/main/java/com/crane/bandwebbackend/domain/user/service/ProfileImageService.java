package com.crane.bandwebbackend.domain.user.service;

import com.crane.bandwebbackend.domain.user.dto.ImageUploadResponse;
import com.crane.bandwebbackend.global.error.BusinessException;
import com.crane.bandwebbackend.global.error.ErrorCode;
import com.crane.bandwebbackend.global.error.ErrorDetail;
import com.crane.bandwebbackend.global.error.RateLimitedException;
import com.crane.bandwebbackend.global.storage.ImagePurpose;
import com.crane.bandwebbackend.global.storage.ImageStorage;
import com.crane.bandwebbackend.global.storage.StorageProperties;
import com.crane.bandwebbackend.global.storage.UploadedImage;
import com.crane.bandwebbackend.global.time.KstTime;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

// API 129·8: 프로필 사진. 사진은 URL이 아니라 업로드 키로만 연결한다(U-12).
// 업로드는 임시 위치(tmp/users/{userId}/)에 두고, 프로필에 연결할 때 영구 위치(users/{userId}/)로 옮긴다
@Slf4j
@Service
@RequiredArgsConstructor
public class ProfileImageService {

    private static final String PERMANENT_PREFIX = "users/";
    private static final String CLUB_PERMANENT_PREFIX = "clubs/";
    private static final Pattern PERMANENT_KEY = Pattern.compile(
            "(users/[0-9]+/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:jpg|png|webp))$");
    private static final String TMP_KEY_FORMAT =
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(jpg|png|webp)";
    private static final Pattern CLUB_KEY = Pattern.compile("(?:^|/)(clubs/[0-9]+/" + TMP_KEY_FORMAT + ")$");

    private static final int CONCURRENT_UPLOADS = 2;
    private static final long PERMIT_WAIT_SECONDS = 5;

    private final ImageStorage storage;
    private final StorageProperties properties;
    private final Clock clock;
    private final ImageUploadRateLimiter rateLimiter;
    // ponytail: 서버 한 대 전제의 동시 처리 제한. 여러 대가 되면 서버마다 따로 적용된다
    private final Semaphore processing = new Semaphore(CONCURRENT_UPLOADS, true);

    // purpose가 없으면 USER_PROFILE. 파일이 없거나 검사에 실패하면 400, 요청이 많으면 429
    public ImageUploadResponse upload(long userId, MultipartFile file, String purposeValue) {
        ImagePurpose purpose = parsePurpose(purposeValue);
        if (file == null) {
            throw invalid("file", "INVALID_VALUE");
        }
        long retryAfterSeconds = rateLimiter.tryAcquire(String.valueOf(userId));
        if (retryAfterSeconds > 0) {
            throw new RateLimitedException(retryAfterSeconds);
        }
        // 저장소 전송은 허가를 반환한 뒤에 한다. 전송이 느려도 다른 사진 처리를 막지 않는다
        UploadedImage image = process(file);
        String key = purpose.tmpPrefixFor(userId) + UUID.randomUUID() + "." + image.getExtension();
        storage.put(key, image.getBytes(), image.getContentType());
        return ImageUploadResponse.builder()
                .imageKey(key)
                .previewUrl(storage.publicUrl(key))
                .purpose(purpose.name())
                .expiresAt(KstTime.toKst(Instant.now(clock)
                        .plus(properties.tmpTtl())
                        .atOffset(ZoneOffset.UTC)
                        .toLocalDateTime()))
                .build();
    }

    // 사진을 읽고 처리하는 동안만 허가를 잡는다
    private UploadedImage process(MultipartFile file) {
        acquirePermit();
        try {
            return UploadedImage.validate(file.getBytes(), file.getContentType());
        } catch (IOException e) {
            throw invalid("file", "INVALID_IMAGE");
        } finally {
            processing.release();
        }
    }

    private void acquirePermit() {
        try {
            if (processing.tryAcquire(PERMIT_WAIT_SECONDS, TimeUnit.SECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new RateLimitedException(PERMIT_WAIT_SECONDS);
    }

    // 본인이 올린 USER_PROFILE 임시 키만 연결할 수 있다. 형식이 다르거나 없거나 만료됐으면 모두 같은 404(IMAGE_KEY_NOT_FOUND).
    // 영구 위치로 복사하고 임시 객체를 지운 뒤 영구 공개 주소를 돌려준다
    // ponytail: DB 커밋 실패 시 복사본이 고아로 남는다. 사진 수가 늘면 정리 배치로 users/ 접두사의 미참조 객체를 지운다
    public String promote(long userId, String key) {
        String fileName = requireTmpKey(ImagePurpose.USER_PROFILE, userId, key);
        String permanentKey = PERMANENT_PREFIX + userId + "/" + fileName;
        storage.copy(key, permanentKey);
        return storage.publicUrl(permanentKey);
    }

    // API 11: 본인이 올린 CLUB_PROFILE 임시 키를 clubs/{clubId}/ 영구 위치로 복사한다. 검사와 실패 응답은 promote와 같다
    public String promoteClub(long userId, long clubId, String key) {
        String fileName = requireTmpKey(ImagePurpose.CLUB_PROFILE, userId, key);
        String permanentKey = CLUB_PERMANENT_PREFIX + clubId + "/" + fileName;
        storage.copy(key, permanentKey);
        return storage.publicUrl(permanentKey);
    }

    // 접두사·형식·만료를 검사하고 임시 키의 파일명 부분({uuid}.{ext})을 돌려준다
    private String requireTmpKey(ImagePurpose purpose, long userId, String key) {
        String prefix = purpose.tmpPrefixFor(userId);
        if (key.length() > 200
                || !key.startsWith(prefix)
                || !Pattern.matches(TMP_KEY_FORMAT, key.substring(prefix.length()))) {
            throw keyNotFound();
        }
        Optional<Instant> uploadedAt = storage.lastModified(key);
        if (uploadedAt.isEmpty()
                || !Instant.now(clock).isBefore(uploadedAt.get().plus(properties.tmpTtl()))) {
            throw keyNotFound();
        }
        return key.substring(prefix.length());
    }

    // 임시 객체는 DB 커밋 뒤에 지운다. 커밋 전에 지우면 롤백된 요청이 같은 키로 재시도할 수 없다
    public void deleteTmp(String key) {
        deleteQuietly(key);
    }

    // 저장된 사진 주소에서 영구 객체 키(users/{id}/{uuid}.ext)를 뽑는다. 공개 주소가 바뀌어도 같은 키를 얻는다.
    // 이 저장소의 사진이 아니면(카카오 프로필 등) 빈 값
    public static Optional<String> permanentKeyOf(String url) {
        if (url == null) {
            return Optional.empty();
        }
        Matcher m = PERMANENT_KEY.matcher(url);
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }

    // 이전 사진이 이 저장소의 본인 영구 위치에 있을 때만 지운다(카카오 프로필 같은 외부 주소는 건드리지 않는다)
    public void deletePrevious(long userId, String previousUrl) {
        permanentKeyOf(previousUrl)
                .filter(key -> key.startsWith(PERMANENT_PREFIX + userId + "/"))
                .ifPresent(this::deleteQuietly);
    }

    // 저장된 동아리 사진 주소에서 영구 객체 키(clubs/{id}/{uuid}.ext)를 뽑는다(permanentKeyOf는 users/ 전용이라 따로 둔다)
    public static Optional<String> clubKeyOf(String url) {
        if (url == null) {
            return Optional.empty();
        }
        Matcher m = CLUB_KEY.matcher(url);
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }

    // 이전 사진이 이 동아리의 영구 위치(clubs/{clubId}/)에 있을 때만 지운다
    public void deletePreviousClub(long clubId, String previousUrl) {
        clubKeyOf(previousUrl)
                .filter(key -> key.startsWith(CLUB_PERMANENT_PREFIX + clubId + "/"))
                .ifPresent(this::deleteQuietly);
    }

    private void deleteQuietly(String key) {
        try {
            storage.delete(key);
        } catch (RuntimeException e) {
            // 지우지 못해도 요청은 성공이다. 고아 객체는 버킷 정리에서 처리한다
            log.warn("사진 객체 삭제 실패 key={}", key, e);
        }
    }

    private static ImagePurpose parsePurpose(String value) {
        if (value == null || value.isBlank()) {
            return ImagePurpose.USER_PROFILE;
        }
        try {
            return ImagePurpose.valueOf(value.strip());
        } catch (IllegalArgumentException e) {
            throw invalid("purpose", "INVALID_VALUE");
        }
    }

    private static BusinessException keyNotFound() {
        return new BusinessException(
                ErrorCode.NOT_FOUND, "요청한 리소스를 찾을 수 없습니다.", List.of(ErrorDetail.of(null, "IMAGE_KEY_NOT_FOUND")));
    }

    private static BusinessException invalid(String field, String reason) {
        return new BusinessException(
                ErrorCode.VALIDATION_ERROR, "요청 값이 올바르지 않습니다.", List.of(ErrorDetail.of(field, reason)));
    }
}
