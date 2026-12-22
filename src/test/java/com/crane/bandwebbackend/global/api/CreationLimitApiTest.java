package com.crane.bandwebbackend.global.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.crane.bandwebbackend.TestcontainersConfiguration;
import com.crane.bandwebbackend.global.security.AuthPrincipal;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;

/** 시드: 1 = 임원. 사용자별 생성 횟수는 메모리에 남으므로 테스트마다 다른 사용자를 쓴다. */
@SpringBootTest(properties = "app.rate-limit.club-create.limit=5")
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@Sql({"/performance-flow-cleanup.sql", "/performance-flow-seed.sql"})
@Sql(scripts = "/performance-flow-cleanup.sql", executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
class CreationLimitApiTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    private MockHttpServletResponse send(long actorId, String method, String path, String json) throws Exception {
        return mvc.perform(request(HttpMethod.valueOf(method), "/api/v1" + path)
                        .with(authentication(new UsernamePasswordAuthenticationToken(
                                new AuthPrincipal(actorId, "sid", "jti", false), null, List.of())))
                        .header("X-Requested-With", "XMLHttpRequest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andReturn()
                .getResponse();
    }

    private static String ids(int count) {
        return "[" + String.join(",", Collections.nCopies(count, "\"1\"")) + "]";
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            /memberships/2/parts                      | PUT   | partIds | {"partIds":%s}
            /performances/1/schedules                 | POST  | teamIds | {"startAt":"2030-02-01T10:00:00+09:00","endAt":"2030-02-01T11:00:00+09:00","teamIds":%s}
            /performances/1/schedules/50              | PATCH | teamIds | {"version":"0","teamIds":%s}
            /performances/1/schedules/50              | PATCH | songIds | {"version":"0","songIds":%s}
            /performances/1/schedules/50/validate     | POST  | songIds | {"version":"0","songIds":%s}
            """)
    @DisplayName("G-10: 목록이 100개를 넘으면 400이고 field가 해당 목록이다")
    void listOverLimit(String path, String method, String field, String body) throws Exception {
        jdbc.update("INSERT INTO practice_schedule (id, performance_id, title, start_at, end_at, created_by_user_id)"
                + " VALUES (50, 1, '합주', '2030-02-01 01:00:00', '2030-02-01 02:00:00', 1)");

        var response = send(1, method, "/clubs/1" + path, body.formatted(ids(101)));

        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(400);
        assertThat(text).contains("VALIDATION_ERROR", "\"field\":\"" + field + "\"");
    }

    @Test
    @DisplayName("API-011: 동아리 생성은 5번까지 되고 6번째는 429와 Retry-After다. 이름 중복 실패는 세지 않는다")
    void clubCreateLimit() throws Exception {
        jdbc.update("INSERT INTO users (id, name, handle) VALUES (90, '생성자', 'creator_90')");
        assertThat(send(90, "POST", "/clubs", club("테스트밴드")).getStatus()).isEqualTo(409);
        for (int i = 1; i <= 5; i++) {
            assertThat(send(90, "POST", "/clubs", club("새 밴드 " + i)).getStatus())
                    .isEqualTo(201);
        }

        var response = send(90, "POST", "/clubs", club("새 밴드 6"));

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isNotNull();
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("RATE_LIMITED");
    }

    private static String club(String name) {
        return "{\"name\":\"" + name + "\",\"clubType\":\"BAND\"}";
    }
}
