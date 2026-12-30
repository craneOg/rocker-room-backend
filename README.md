# band-web-backend

밴드 동아리 공연 준비 서비스(rocker-room)의 백엔드 API 서버. 규칙은 `agent.md` 참고.

## 로컬 실행

1. MySQL 8.4: `docker compose up -d`
2. 환경 변수: `JWT_SECRET`(필수, 32바이트 이상), `APP_CORS_ORIGIN`(선택, 기본 `http://localhost:5173`)
3. `./gradlew bootRun --args='--spring.profiles.active=local'`

Swagger UI: `http://localhost:8080/swagger-ui/index.html` (local 프로필에서만 노출, 운영·스테이징은 비노출)

## 테스트

`./gradlew spotlessApply spotlessCheck checkstyleMain checkstyleTest test` (Docker 실행 필요, Testcontainers)

## 배포

`main`에 병합하면 `.github/workflows/deploy.yml`이 jar를 빌드해 S3에 올리고, SSM으로 서버의 `/opt/rockerroom/deploy.sh`를 실행한다. 새 버전이 상태 확인에 실패하면 서버가 이전 jar로 되돌리고 작업은 실패로 끝난다. DB는 되돌리지 않는다.

- 이전 버전으로 되돌리기: Actions → Deploy → Run workflow에서 브랜치는 `main`, commit에는 되돌릴 커밋 40자를 넣는다(S3에 jar가 남아 있는 90일 이내).
- `deploy/deploy.sh`는 자동으로 서버에 반영되지 않는다. 고쳤으면 서버의 파일도 바꾼다.
- 서버 설정: `/etc/rockerroom/deploy.env`에 `DEPLOY_BUCKET`, `AWS_REGION`
- DB 백업: 배포할 때마다 서버의 `/var/backups/rockerroom`에 저장하고 최근 7개만 남긴다.

## 다음 작업

auth 도메인 구현 시 입력:
- 카카오 로그인 연동, 로그인·재발급·로그아웃 API
- 리프레시 토큰 저장(SHA-256 해시, 로테이션, family 폐기)
- 로그아웃 시 액세스 토큰 jti를 블랙리스트에 기록
- 쿠키 발급·삭제는 `CookieFactory`로만 한다
