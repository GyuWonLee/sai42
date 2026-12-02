package a509.sai42.company.membership;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.IdempotencyService;
import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.membership.CompanyMemberEventRepository.EventType;
import a509.sai42.company.membership.CompanyMemberEventRepository.MemberEvent;
import a509.sai42.company.membership.CompanyMemberListRepository.ConnectedMember;
import a509.sai42.company.membership.CompanyMemberListRepository.Position;
import a509.sai42.company.membership.CompanyMemberListRepository.RemovedMember;
import a509.sai42.company.membership.CompanyMemberListRepository.RemovedPosition;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 회원 관리(기업 관리자 전용). 회원 목록, 관리자 이전, 회원 내보내기와 7일 되돌리기.
 */
@Service
public class CompanyMemberService {

	static final String TRANSFER_RESOURCE_TYPE = "COMPANY_ADMIN_TRANSFER";
	// 140 end_reason: 관리자가 내보냄
	static final String REMOVED_BY_ADMIN = "REMOVED_BY_ADMIN";
	// 내보낸 뒤 되돌릴 수 있는 기간
	static final Duration RESTORE_WINDOW = Duration.ofDays(7);

	// 회원 선택 목록 상한(기업 회원 수가 적어 페이지 없이 준다)
	static final int DIRECTORY_LIMIT = 500;

	private final MembershipQueryService membership;
	private final CompanyMemberListRepository memberList;
	private final CompanyMemberRepository members;
	private final CompanyMemberEventRepository events;
	private final CompanyRepository companies;
	private final UserRepository users;
	private final IdempotencyService idempotency;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;
	private final MembershipCommandService membershipCommands;

	public CompanyMemberService(MembershipQueryService membership, CompanyMemberListRepository memberList,
		CompanyMemberRepository members, CompanyMemberEventRepository events, CompanyRepository companies,
		UserRepository users, IdempotencyService idempotency, TransactionTemplate transactionTemplate, Clock clock,
		MembershipCommandService membershipCommands) {
		this.membershipCommands = membershipCommands;
		this.membership = membership;
		this.memberList = memberList;
		this.members = members;
		this.events = events;
		this.companies = companies;
		this.users = users;
		this.idempotency = idempotency;
		this.transactionTemplate = transactionTemplate;
		this.clock = clock;
	}

	/**
	 * 이 기업의 연결 회원(일반 회원·관리자). 관리자 먼저, 그다음 연결일 순이다. 가입 승인 대기는 가입 요청 목록(6.5)에 있다.
	 *
	 * @param cursor 이전 페이지의 nextCursor. 첫 페이지면 null
	 * @param size   1~100
	 */
	@Transactional(readOnly = true)
	public CursorPage<MemberView> list(UUID userId, UUID companyId, String cursor, int size) {
		membership.requireCompanyAdmin(userId, companyId);
		return page(memberList.findConnected(companyId, decodeCursor(cursor), size + 1), size,
			last -> encodeCursor(last.position()), MemberView::of);
	}

	/**
	 * 같은 기업 회원 선택 목록(API 6.8B, 체크리스트 담당자 지정 등). 기업의 연결 회원·관리자 누구나 본다. 이름·역할만 주고
	 * 이메일·연결 정보는 주지 않는다. 기업 회원 수가 적어 페이지 없이 상한까지 한 번에 준다.
	 */
	public List<DirectoryEntry> directory(UUID userId, UUID companyId) {
		membership.requireConnectedMember(userId, companyId);
		return memberList.findDirectory(companyId, DIRECTORY_LIMIT).stream()
			.map(member -> new DirectoryEntry(member.userId(), member.name(), member.companyRole(),
				member.userId().equals(userId)))
			.toList();
	}

	// 커서는 마지막 회원의 정렬 키(관리자 여부 순위, 연결일, ID)다
	static String encodeCursor(Position position) {
		return CursorCodec.encode(position.rank(), position.joinedAt(), position.memberId());
	}

	private static Position decodeCursor(String cursor) {
		return CursorCodec.decode(cursor, 3, parts -> new Position(Integer.parseInt(parts[0]),
			Instant.parse(parts[1]), UUID.fromString(parts[2])));
	}

