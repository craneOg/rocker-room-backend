package com.crane.bandwebbackend.global.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.crane.bandwebbackend.TestcontainersConfiguration;
import com.crane.bandwebbackend.domain.user.entity.User;
import com.crane.bandwebbackend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class DbErrorLogTest {

    private static final String HANDLE = "log_probe_handle";

    @Autowired
    UserRepository users;

    @Autowired
    GlobalExceptionHandler handler;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM users WHERE handle = ?", HANDLE);
    }

    @Test
    @DisplayName("DB 중복 오류가 나도 입력값은 로그에 남지 않고 오류 코드는 기록된다")
    void duplicateValueIsNotLogged(CapturedOutput output) {
        users.saveAndFlush(userWithHandle());

        DataIntegrityViolationException e =
                catchThrowableOfType(DataIntegrityViolationException.class, () -> users.saveAndFlush(userWithHandle()));

        // 예외 원인에는 입력값이 들어 있다. 로그에 남기지 않는지 확인하는 전제다
        assertThat(e.getMostSpecificCause().getMessage()).contains(HANDLE);
        assertThat(handler.handle(e).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(output).contains("sqlErrorCode=1062").doesNotContain(HANDLE);
    }

    private static User userWithHandle() {
        User user = User.createFromProvider("로그 확인", null);
        user.changeHandle(HANDLE);
        return user;
    }
}
