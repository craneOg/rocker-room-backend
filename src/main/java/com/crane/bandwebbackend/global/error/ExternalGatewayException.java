package com.crane.bandwebbackend.global.error;

// 외부 연동(카카오 등) 실패 시 502 Bad Gateway로 응답하기 위한 예외
public class ExternalGatewayException extends RuntimeException {

    public ExternalGatewayException(String message) {
        super(message);
    }

    public ExternalGatewayException(String message, Throwable cause) {
        super(message, cause);
    }
}
