package com.crane.bandwebbackend.global.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.crane.bandwebbackend.domain.membership.dto.MembershipPartsRequest;
import com.crane.bandwebbackend.domain.schedule.dto.ScheduleCreateRequest;
import com.crane.bandwebbackend.domain.setlist.dto.SetlistRequest;
import com.crane.bandwebbackend.domain.song.dto.SongRequests;
import com.crane.bandwebbackend.domain.team.dto.TeamRequests;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.Collections;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ListSizeLimitTest {

    private final Validator validator =
            Validation.buildDefaultValidatorFactory().getValidator();

    static Stream<Arguments> lists() {
        return Stream.of(
                Arguments.of(ScheduleCreateRequest.class, "teamIds"),
                Arguments.of(ScheduleCreateRequest.class, "songIds"),
                Arguments.of(MembershipPartsRequest.class, "partIds"),
                Arguments.of(SetlistRequest.class, "items"),
                Arguments.of(SongRequests.Create.class, "sessions"),
                Arguments.of(SongRequests.Create.class, "requirements"),
                Arguments.of(SongRequests.Sessions.class, "items"),
                Arguments.of(SongRequests.Requirements.class, "items"),
                Arguments.of(TeamRequests.Create.class, "members"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("lists")
    @DisplayName("G-10: 요청 목록은 100개까지 받는다")
    void maxHundred(Class<?> type, String field) throws Exception {
        assertThat(violates(type, field, 100)).isFalse();
        assertThat(violates(type, field, 101)).isTrue();
    }

    private boolean violates(Class<?> type, String field, int count) throws Exception {
        String element = field.endsWith("Ids") ? "\"1\"" : "{}";
        String json = "{\"" + field + "\":[" + String.join(",", Collections.nCopies(count, element)) + "]}";
        Object request = new ObjectMapper().readValue(json, type);
        return validator.validate(request).stream()
                .anyMatch(violation -> violation.getPropertyPath().toString().equals(field));
    }
}
