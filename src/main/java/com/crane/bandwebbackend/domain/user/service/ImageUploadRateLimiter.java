package com.crane.bandwebbackend.domain.user.service;

import com.crane.bandwebbackend.global.ratelimit.FixedWindowRateLimiter;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

// API 129: 사진 업로드는 사용자별 요청 횟수를 제한한다
@Component
public class ImageUploadRateLimiter extends FixedWindowRateLimiter {

    public ImageUploadRateLimiter(
            Clock clock,
            @Value("${app.rate-limit.image-upload.limit:20}") int limit,
            @Value("${app.rate-limit.image-upload.window:PT10M}") Duration window) {
        super(clock, limit, window);
    }
}
