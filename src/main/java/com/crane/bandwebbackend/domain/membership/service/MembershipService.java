package com.crane.bandwebbackend.domain.membership.service;

import com.crane.bandwebbackend.domain.club.entity.Club;
import com.crane.bandwebbackend.domain.club.entity.ClubStatus;
import com.crane.bandwebbackend.domain.membership.entity.JoinSource;
import com.crane.bandwebbackend.domain.membership.entity.MemberType;
import com.crane.bandwebbackend.domain.membership.entity.Membership;
import com.crane.bandwebbackend.domain.membership.entity.MembershipRole;
import com.crane.bandwebbackend.domain.membership.entity.MembershipStatus;
import com.crane.bandwebbackend.domain.membership.repository.MembershipRepository;
import com.crane.bandwebbackend.domain.user.entity.User;
import com.crane.bandwebbackend.global.audit.AuditRecorder;
import com.crane.bandwebbackend.global.error.BusinessException;
import com.crane.bandwebbackend.global.error.ErrorCode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
@RequiredArgsConstructor
public class MembershipService {
    private final MembershipRepository repository;
    private final CoreEntityLookupService entityLookup;
    private final AuditRecorder auditRecorder;

    // C-06: 이 상태의 소속 행은 재신청으로 되살린다
    private static final Set<MembershipStatus> REAPPLICABLE =
            EnumSet.of(MembershipStatus.WITHDRAWN, MembershipStatus.REJECTED, MembershipStatus.DECLINED);

    @Transactional(readOnly = true)
    public List<Membership> membershipsOfUser(Long userId) {
        return repository.findByUser_Id(userId);
    }

    /** API-150: 개별 접근 실패로 전체 조회를 중단하지 않고 현재 접근 가능한 소속만 반환한다. */
    @Transactional(readOnly = true)
    public List<Membership> accessibleMembershipsOfUser(Long userId) {
        return membershipsOfUser(userId).stream()
                .filter(member -> accessibleStatus(member.getStatus()))
                .toList();
    }

    private static boolean accessibleStatus(MembershipStatus status) {
        return status == MembershipStatus.ACTIVE
                || status == MembershipStatus.ON_LEAVE
                || status == MembershipStatus.GRADUATED;
    }

    @Transactional(readOnly = true)
    public boolean exists(Long clubId, Long userId) {
        return repository.findByClub_IdAndUser_Id(clubId, userId).isPresent();
    }

