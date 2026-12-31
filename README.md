# rockerroom 백엔드

밴드 동아리의 선곡 투표, 팀 편성, 합주 시간 조율, 공연 순서를 한곳에서 하는 서비스의 API 서버입니다.

- 서비스: https://www.rockerroom.kro.kr
- 프론트엔드: [craneOg/rocker-room-frontend](https://github.com/craneOg/rocker-room-frontend)
- 상태: 3인 팀에서 개발하고 있습니다.

## 주요 기능

- **인증**: 카카오 로그인, 토큰 재발급, 현재 기기와 모든 기기 로그아웃, 탈퇴 계정 복구
- **동아리**: 동아리와 파트 관리, 가입 신청과 초대, 멤버 역할 관리
- **공연**: 참여 신청, 팀 구성과 심사, 후보곡 투표, 연주 가능 여부, 세트리스트
- **일정**: 합주 가능 시간 입력, 공통 가능 시간 조회, 합주 일정, 오디션
- **운영**: 동아리와 사용자 관리, 감사 기록

## 기술 스택

Java 17, Spring Boot 3.5, Spring Security, JPA, QueryDSL, MySQL 8.4, Flyway, Testcontainers

## 설계에서 신경 쓴 점

- **재발급 토큰 재사용 탐지**: 재발급 토큰은 한 번만 쓸 수 있습니다. 이미 교체된 토큰이 다시 오면 같은 로그인에서 나온 토큰을 모두 폐기합니다. ([#14](https://github.com/craneOg/rocker-room-backend/pull/14))
- **동시 요청의 교착 상태 방지**: 같은 팀에 팀원을 동시에 추가하면 서로의 잠금을 기다리던 문제를, 팀을 먼저 잠그는 순서로 바꿔 해결했습니다. ([#81](https://github.com/craneOg/rocker-room-backend/pull/81))
- **공연 간 데이터 섞임 방지**: 다른 공연의 팀, 곡, 참여자가 연결되지 않도록 공연 ID를 포함한 복합 외래 키로 DB에서 제한합니다. ([ERD](docs/erd_v7_3.sql))

## 코드 구성

`src/main/java/com/crane/bandwebbackend` 아래를 도메인별로 나눴습니다.

| 구분 | 패키지 (`domain/`) |
|---|---|
| 사용자와 인증 | `auth`, `user` |
| 동아리 | `club`, `membership`, `part`, `home` |
| 공연 | `performance`, `participant`, `team`, `song`, `vote`, `playability`, `evaluation`, `setlist` |
| 일정 | `availability`, `schedule`, `audition` |
| 운영 | `admin` |

보안, 오류 처리, 감사 기록 같은 공통 코드는 `global/`에 있습니다. DB 스키마는 `src/main/resources/db/migration`의 Flyway 파일로 관리합니다.

## 로컬 실행

JDK 17과 Docker가 필요합니다.

1. MySQL을 실행합니다.

   ```bash
   docker run -d --name rockerroom-mysql -p 3307:3306 -e MYSQL_ROOT_PASSWORD=local-only -e MYSQL_DATABASE=rockerroom mysql:8.4
   ```

2. 환경 변수를 설정합니다. 아래 비밀번호는 로컬 전용 예시입니다.

   ```bash
   export SPRING_DATASOURCE_URL=jdbc:mysql://localhost:3307/rockerroom
   export SPRING_DATASOURCE_USERNAME=root
   export SPRING_DATASOURCE_PASSWORD=local-only
   export JWT_SECRET="$(openssl rand -base64 32)"
   ```

3. MySQL이 준비되면 서버를 실행합니다. 테이블은 처음 실행할 때 만들어집니다.

   ```bash
   ./gradlew bootRun --args='--spring.profiles.active=local'
   ```

Swagger UI는 http://localhost:8080/swagger-ui/index.html 에서 볼 수 있으며, `local` 프로필에서만 열립니다.

카카오 로그인과 사진 업로드는 실제 설정값이 있어야 동작합니다. 필요한 변수 이름은 [`application.properties`](src/main/resources/application.properties)에 있습니다. 프론트엔드 주소가 `http://localhost:5173`이 아니면 `APP_CORS_ORIGIN`도 설정합니다.

## 테스트

Testcontainers로 MySQL을 실행하므로 Docker가 켜져 있어야 합니다.

```bash
./gradlew spotlessCheck checkstyleMain checkstyleTest test
```

포맷은 `./gradlew spotlessApply`로 정리합니다.

## 개발 규칙

사람과 AI 도구가 함께 지키는 규칙은 [agent.md](agent.md)에 있습니다.
