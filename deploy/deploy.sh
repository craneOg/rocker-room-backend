#!/usr/bin/env bash
# 운영 서버의 /opt/rockerroom/deploy.sh. SSM 문서 rockerroom-deploy가 root로 실행한다.
# 이 파일을 고치면 서버의 파일도 직접 바꿔야 한다(README "배포").
#
# 사용법: deploy.sh <40자 커밋>
# 순서: jar 내려받기 → DB 백업 → 교체·재시작 → 상태 확인 → 실패하면 이전 jar로 복구
#
# 저장소가 공개라 GitHub Actions 로그도 공개된다. Actions는 표준 출력만 보여 주므로
# 표준 출력에는 say로 정해진 문구만 쓰고, 명령의 오류(ARN 등이 섞일 수 있음)는 표준 오류로만 남긴다.
set -euo pipefail

# SSM으로 실행하면 로그인 셸이 아니라서 snap의 aws와 root의 MySQL 설정(~/.my.cnf)을 찾지 못할 수 있다
export HOME=/root
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/snap/bin
umask 077

APP_DIR=/opt/rockerroom
CONFIG=/etc/rockerroom/deploy.env # DEPLOY_BUCKET, AWS_REGION
BACKUP_DIR=/var/backups/rockerroom
BACKUP_KEEP=7
DB_NAME=rockerroom
SERVICE=rockerroom
# 상태 확인 전용 주소가 없어 로그인 시작 API를 쓴다. DB에 state를 저장한 뒤 카카오로 302를 보낸다
HEALTH_URL=http://127.0.0.1:8080/api/v1/auth/kakao/authorize
HEALTH_REDIRECT=https://kauth.kakao.com/
HEALTH_TIMEOUT=120

say() { echo "[deploy] $*"; }
die() {
    say "실패: $*"
    exit 1
}

healthy() {
    local deadline=$((SECONDS + HEALTH_TIMEOUT)) result
    while ((SECONDS < deadline)); do
        result=$(curl -s -o /dev/null --max-time 5 -w '%{http_code} %{redirect_url}' "$HEALTH_URL") || true
        [[ $result == "302 $HEALTH_REDIRECT"* ]] && return 0
        sleep 2
    done
    return 1
}

restart() {
    systemctl reset-failed "$SERVICE" || true
    systemctl restart "$SERVICE"
}

# 교체한 뒤 성공을 확인하지 못하고 끝나면(상태 확인 실패, 예상 못 한 오류, 중단) 항상 이전 jar로 되돌린다
swapped=0
on_exit() {
    local code=$?
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    rm -f "$APP_DIR/app.jar.new"
    if ((swapped)); then
        say "새 버전을 확인하지 못해 이전 jar로 되돌립니다."
        if cp -p "$APP_DIR/app.jar.prev" "$APP_DIR/app.jar.new" \
            && mv -f "$APP_DIR/app.jar.new" "$APP_DIR/app.jar" && restart && healthy; then
            say "복구 완료: 이전 버전이 동작 중입니다. DB는 되돌리지 않았습니다."
        else
            say "복구 실패: 서비스가 멈춰 있을 수 있습니다. 서버에서 journalctl -u $SERVICE 를 확인하세요."
        fi
        code=1
    fi
    exit "$code"
}

[[ $# -eq 1 && $1 =~ ^[0-9a-f]{40}$ ]] || die "40자 커밋 하나가 필요합니다."
commit=$1
[[ $EUID -eq 0 ]] || die "root로 실행해야 합니다."

exec 9>/run/lock/rockerroom-deploy.lock
flock -n 9 || die "다른 배포가 진행 중입니다."

[[ -r $CONFIG ]] || die "$CONFIG 파일이 없습니다."
# shellcheck source=/dev/null
source "$CONFIG"
[[ -n ${DEPLOY_BUCKET:-} && -n ${AWS_REGION:-} ]] || die "$CONFIG 에 DEPLOY_BUCKET과 AWS_REGION이 필요합니다."
[[ -f $APP_DIR/app.jar ]] || die "$APP_DIR/app.jar가 없습니다."

trap on_exit EXIT
trap 'exit 130' INT TERM HUP

say "jar 내려받기: $commit"
aws s3 cp "s3://$DEPLOY_BUCKET/releases/$commit.jar" "$APP_DIR/app.jar.new" \
    --region "$AWS_REGION" --only-show-errors >&2 \
    || die "jar를 받지 못했습니다. S3에 이 커밋의 jar가 있는지 확인하세요(90일 뒤 삭제). 서비스는 그대로입니다."
chmod 644 "$APP_DIR/app.jar.new"

say "DB 백업"
mkdir -p "$BACKUP_DIR"
backup=$BACKUP_DIR/$(date -u +%Y%m%dT%H%M%SZ)-before-$commit.sql
if ! mysqldump --single-transaction "$DB_NAME" >"$backup.partial"; then
    rm -f "$backup.partial"
    die "DB를 백업하지 못해 배포를 멈췄습니다. 서비스는 그대로입니다."
fi
mv "$backup.partial" "$backup"
# 파일 이름이 시각으로 시작하므로 이름순이 곧 시간순이다
find "$BACKUP_DIR" -maxdepth 1 -name '*-before-*.sql' | sort -r | tail -n +$((BACKUP_KEEP + 1)) | xargs -r rm -f --

say "교체하고 재시작"
cp -p "$APP_DIR/app.jar" "$APP_DIR/app.jar.prev.tmp"
mv -f "$APP_DIR/app.jar.prev.tmp" "$APP_DIR/app.jar.prev"
swapped=1
mv -f "$APP_DIR/app.jar.new" "$APP_DIR/app.jar"
restart || die "서비스를 재시작하지 못했습니다."

say "상태 확인(최대 ${HEALTH_TIMEOUT}초)"
healthy || die "새 버전이 정상 응답을 하지 않습니다."
swapped=0
say "배포 완료: $commit"