	/**
	 * 관리자를 같은 기업의 연결된 일반 회원에게 넘긴다(API 6.8). 기존 관리자는 일반 회원으로 남는다.
	 * <ul>
	 *   <li>대상 없음·다른 기업: 404 RESOURCE_NOT_FOUND</li>
	 *   <li>대상이 연결된 일반 회원이 아님(자기 자신·가입 승인 대기·종료·탈퇴 계정): 409 STATE_CONFLICT</li>
	 *   <li>대상 version이 다름: 412 VERSION_CONFLICT</li>
	 * </ul>
	 * 기존 관리자를 상대로 낸 진행 중 이의제기는 닫는다(ADMIN_CHANGED).
	 *
	 * @param claim 멱등 키로 선점한 요청이면 그 선점(같은 트랜잭션에서 완료 기록). 키가 없으면 null
	 */
	public TransferView transfer(Claim claim, UUID userId, UUID companyId, TransferCommand command) {
		return asLockedAdmin(userId, companyId, () -> {
			CompanyMember previous = members.findByUserIdAndEndedAtIsNull(userId).orElseThrow();
			CompanyMember target = connectedMember(companyId, command.targetMemberId(), command.version());
			if (!users.findById(target.getUserId()).orElseThrow().isActive()) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
			}

			previous.demoteToMember();
			members.saveAndFlush(previous);
			target.promoteToAdmin();
			members.flush();
			membershipCommands.closeAdminClaimsAgainst(companyId, userId, now());

			MemberEvent event = record(EventType.ADMIN_TRANSFERRED, target, previous.getId(), userId,
				command.reason());
			if (claim != null) {
				idempotency.complete(claim, TRANSFER_RESOURCE_TYPE, event.id(), 201);
			}
			return toTransferView(event);
		});
	}

	/**
	 * 같은 멱등 키 재요청: 이전 결과를 다시 돌려준다. 요청자는 이전 뒤 일반 회원이므로 연결 회원인지만 다시 본다.
	 */
	@Transactional(readOnly = true)
	public TransferView replayTransfer(UUID userId, UUID companyId, UUID transferId) {
		membership.requireConnectedMember(userId, companyId);
		MemberEvent event = events.find(transferId, companyId, EventType.ADMIN_TRANSFERRED)
			.filter(found -> found.actorUserId().equals(userId))
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		return toTransferView(event);
	}

	/**
	 * 회원 내보내기: 그 기업 연결만 끝낸다(접근 차단). 계정과 그 사람이 만든 기업 자료·AI 대화는 그대로 두고,
	 * 7일 안에는 되돌릴 수 있다. 권한은 매 요청 DB로 판단하므로 대상의 다음 요청부터 이 기업에 접근하지 못한다.
	 * <ul>
	 *   <li>대상 없음·다른 기업: 404 RESOURCE_NOT_FOUND</li>
	 *   <li>대상이 연결된 일반 회원이 아님(관리자 자신·가입 승인 대기·이미 종료): 409 STATE_CONFLICT</li>
	 *   <li>대상 version이 다름: 412 VERSION_CONFLICT</li>
	 * </ul>
	 */
	public Removal remove(UUID userId, UUID companyId, UUID memberId, long version) {
		return asLockedAdmin(userId, companyId, () -> {
			CompanyMember target = connectedMember(companyId, memberId, version);
			MemberEvent event = record(EventType.MEMBER_REMOVED, target, null, userId, null);
			target.end(event.occurredAt(), REMOVED_BY_ADMIN);
			return new Removal(target.getId(), event.occurredAt(), event.occurredAt().plus(RESTORE_WINDOW));
		});
	}

	/**
	 * 내보낸 회원 되돌리기: 7일 안이면 새 연결(일반 회원)을 바로 만든다. 자료·AI 대화는 사용자·기업 기준이라 그대로 이어서 쓴다.
	 * 이미 되돌렸으면 그 결과를 다시 돌려준다.
	 * <ul>
	 *   <li>이 기업에서 내보낸 기록이 없음: 404 RESOURCE_NOT_FOUND</li>
	 *   <li>되돌릴 수 없음: 409 STATE_CONFLICT, details.reason = EXPIRED(7일 지남)·ACCOUNT_INACTIVE(탈퇴 등)·
	 *       ALREADY_CONNECTED(지금 다른 연결이 있음)</li>
	 * </ul>
	 */
	public Restoration restore(UUID userId, UUID companyId, UUID memberId) {
		membership.requireCompanyAdmin(userId, companyId);
		return transactionTemplate.execute(status -> {
			// 내보낸 연결은 ended_at = 내보낸 시각(이력 occurred_at과 같음)으로 끝나 있고 다시 바뀌지 않는다
			CompanyMember original = members.findById(memberId)
				.filter(found -> found.getCompanyId().equals(companyId) && !found.isActive()
					&& REMOVED_BY_ADMIN.equals(found.getEndReason()))
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			// 탈퇴와 같은 순서(계정 → 기업)로 잠근다. 되돌리는 사이 탈퇴가 끝나지 않고, 순서가 같아 서로 기다리지 않는다
			User target = users.findByIdForUpdate(original.getUserId()).orElseThrow();
			lockAsAdmin(userId, companyId);
			Optional<MemberEvent> restored = events.findByRelated(memberId, companyId, EventType.MEMBER_RESTORED);
			if (restored.isPresent()) {
				return Restoration.of(restored.get());
			}
			Instant now = now();
			if (!now.isBefore(original.getEndedAt().plus(RESTORE_WINDOW))) {
				throw notRestorable("EXPIRED");
			}
			// 아래 두 조건은 내보낸 회원 목록의 restorable(CompanyMemberListRepository.findRemoved)과 같다
			if (!target.isActive()) {
				throw notRestorable("ACCOUNT_INACTIVE");
			}
			if (members.findCurrentMembership(original.getUserId()).isPresent()) {
				throw notRestorable("ALREADY_CONNECTED");
			}
			CompanyMember member = members.saveAndFlush(
				CompanyMember.restoredMember(original.getUserId(), companyId, original.isDomainVerified(), now));
			return Restoration.of(record(EventType.MEMBER_RESTORED, member, memberId, userId, null));
		});
	}

	/**
	 * 최근 7일 안에 내보냈고 아직 되돌리지 않은 회원(되돌리기 대상). 최근에 내보낸 순이다.
	 */
	@Transactional(readOnly = true)
	public CursorPage<RemovedView> listRemoved(UUID userId, UUID companyId, String cursor, int size) {
		membership.requireCompanyAdmin(userId, companyId);
		RemovedPosition after = CursorCodec.decode(cursor, 2,
			parts -> new RemovedPosition(Instant.parse(parts[0]), UUID.fromString(parts[1])));
		return page(memberList.findRemoved(companyId, now().minus(RESTORE_WINDOW), after, size + 1), size,
			last -> CursorCodec.encode(last.removedAt(), last.memberId()), RemovedView::of);
	}

	// size+1개를 읽어 다음 페이지가 있는지 판단하고, 이 페이지 마지막 항목으로 다음 커서를 만든다
	private static <R, V> CursorPage<V> page(List<R> fetched, int size, Function<R, String> cursorOf,
		Function<R, V> view) {
		boolean hasNext = fetched.size() > size;
		List<R> page = hasNext ? fetched.subList(0, size) : fetched;
		return new CursorPage<>(page.stream().map(view).toList(), hasNext ? cursorOf.apply(page.getLast()) : null,
			hasNext);
	}

	/**
	 * 관리자 변경 작업의 공통 앞부분: 빠른 권한 확인 → 기업 행 잠금 → 잠근 뒤 관리자 재확인. 작업은 같은 트랜잭션에서 한다.
	 */
	private <T> T asLockedAdmin(UUID userId, UUID companyId, Supplier<T> action) {
		membership.requireCompanyAdmin(userId, companyId);
		return transactionTemplate.execute(status -> {
			lockAsAdmin(userId, companyId);
			return action.get();
		});
	}

	// 기업 행을 잠근 뒤 관리자인지 다시 본다(그 사이 관리자 이전이 끝났을 수 있다. 권한 확인은 늘 DB 최신 값을 읽는다)
	private void lockAsAdmin(UUID userId, UUID companyId) {
		companies.findByIdForUpdate(companyId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		membership.requireCompanyAdmin(userId, companyId);
	}

	// 같은 기업에 연결된 일반 회원이고 version이 같아야 한다(관리자 이전·내보내기 대상)
	private CompanyMember connectedMember(UUID companyId, UUID memberId, long version) {
		CompanyMember target = members.findById(memberId)
			.filter(found -> found.getCompanyId().equals(companyId))
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (!target.isConnectedMemberOf(companyId)) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
		}
		if (target.getVersion() != version) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
		return target;
	}

	private MemberEvent record(EventType type, CompanyMember member, UUID relatedMemberId, UUID actorUserId,
		String reason) {
		MemberEvent event = new MemberEvent(IdGenerator.newId(), member.getCompanyId(), type, member.getId(),
			member.getUserId(), relatedMemberId, actorUserId, reason, now());
		events.insert(event);
		return event;
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	private static BusinessException notRestorable(String reason) {
		return new BusinessException(CommonErrorCode.STATE_CONFLICT, CommonErrorCode.STATE_CONFLICT.message(),
			List.of(), Map.of("reason", reason));
	}

	// 이전한 관리자(actor)와 새 관리자 이름을 한 번에 읽는다
	private TransferView toTransferView(MemberEvent event) {
		Map<UUID, String> names = users.findAllById(List.of(event.actorUserId(), event.userId())).stream()
			.collect(Collectors.toMap(User::getId, User::getDisplayName));
		return new TransferView(event.id(), new MemberRef(event.relatedMemberId(), names.get(event.actorUserId())),
			new MemberRef(event.memberId(), names.get(event.userId())), event.occurredAt());
	}

	/**
	 * @param reason 이전 사유(선택). 공백이면 없는 것으로 본다
	 */
	public record TransferCommand(UUID targetMemberId, String reason, long version) {

		public TransferCommand {
			reason = reason == null || reason.isBlank() ? null : reason.strip();
		}
	}

	/**
	 * @param userId 사용자 ID(담당자 지정 assigneeUserId에 그대로 쓴다. 6.8A의 memberId인 연결 ID와 다르다)
	 * @param me     요청자 본인이면 true
	 */
	public record DirectoryEntry(UUID userId, String name, CompanyRole companyRole, boolean me) {
	}

	/**
	 * 회원 한 명(관리자에게만 보인다).
	 *
	 * @param memberId 140 연결 ID. 관리자 이전·내보내기 대상 지정에 쓴다
	 * @param version  관리자 이전·내보내기 요청의 version에 그대로 넣는다
	 */
	public record MemberView(UUID memberId, String name, String email, CompanyRole companyRole, Instant joinedAt,
							 boolean domainVerified, long version) {

		static MemberView of(ConnectedMember member) {
			return new MemberView(member.memberId(), member.name(), member.email(), member.companyRole(),
				member.joinedAt(), member.domainVerified(), member.version());
		}
	}

	/**
	 * 관리자 이전 결과.
	 *
	 * @param transferId 155 이력 ID
	 */
	public record TransferView(UUID transferId, MemberRef previousAdmin, MemberRef newAdmin, Instant transferredAt) {
	}

	public record MemberRef(UUID memberId, String name) {
	}

	/**
	 * @param restorableUntil 이 시각 전까지 되돌릴 수 있다(내보낸 시각 + 7일)
	 */
	public record Removal(UUID memberId, Instant removedAt, Instant restorableUntil) {
	}

	/**
	 * @param memberId 되돌려 새로 만든 연결 ID
	 */
	public record Restoration(UUID memberId, Instant restoredAt) {

		static Restoration of(MemberEvent restored) {
			return new Restoration(restored.memberId(), restored.occurredAt());
		}
	}

	/**
	 * 내보낸 회원(되돌리기 대상).
	 *
	 * @param memberId   내보낸 연결 ID. 되돌리기 경로에 쓴다
	 * @param restorable 계정이 활성이고 지금 다른 연결이 없으면 true
	 */
	public record RemovedView(UUID memberId, String name, String email, Instant removedAt, Instant restorableUntil,
							  boolean restorable) {

		static RemovedView of(RemovedMember member) {
			return new RemovedView(member.memberId(), member.name(), member.email(), member.removedAt(),
				member.removedAt().plus(RESTORE_WINDOW), member.restorable());
		}
	}
}
