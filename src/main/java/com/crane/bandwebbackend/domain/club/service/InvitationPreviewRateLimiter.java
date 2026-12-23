package com.crane.bandwebbackend.domain.club.service;

import com.crane.bandwebbackend.global.ratelimit.FixedWindowRateLimiter;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

// C-17: 로그인 전 초대 미리보기는 IP별 요청 횟수를 제한한다
@Component
public class InvitationPreviewRateLimiter extends FixedWindowRateLimiter {

    public InvitationPreviewRateLimiter(
            Clock clock,
            @Value("${app.rate-limit.invitation-preview.limit:30}") int limit,
            @Value("${app.rate-limit.invitation-preview.window:PT1M}") Duration window) {
        super(clock, limit, window);
    }
}
