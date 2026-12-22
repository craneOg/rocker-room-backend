package com.crane.bandwebbackend.domain.club.service;

import com.crane.bandwebbackend.global.ratelimit.FixedWindowRateLimiter;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

// API 11: 동아리 생성은 사용자별 횟수를 제한한다
@Component
public class ClubCreateRateLimiter extends FixedWindowRateLimiter {

    public ClubCreateRateLimiter(
            Clock clock,
            @Value("${app.rate-limit.club-create.limit:5}") int limit,
            @Value("${app.rate-limit.club-create.window:P1D}") Duration window) {
        super(clock, limit, window);
    }
}
