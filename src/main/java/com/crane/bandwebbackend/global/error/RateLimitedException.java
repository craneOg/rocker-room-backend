package com.crane.bandwebbackend.global.error;

import lombok.Getter;

// 요청이 너무 많을 때 429와 Retry-After로 응답하기 위한 예외
@Getter
public class RateLimitedException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitedException(long retryAfterSeconds) {
        super("요청이 너무 많습니다.");
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