    /** 소속 존재와 접근 권한을 확인한다 */
    @Transactional(readOnly = true)
    public Membership require(Long clubId, Long membershipId) {
        // 동아리 경계를 쿼리 조건에 포함해 다른 동아리의 소속 ID 접근을 숨긴다.
        return repository
                .findByIdAndClub_Id(membershipId, clubId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "소속을 찾을 수 없습니다."));
    }

    /** 본인 소속은 상태와 관계없이 돌려준다. 그 밖에는 요청자 소속을 먼저 확인해, 외부인에게 대상 존재 여부가 드러나지 않게 한다 */
    @Transactional(readOnly = true)
    public Membership requireVisible(Long clubId, Long membershipId, Long actorUserId) {
        Optional<Membership> target = repository.findByIdAndClub_Id(membershipId, clubId);
        if (target.isPresent() && target.get().getUser().getId().equals(actorUserId)) {
            return target.get();
        }
        requireMember(clubId, actorUserId);
        return require(clubId, membershipId);
    }

    /** 소속 소속 여부를 확인한다 */
    @Transactional(readOnly = true)
    public Membership requireMember(Long clubId, Long actorUserId) {
        // 로그인 사용자의 동아리 소속을 조회한다.
        Membership membership = repository
                .findByClub_IdAndUser_Id(clubId, actorUserId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "동아리 소속이 없습니다."));
        // 실제 기능을 사용할 수 있는 활동·휴학·졸업 소속만 통과시킨다.
        if (!accessibleStatus(membership.getStatus())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "활동 가능한 동아리 소속이 아닙니다.");
        }
        return membership;
    }

    /** 소속 임원 권한을 확인한다 */
    @Transactional(readOnly = true)
    public Membership requireAdmin(Long clubId, Long actorUserId) {
        // 먼저 유효 소속인지 확인한 뒤 역할과 정회원 조건을 추가로 검사한다.
        Membership actor = requireMember(clubId, actorUserId);
        if (actor.getRole() != MembershipRole.CLUB_ADMIN
                || actor.getMemberType() != MemberType.REGULAR
                || (actor.getStatus() != MembershipStatus.ACTIVE && actor.getStatus() != MembershipStatus.ON_LEAVE)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "동아리 관리자 권한이 필요합니다.");
        }
        return actor;
    }

    /** MEM-03: 비유효 소속도 본인은 조회할 수 있지만 타인의 상세는 임원만 조회한다. */
    @Transactional(readOnly = true)
    public Membership detail(Long clubId, Long membershipId, Long actorUserId) {
        // 본인에게는 비활성 이력도 보여 주고, 타인 상세는 관리자 또는 정회원에게만 허용한다.
        Membership target = requireVisible(clubId, membershipId, actorUserId);
        if (!target.getUser().getId().equals(actorUserId)) {
            Membership actor = requireMember(clubId, actorUserId);
            boolean admin = actor.getRole() == MembershipRole.CLUB_ADMIN
                    && actor.getMemberType() == MemberType.REGULAR
                    && (actor.getStatus() == MembershipStatus.ACTIVE || actor.getStatus() == MembershipStatus.ON_LEAVE);
            if (!admin && actor.getMemberType() != MemberType.REGULAR) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "소속을 찾을 수 없습니다.");
            }
            if (!admin
                    && target.getStatus() != MembershipStatus.ACTIVE
                    && target.getStatus() != MembershipStatus.ON_LEAVE
                    && target.getStatus() != MembershipStatus.GRADUATED) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "소속을 찾을 수 없습니다.");
            }
        }
        return target;
    }

    /** 소속 임원용 목록을 조회한다 */
    @Transactional(readOnly = true)
    public List<Membership> listAdmin(Long clubId, Long actorUserId) {
        // 관리자 권한 확인 후 상태와 무관한 전체 운영 목록을 반환한다.
        requireAdmin(clubId, actorUserId);
        return repository.findByClub_Id(clubId);
    }

    /** 소속 공개 목록을 조회한다 */
    @Transactional(readOnly = true)
    public List<Membership> listPublic(Long clubId, Long actorUserId) {
        // 공개 목록은 정회원에게만 허용해 객원의 동아리 전체 명단 접근을 막는다.
        Membership actor = requireMember(clubId, actorUserId);
        if (actor.getMemberType() != MemberType.REGULAR) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "부원 목록을 찾을 수 없습니다.");
        }
        // 가입 완료 상태만 남겨 대기·거절·탈퇴 기록을 공개하지 않는다.
        return repository.findByClub_Id(clubId).stream()
                .filter(member -> member.getStatus() == MembershipStatus.ACTIVE
                        || member.getStatus() == MembershipStatus.ON_LEAVE
                        || member.getStatus() == MembershipStatus.GRADUATED)
                .toList();
    }

    /** 소속 초대한다 */
    @Transactional
    public Membership invite(Long clubId, Long actorUserId, String handle, MemberType type, String displayName) {
        // 초대 권한과 요청 필드를 먼저 검증한다.
        requireAdmin(clubId, actorUserId);
        validateDisplayName(displayName);
        if (type == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "소속 유형이 필요합니다.");
        }
        Club club = requireClub(clubId);
        // applyToJoin과 같은 순서로 동아리 행 → 기존 소속 행을 잠가 가입 신청과 직렬화한다
        entityLookup.lockAndRefresh(club);
        if (club.getStatus() != ClubStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "CLUB_INACTIVE", "비활성 동아리에는 직접 추가할 수 없습니다.");
        }
        // 정확한 핸들로 활성 사용자를 찾고 기존 소속 이력을 확인한다.
        User user = entityLookup.byHandle(handle);
        Membership existing =
                repository.findByClub_IdAndUser_Id(clubId, user.getId()).orElse(null);
        // 재초대 가능한 종료 상태는 기존 행을 재사용해 동아리-사용자 유일성을 보존한다.
        if (existing != null) {
            entityLookup.lockAndRefresh(existing);
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            if (existing.getStatus() == MembershipStatus.INVITED
                    && now.isBefore(invitationExpiresAt(existing.getInvitedAt()))) {
                throw new BusinessException(ErrorCode.DUPLICATE, "DUPLICATE_MEMBERSHIP", "유효한 초대가 이미 있습니다.");
            }
            MembershipStatus before = existing.getStatus();
            try {
                existing.restartInvitation(type, displayName, now);
                repository.flush();
                auditRecorder.record(
                        clubId,
                        actorUserId,
                        "MEMBER_ADDED_BY_ADMIN",
                        "MEMBERSHIP",
                        existing.getId(),
                        null,
                        Map.of("from", before.toString(), "to", "INVITED"));
                return existing;
            } catch (IllegalStateException exception) {
                throw new BusinessException(ErrorCode.DUPLICATE, "DUPLICATE_MEMBERSHIP", "이미 유효한 소속이 있습니다.");
            }
        }
        // 동시 초대·가입 신청은 uk_membership_club_user 위반으로 걸러 reason 있는 409로 돌려준다
        Membership invited;
        try {
            invited = repository.saveAndFlush(
                    Membership.invite(club, user, type, displayName, LocalDateTime.now(ZoneOffset.UTC)));
        } catch (DataIntegrityViolationException exception) {
            throw duplicateMembership();
        }
        auditRecorder.record(
                clubId,
                actorUserId,
                "MEMBER_ADDED_BY_ADMIN",
                "MEMBERSHIP",
                invited.getId(),
                null,
                Map.of("to", "INVITED"));
        return invited;
    }

    /** API-014: 가입 코드 또는 검색으로 가입을 신청한다. 코드·공개 여부가 맞지 않으면 존재를 숨겨 404 */
    @Transactional
    public Membership applyToJoin(Long clubId, Long userId, JoinSource source, String joinCode, String displayName) {
        if (source != JoinSource.JOIN_CODE && source != JoinSource.SEARCH) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "source가 유효하지 않습니다.");
        }
        if (source == JoinSource.JOIN_CODE && joinCode == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "joinCode가 필요합니다.");
        }
        // 틀린 코드 요청이 동아리 잠금을 잡지 않도록 잠금 없이 먼저 확인한다
        Club club = requireClub(clubId);
        requireJoinable(club, source, joinCode);
        User user = entityLookup.requireActive(userId);
        validateDisplayName(displayName);
        // 재신청이 승인·초대 수락과 같은 소속 행을 덮어쓰지 않도록 동아리 행을 잠근다(§0.4, decide와 같은 잠금).
        // 위 읽기로 스냅숏이 이미 정해졌으므로 잠금 읽기(refresh)로 최신값을 다시 읽어 확인한다
        entityLookup.lockAndRefresh(club);
        requireJoinable(club, source, joinCode);
        Membership existing = repository.findByClub_IdAndUser_Id(clubId, userId).orElse(null);
        if (existing != null) {
            entityLookup.lockAndRefresh(existing);
        }
        if (existing != null && !REAPPLICABLE.contains(existing.getStatus())) {
            throw duplicateMembership();
        }
        // 동시 신청은 uk_membership_club_user 위반으로 걸러 같은 409로 돌려준다
        if (existing != null) {
            existing.restartApplication(source, displayName);
            repository.flush();
            return existing;
        }
        try {
            return repository.saveAndFlush(Membership.apply(club, user, source, displayName));
        } catch (DataIntegrityViolationException exception) {
            throw duplicateMembership();
        }
    }

    /** API-028: 신청자 본인이 대기 중인 가입 신청을 취소한다 */
    @Transactional
    public Membership cancelJoinRequest(Long clubId, Long requestId, Long actorUserId) {
        // 승인과 직렬화하고 비활성 동아리는 거부한다(§0.4, G-08)
        Club club = entityLookup.lockClub(clubId);
        Membership request = require(clubId, requestId);
        if (!request.getUser().getId().equals(actorUserId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "소속을 찾을 수 없습니다.");
        }
        if (club.getStatus() != ClubStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "CLUB_INACTIVE", "비활성 동아리에서는 변경할 수 없습니다.");
        }
        if (request.getStatus() != MembershipStatus.PENDING) {
            throw BusinessException.invalidState("대기 중인 신청만 취소할 수 있습니다.");
        }
        request.cancelApplication();
        auditRecorder.record(
                clubId,
                actorUserId,
                "JOIN_REQUEST_CANCELED",
                "MEMBERSHIP",
                requestId,
                null,
                Map.of("from", "PENDING", "to", "WITHDRAWN"));
        return request;
    }

    private static BusinessException duplicateMembership() {
        return new BusinessException(ErrorCode.DUPLICATE, "DUPLICATE_MEMBERSHIP", "이미 소속이 있거나 신청 중입니다.");
    }

    /** API-011: 동아리 생성 트랜잭션 안에서 생성자 소속을 만든다. 권한 검사 없음 */
    public Membership createCreatorMembership(Club club, User user) {
        return repository.save(Membership.createForCreator(club, user, LocalDateTime.now(ZoneOffset.UTC)));
    }

    /** 선택 표시명의 공백 여부와 최대 길이를 검증한다. */
    private static void validateDisplayName(String displayName) {
        if (displayName != null && (displayName.isBlank() || displayName.length() > 50)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "표시명은 1~50자여야 합니다.");
        }
    }

    // 비활성·비공개·코드 불일치(형식 오류, 코드 없음 포함)는 모두 같은 404(C-08)
    private static void requireJoinable(Club club, JoinSource source, String joinCode) {
        boolean joinable = club.getStatus() == ClubStatus.ACTIVE
                && (source == JoinSource.SEARCH ? club.isSearchable() : joinCode.equals(club.getJoinCode()));
        if (!joinable) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "동아리를 찾을 수 없습니다.");
        }
    }

    /** 연결된 동아리 조회 포트로 동아리 존재를 확인한다. */
    private Club requireClub(Long clubId) {
        return entityLookup.require(clubId);
    }

    /** 초대 시각에서 한국 달력 기준 한 달 뒤의 UTC 만료 시각을 계산한다. */
    private static LocalDateTime invitationExpiresAt(LocalDateTime invitedAt) {
        return invitedAt
                .atZone(ZoneOffset.UTC)
                .withZoneSameInstant(ZoneId.of("Asia/Seoul"))
                .plusMonths(1)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    /** 소속 초대 만료 시각을 계산한다 */
    public LocalDateTime invitationExpiresAt(Membership membership) {
        if (membership.getInvitedAt() == null) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "초대 기록이 없습니다.");
        }
        return invitationExpiresAt(membership.getInvitedAt());
    }
}
