package com.example.board.post.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.example.board.attachment.dto.AttachmentResponse;
import com.example.board.client.MemberClient;
import com.example.board.comment.dto.CommentCreateRequest;
import com.example.board.comment.entity.Comment;
import com.example.board.comment.repository.CommentRepository;
import com.example.board.comment.service.CommentService;
import com.example.board.global.error.BusinessException;
import com.example.board.global.error.ErrorCode;
import com.example.board.global.security.LoginMember;
import com.example.board.post.dto.PostCreateRequest;
import com.example.board.post.dto.PostDetailResponse;
import com.example.board.post.dto.PostResponse;
import com.example.board.post.dto.PostUpdateRequest;
import com.example.board.post.entity.Post;
import com.example.board.post.entity.PostCategory;
import com.example.board.post.repository.PostRepository;
import com.example.board.post.support.PostViewCleanup;
import com.example.board.post.support.ViewerKeyFactory;
import com.example.board.support.PhysicalCommitRecorder;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import java.util.function.ToIntBiFunction;
import javax.sql.DataSource;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * sp-docs/plan/phase1.md §6 B-05 의 "검증" 표 중 저장·조회 쪽을 테스트로 옮긴 것이다. HTTP
 * 상태·응답 본문·인가·입력 검증은 {@link com.example.board.post.controller.PostControllerTest}
 * 가 본다.
 *
 * <p>정본은 sp-docs/requirements/board.md §3 §3.0 (작성자 스냅샷의 취득 경로),
 * sp-docs/api-contract.md §4.2 §4.3 §5.1, sp-docs/architecture.md §5 (트랜잭션 안의 원격 호출
 * 금지) 다.
 *
 * <p><b>{@link MemberClient} 를 목으로 바꾼다.</b> member 응답과 {@code S001}·{@code S002} 의
 * 대응은 B-04 의 {@code MemberClientTest} 가 스텁 서버로 이미 덮었고, 여기서 볼 것은 그 결과를
 * 받은 <b>board 쪽</b>이다 — 조회 키가 무엇인지, 호출이 트랜잭션 밖인지, 실패했을 때 행이
 * 남는지. 실패를 HTTP 응답으로 끝까지 끌고 가는 쪽은 {@code PostControllerTest} 가 실제
 * {@code MemberClient} 와 스텁 서버로 본다.
 *
 * <p>리포지터리는 스텁으로 바꾸지 않고 H2 를 그대로 쓴다. "글이 저장되지 않는다" 와 조회수가
 * 올랐는지는 저장된 행을 봐야 확인된다.
 *
 * <p>픽스처의 {@code writerId} 는 작성·조회(B-05)가 501~519, 수정·삭제(B-07)가 701~729,
 * B-11 의 중첩 클래스({@link 조회수_증가의_모양과_동시성})가 931~939 를 쓴다. 같은 JVM 의 모든
 * 테스트가 하나의 H2 DB 를 보므로 (sp-docs/tech-stack.md §5.3) 이미 쓰이는 대역(201~210,
 * 301~317, 401~402, {@code PostControllerTest} 의 521~539·741~759,
 * {@code PostQueryRepositoryTest} 의 601~619, {@code CommentServiceTest} 의 801~829·901~929)과
 * 겹치지 않게 둔다. 이 클래스는 트랜잭션 롤백에 기대지 않고 — 작성 경로가 스스로 커밋한다 —
 * {@code @AfterEach} 가 자기 대역을 지운다.
 * <b>테이블 전체를 지우지 않는다</b> — 다른 클래스의 픽스처를 없애면 그쪽이 간헐 실패한다.
 *
 * <p>B-18 의 중첩 클래스({@link 수정_삭제와_집계_끼워넣기})는 981~989 를 쓴다. 위 목록에 없는
 * 대역도 이미 쓰이고 있어(예: {@code CommentServiceTest} 의 971~979), 2026-11-13 에 테스트 소스
 * 전체에서 981~989 를 찾아 쓰는 곳이 없는 것을 확인하고 골랐다.
 *
 * <p>B-19 의 카테고리 수정 테스트는 수정·삭제 대역 안의 724~726 을 쓰고 그 대역의
 * {@code @AfterEach} 가 지운다. 2026-11-13 에 테스트 소스 전체에서 724~726 을 쓰는 곳이 없는
 * 것을 확인하고 골랐다.
 *
 * <p>B-40 의 중첩 클래스({@link 수정_삭제의_조건부_쓰기})는 1391~1399 를 쓰고 그 클래스의
 * {@code @AfterEach} 가 지운다. 고른 날과 까닭은 그 클래스의 주석에 있다.
 *
 * <p>B-43 의 중첩 클래스({@link 조회수_판정_중의_글_삭제})는 1511~1519 를 쓰고 그 클래스의
 * {@code @AfterEach} 가 지운다. 고른 날과 까닭은 그 클래스의 주석에 있다.
 */
@SpringBootTest
@ActiveProfiles("test")
class PostServiceTest {

	private static final long WRITER_ID = 501L;

	/** member 의 내부 API 가 돌려주는 닉네임. 스냅샷에 저장될 유일한 출처다 (§3 규칙 2). */
	private static final String MEMBER_NICKNAME = "member가준닉네임";

	/** sp-docs/api-contract.md §6 의 {@code role} claim 값. */
	private static final String ROLE_USER = "USER";

	private static final String ROLE_ADMIN = "ADMIN";

	/**
	 * 상세 조회의 접속 주소. 비로그인 조회자의 판정 키가 이 값의 HMAC 이다
	 * (sp-docs/requirements/board.md §9.1). 문서용 대역(TEST-NET-1)의 주소다.
	 */
	private static final String REMOTE_ADDR = "192.0.2.1";

	@Autowired
	private PostService postService;

	@Autowired
	private PostRepository postRepository;

	@Autowired
	private CommentRepository commentRepository;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	@MockitoBean
	private MemberClient memberClient;

	/**
	 * 판정 행의 정리 작업을 대역으로 바꾼다 — 중첩 클래스도 이 대역을 상속하므로, 이 클래스와 중첩 클래스의 컨텍스트에서는
	 * 정리가 판정 행을 지우지 않는다. B-43 의 중첩 클래스({@link 조회수_판정_중의_글_삭제})가 이 대역을 전제한다 — 실제 시계로
	 * 창이 지난 판정 행을 두므로 정리가 그 행을 지울 수 있다. 그 클래스가 아니라 여기 두는 까닭은 그 클래스의 주석에 있다.
	 * 정리 작업 자체(지우는 행·등록된 주기·삭제의 예외)는 {@code PostViewCleanupTest} 가 본다.
	 */
	@MockitoBean
	private PostViewCleanup postViewCleanup;

	@AfterEach
	void 픽스처_정리() {
		// comment.post_id 에 FK 가 있으므로 (fk_comment_post_id) 댓글을 먼저 지운다
		this.jdbcTemplate.update("DELETE FROM comment WHERE post_id IN "
				+ "(SELECT id FROM post WHERE writer_id BETWEEN 701 AND 729)");
		// post_view.post_id 에는 FK 가 없어 글을 지워도 판정 행이 남는다 — 글보다 먼저 지운다
		this.jdbcTemplate.update("DELETE FROM post_view WHERE post_id IN "
				+ "(SELECT id FROM post WHERE writer_id BETWEEN 501 AND 519)");
		this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 501 AND 519");
		this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 701 AND 729");
	}

	// --- 작성 (P-01, sp-docs/requirements/board.md §3) ---

	@Test
	@DisplayName("정상 작성이면 행이 저장되고 스냅샷·기본값이 들어간다")
	void 정상_작성() {
		given(this.memberClient.findActiveNickname(WRITER_ID)).willReturn(MEMBER_NICKNAME);

		PostDetailResponse created = this.postService.create(
				user(WRITER_ID), new PostCreateRequest("첫 글", "첫 글 본문", null));

		Post saved = this.postRepository.findById(created.id()).orElseThrow();
		assertThat(saved.getTitle()).isEqualTo("첫 글");
		assertThat(saved.getContent()).isEqualTo("첫 글 본문");
		assertThat(saved.getViewCount()).isZero();
		assertThat(saved.getCommentCount()).isZero();
		assertThat(saved.isDeleted()).isFalse();
		assertThat(saved.getCreatedAt()).isNotNull();
	}

	/**
	 * {@code writer_id} 는 검증된 JWT 의 {@code sub} 에서만 온다 (§3 규칙 1). 서비스에 그 값이
	 * 파라미터로 들어오고 요청 본문에는 자리가 없다 — 본문에 {@code writerId} 를 실었을 때
	 * 무시되는 것은 {@code PostControllerTest} 가 본다.
	 */
	@Test
	@DisplayName("저장된 writer_id 는 전달된 accountId(JWT sub)다")
	void 저장된_writer_id_는_sub_다() {
		given(this.memberClient.findActiveNickname(WRITER_ID)).willReturn(MEMBER_NICKNAME);

		PostDetailResponse created = this.postService.create(
				user(WRITER_ID), new PostCreateRequest("작성자 확인", "본문", null));

		assertThat(this.postRepository.findById(created.id()).orElseThrow().getWriterId())
				.isEqualTo(WRITER_ID);
		assertThat(created.writerId()).isEqualTo(WRITER_ID);
	}

	/**
	 * {@code writer_nickname} 은 내부 API 응답에서만 온다 (§3 규칙 2). JWT Claim 에
	 * {@code nickname} 이 없으므로 다른 취득 경로가 없다 (sp-docs/adr/0012 §3).
	 */
	@Test
	@DisplayName("저장된 writer_nickname 은 MemberClient 응답값이다")
	void 저장된_닉네임은_member_응답값이다() {
		given(this.memberClient.findActiveNickname(WRITER_ID)).willReturn(MEMBER_NICKNAME);

		PostDetailResponse created = this.postService.create(
				user(WRITER_ID), new PostCreateRequest("닉네임 확인", "본문", null));

		assertThat(this.postRepository.findById(created.id()).orElseThrow().getWriterNickname())
				.isEqualTo(MEMBER_NICKNAME);
		assertThat(created.writerNickname()).isEqualTo(MEMBER_NICKNAME);
	}

	/** <b>조회 키도 JWT 의 {@code sub} 다</b> (§3 규칙 3). 다른 값으로 조회하지 않는다. */
	@Test
	@DisplayName("MemberClient 조회 키는 전달된 accountId 하나뿐이다")
	void 조회_키는_sub_다() {
		given(this.memberClient.findActiveNickname(WRITER_ID)).willReturn(MEMBER_NICKNAME);

		this.postService.create(user(WRITER_ID), new PostCreateRequest("조회 키", "본문", null));

		verify(this.memberClient).findActiveNickname(WRITER_ID);
		verify(this.memberClient, never()).findActiveNickname(999L);
	}

	/**
	 * <b>원격 호출이 DB 트랜잭션 밖에서 일어난다</b> (sp-docs/architecture.md §5,
	 * sp-docs/requirements/board.md §3 규칙 8).
	 *
	 * <p><b>행위가 아니라 경계를 관측한다</b> (sp-docs/process/review-policy.md §4.1). 호출된
	 * 스레드에서 실제 트랜잭션이 활성인지를 호출 시점에 읽는다 — 호출을 트랜잭션 안으로 옮기는
	 * 변이에서 그 값이 {@code true} 가 되어 이 단언이 빨개진다. 저장된 행만 보는 단언으로는
	 * 호출 위치를 가를 수 없다: 트랜잭션 안에서 호출해도 행은 똑같이 저장된다.
	 *
	 * <p><b>"호출됐다" 를 함께 단언한다.</b> 기록을 {@code null} 로 두고 시작하므로, 호출이
	 * 아예 없어지면 {@code isNotNull()} 이 터진다 — 그러지 않으면 호출을 지우는 변이에서도
	 * "활성 아님" 이 통과해 단언이 반증 불가능해진다.
	 *
	 * <p>이 테스트는 {@code @Transactional} 을 달지 않는다. 달면 테스트가 연 트랜잭션이 이미
	 * 활성이어서 관측값이 구현과 무관하게 {@code true} 가 된다.
	 */
	@Test
	@DisplayName("MemberClient 호출 시점에 DB 트랜잭션이 활성이 아니다 (조회 -> BEGIN 순서)")
	void 원격_호출은_트랜잭션_시작_전이다() {
		AtomicReference<Boolean> transactionActiveAtCall = new AtomicReference<>();
		willAnswer(invocation -> {
			transactionActiveAtCall.set(TransactionSynchronizationManager.isActualTransactionActive());
			return MEMBER_NICKNAME;
		}).given(this.memberClient).findActiveNickname(WRITER_ID);

		this.postService.create(user(WRITER_ID), new PostCreateRequest("순서", "본문", null));

		assertThat(transactionActiveAtCall.get())
				.as("MemberClient 가 호출되지 않았다면 이 단언은 아무것도 보지 못한다")
				.isNotNull()
				.as("원격 호출이 트랜잭션 안에 있으면 DB 커넥션이 member 의 지연만큼 점유된다 "
						+ "(sp-docs/architecture.md §5)")
				.isFalse();
	}

	// --- 생성 실패 (sp-docs/api-contract.md §5.1, requirements/board.md §3.0) ---

	/**
	 * {@code S002} 를 다시 감싸지 않는다. {@code MemberClient} 가 낸 그대로 올라가고
	 * {@code GlobalExceptionHandler} 가 403 으로 바꾼다 (sp-docs/api-contract.md §8.3).
	 */
	@Test
	@DisplayName("프로필이 없거나 탈퇴면 S002 가 그대로 올라가고 행이 저장되지 않는다")
	void S002_면_저장되지_않는다() {
		willThrow(new BusinessException(ErrorCode.PROFILE_REQUIRED))
				.given(this.memberClient).findActiveNickname(WRITER_ID);

		assertThatThrownBy(() -> this.postService.create(
				user(WRITER_ID), new PostCreateRequest("거부될 글", "본문", null)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.PROFILE_REQUIRED);

		assertThat(rowCount(WRITER_ID)).isZero();
	}

	@Test
	@DisplayName("member 호출이 실패하면 S001 이 그대로 올라가고 행이 저장되지 않는다")
	void S001_면_저장되지_않는다() {
		willThrow(new BusinessException(ErrorCode.EXTERNAL_SERVICE_ERROR))
				.given(this.memberClient).findActiveNickname(WRITER_ID);

		assertThatThrownBy(() -> this.postService.create(
				user(WRITER_ID), new PostCreateRequest("거부될 글", "본문", null)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.EXTERNAL_SERVICE_ERROR);

		assertThat(rowCount(WRITER_ID)).isZero();
	}

	// --- 상세 조회 (P-04, P-05) ---

	/**
	 * <b>조회 경로는 {@code MemberClient} 를 호출하지 않는다</b> (sp-docs/api-contract.md §4.2,
	 * sp-docs/architecture.md §5). 작성자 표시는 게시글에 복제된 스냅샷으로 끝난다 — 그것이
	 * 스냅샷의 목적이다 (sp-docs/adr/0003).
	 */
	@Test
	@DisplayName("상세 조회는 스냅샷을 그대로 돌려주고 MemberClient 를 호출하지 않는다")
	void 상세_조회는_member_를_호출하지_않는다() {
		Post post = savedPost(502L, "저장된닉네임", "상세 대상", "상세 본문");

		PostDetailResponse detail = this.postService.getDetail(post.getId(), null, REMOTE_ADDR);

		assertThat(detail.id()).isEqualTo(post.getId());
		assertThat(detail.title()).isEqualTo("상세 대상");
		assertThat(detail.content()).isEqualTo("상세 본문");
		assertThat(detail.writerId()).isEqualTo(502L);
		assertThat(detail.writerNickname()).isEqualTo("저장된닉네임");
		verifyNoInteractions(this.memberClient);
	}

	/**
	 * <b>같은 조회자는 한 번, 서로 다른 조회자는 각각 센다</b> (sp-docs/requirements/board.md §9.2).
	 * 1차의 이 테스트는 상세 조회 2회에 2 를 기대했다 — 그 시점의 계약이다 (sp-docs/api-contract.md
	 * §4.8 의 블록인용).
	 *
	 * <p>같은 주소의 비로그인 조회 둘 뒤에 로그인 조회를 둔다. 주소가 같아도 판정 키가 다르다 —
	 * 로그인 전·후는 두 조회자다 (§9.2).
	 */
	@Test
	@DisplayName("같은 조회자의 재조회는 세지 않고 다른 조회자의 조회는 센다")
	void 같은_조회자는_한_번_다른_조회자는_각각_센다() {
		Post post = savedPost(503L, "조회수작성자", "조회수", "본문");

		this.postService.getDetail(post.getId(), null, REMOTE_ADDR);
		this.postService.getDetail(post.getId(), null, REMOTE_ADDR);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getViewCount())
				.as("같은 주소의 비로그인 재조회는 24시간 안이라 세지 않는다")
				.isEqualTo(1L);

		this.postService.getDetail(post.getId(), user(509L), REMOTE_ADDR);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getViewCount())
				.as("로그인한 조회자는 다른 판정 키라 센다")
				.isEqualTo(2L);
	}

	/** 응답에도 증가된 값이 실린다 — 저장만 하고 돌려주는 값이 옛 값이면 클라이언트가 못 본다. */
	@Test
	@DisplayName("집계된 조회의 응답 viewCount 는 증가 후 값이다")
	void 응답의_조회수는_증가_후_값이다() {
		Post post = savedPost(504L, "조회수작성자", "조회수 응답", "본문");

		assertThat(this.postService.getDetail(post.getId(), null, REMOTE_ADDR).viewCount()).isEqualTo(1L);
	}

	@Test
	@DisplayName("없는 id 는 P001 이다")
	void 없는_id_는_P001() {
		assertThatThrownBy(() -> this.postService.getDetail(987654321L, null, REMOTE_ADDR))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.POST_NOT_FOUND);
	}

	/**
	 * 삭제된 게시글은 없는 것으로 본다 (sp-docs/requirements/board.md §5 규칙 1). 판정은
	 * {@code PostReader} 가 하고 서비스는 {@code deleted} 조건을 다시 쓰지 않는다.
	 */
	@Test
	@DisplayName("삭제된 게시글은 P001 이고 조회수도 늘지 않는다")
	void 삭제된_게시글은_P001() {
		Post post = savedPost(505L, "삭제된글작성자", "삭제된 글", "본문");
		post.softDelete();
		this.postRepository.saveAndFlush(post);

		assertThatThrownBy(() -> this.postService.getDetail(post.getId(), null, REMOTE_ADDR))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.POST_NOT_FOUND);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getViewCount()).isZero();
	}

	/** 조회 경로 전체에서 {@code MemberClient} 를 쓰지 않는다 — 실패 경로도 그렇다. */
	@Test
	@DisplayName("조회 실패 경로도 MemberClient 를 호출하지 않는다")
	void 조회_실패_경로도_member_를_호출하지_않는다() {
		assertThatThrownBy(() -> this.postService.getDetail(987654322L, null, REMOTE_ADDR))
				.isInstanceOf(BusinessException.class);

		verify(this.memberClient, never()).findActiveNickname(anyLong());
	}

	// --- 목록 항목의 모양 (sp-docs/api-contract.md §4.3 §9.3) ---

	/**
	 * {@link PostResponse} 의 키 집합이 §4.3 의 <b>목록 줄과 정확히 같다</b> (§9.3 의 예시).
	 *
	 * <p>이 모양은 B-06(목록)·B-09(내가 쓴 글)이 함께 쓴다 (§4.3). 그 두 항목이 생기기 전에
	 * 어긋나면 모양이 바뀐 채로 두 엔드포인트가 올라가므로 여기서 핀한다. <b>{@code content}
	 * 가 없다</b> — 본문이 10,000자까지 허용되므로 한 페이지 50건이면 500,000자가 된다.
	 *
	 * <p><b>{@code category}·{@code likeCount} 는 B-19 가 더했다.</b> 2026-11-11 {@code D-18} 이
	 * 계약에 더한 키이고, 그 전의 이 단언은 두 키가 없던 1차 계약이었다 (§4.3 의 블록인용).
	 *
	 * <p>기대값은 <b>리터럴</b>이다. DTO 의 레코드 컴포넌트에서 뽑으면 필드가 늘거나 줄 때
	 * 기대값이 함께 움직여 단언이 아무것도 보지 못한다.
	 */
	@Test
	@DisplayName("목록 항목(PostResponse) 키는 §4.3 의 목록 줄과 같고 content·deleted·updatedAt 이 없다")
	void 목록_항목_키_집합() throws Exception {
		Post post = savedPost(506L, "목록작성자", "목록 항목", "본문");

		Map<String, Object> serialized = this.objectMapper.readValue(
				this.objectMapper.writeValueAsString(PostResponse.from(post)),
				new TypeReference<Map<String, Object>>() { });

		assertThat(serialized.keySet()).isEqualTo(Set.of(
				"id", "title", "category", "writerId", "writerNickname",
				"viewCount", "commentCount", "likeCount", "createdAt"));
	}

	// --- 수정 (P-06, sp-docs/security.md §5.2) ---

	/**
	 * B-07 검증표 "본인 글 수정 → 200, 반영됨" 중 <b>반영됨</b> 쪽이다. HTTP 상태와 응답
	 * 모양은 {@code PostControllerTest} 가 본다.
	 */
	@Test
	@DisplayName("본인 글 수정이면 제목·내용이 바뀐다")
	void 본인_글_수정이_반영된다() {
		Post post = savedPost(701L, "작성자닉네임", "원래 제목", "원래 본문");

		PostDetailResponse updated = this.postService.update(
				post.getId(), user(701L), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

		assertThat(updated.title()).isEqualTo("바뀐 제목");
		assertThat(updated.content()).isEqualTo("바뀐 본문");

		Post saved = this.postRepository.findById(post.getId()).orElseThrow();
		assertThat(saved.getTitle()).isEqualTo("바뀐 제목");
		assertThat(saved.getContent()).isEqualTo("바뀐 본문");
	}

	/**
	 * 검증표 "수정 후 {@code writer_id} → 변경 없음". <b>{@link #수정_후_닉네임은_그대로다()} 와
	 * 한 테스트로 합치지 않는다</b> — 검증표가 두 행으로 적었고, 둘은 취득 경로가 다른 값이다
	 * ({@code writer_id} 는 JWT Claim, {@code writer_nickname} 은 member 의 내부 API —
	 * sp-docs/requirements/board.md §3 규칙 1·2).
	 *
	 * <p><b>"반영됨" 을 함께 단언한다.</b> {@code update} 가 아무것도 하지 않는 변이에서도
	 * {@code writer_id} 는 그대로이므로, 수정이 실제로 일어났는지를 보지 않으면 이 단언이 그
	 * 변이를 통과시킨다.
	 */
	@Test
	@DisplayName("수정해도 writer_id 는 그대로다")
	void 수정_후_writer_id_는_그대로다() {
		Post post = savedPost(702L, "작성자닉네임", "원래 제목", "원래 본문");

		this.postService.update(
				post.getId(), user(702L), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

		Post saved = this.postRepository.findById(post.getId()).orElseThrow();
		assertThat(saved.getTitle())
				.as("수정이 일어나지 않았다면 아래 단언은 아무것도 보지 못한다")
				.isEqualTo("바뀐 제목");
		assertThat(saved.getWriterId())
				.as("수정 시 작성자 스냅샷을 갱신하지 않는다 "
						+ "(sp-docs/requirements/board.md §3 규칙 7)")
				.isEqualTo(702L);
	}

	/** 검증표 "수정 후 {@code writer_nickname} → 변경 없음". 위와 별개의 행이다. */
	@Test
	@DisplayName("수정해도 writer_nickname 은 그대로다")
	void 수정_후_닉네임은_그대로다() {
		Post post = savedPost(703L, "작성당시닉네임", "원래 제목", "원래 본문");

		this.postService.update(
				post.getId(), user(703L), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

		Post saved = this.postRepository.findById(post.getId()).orElseThrow();
		assertThat(saved.getContent())
				.as("수정이 일어나지 않았다면 아래 단언은 아무것도 보지 못한다")
				.isEqualTo("바뀐 본문");
		assertThat(saved.getWriterNickname())
				.as("닉네임 변경이 과거 글에 반영되지 않는 것은 의도된 동작이다 (sp-docs/adr/0003)")
				.isEqualTo("작성당시닉네임");
	}

	/**
	 * 검증표 "타인 글 수정 → 403 {@code P002}". <b>이 테스트가 소유자 검증의 위치를 고정한다</b>
	 * — 서비스를 직접 불러 {@code P002} 가 나오므로 판정이 Controller 나 Security 설정이 아니라
	 * Service 계층에 있다 (sp-docs/security.md §5.1,
	 * sp-docs/requirements/board.md §5 규칙 5).
	 */
	@Test
	@DisplayName("타인 글 수정은 P002 이고 내용이 바뀌지 않는다")
	void 타인_글_수정은_P002() {
		Post post = savedPost(704L, "작성자닉네임", "원래 제목", "원래 본문");

		assertThatThrownBy(() -> this.postService.update(
				post.getId(), user(705L), new PostUpdateRequest("탈취 제목", "탈취 본문", null)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.POST_FORBIDDEN);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getTitle())
				.isEqualTo("원래 제목");
	}

	/**
	 * 검증표 "ADMIN 이 타인 글 수정 → 403 {@code P002}". <b>삭제와 권한이 다르다</b> — ADMIN 은
	 * 삭제만 할 수 있다 (sp-docs/security.md §5.2,
	 * sp-docs/requirements/board.md §5 규칙 6). 타인 글의 내용 변조를 막기 위한 것이고,
	 * 부적절 게시물은 삭제(블라인드)로만 처리한다.
	 */
	@Test
	@DisplayName("ADMIN 도 타인 글을 수정할 수 없다 — P002")
	void ADMIN_도_타인_글을_수정할_수_없다() {
		Post post = savedPost(706L, "작성자닉네임", "원래 제목", "원래 본문");

		assertThatThrownBy(() -> this.postService.update(
				post.getId(), admin(707L), new PostUpdateRequest("관리자 수정", "관리자 본문", null)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.POST_FORBIDDEN);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getTitle())
				.isEqualTo("원래 제목");
	}

	/** 검증표 "없는 글 수정 → 404 {@code P001}". 판정은 {@code PostReader} 가 한다. */
	@Test
	@DisplayName("없는 글 수정은 P001 이다")
	void 없는_글_수정은_P001() {
		assertThatThrownBy(() -> this.postService.update(
				987654323L, user(708L), new PostUpdateRequest("제목", "본문", null)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.POST_NOT_FOUND);
	}

	/**
	 * 검증표 <b>"타인의 삭제된 글 수정 → 404 {@code P001}. 403 {@code P002} 가 아니다"</b>
	 * (sp-docs/api-contract.md §4.4). <b>없는 글이 먼저다</b> — 조회를 권한 판정보다 앞에
	 * 둔다. 삭제 경로는 {@link #타인의_삭제된_글_삭제는_P001()} 이 본다.
	 *
	 * <p><b>삭제된 글을 타인이 수정하는 경우로 만든다.</b> 행이 아예 없는 id 로는 선후가
	 * 관측되지 않는다 — 비교할 {@code writer_id} 가 없으므로 권한 판정을 앞에 둔 구현도 404
	 * 밖에 낼 수 없다. 행이 남아 있고 보이지만 않는 상태에서만 두 순서가 서로 다른 답을
	 * 낸다: 조회가 먼저면 404 {@code P001}, 권한이 먼저면 403 {@code P002} 다.
	 *
	 * <p><b>{@link #없는_글_수정은_P001()} 과 같은 결함을 보는 것이 아니다.</b> 그쪽은
	 * "행이 없으면 404" 이고 {@code PostReader} 의 {@code orElseThrow} 를 겨눈다 — 호출자가
	 * 작성자인지와 무관하게 성립한다. 이쪽은 <b>두 판정의 순서</b>를 겨누고, {@code deleted}
	 * 판정을 권한 판정 뒤로 옮기는 변이에서만 빨개진다. 그 변이에서 저쪽은 녹색으로 남는
	 * 것을 실측했다.
	 *
	 * <p>{@code ErrorCode.POST_NOT_FOUND} 가 404 와 {@code P001} 을 함께 들고 있고 그 대응은
	 * {@code ErrorCodeTest} 가 핀하므로, 여기서는 코드만 단언하면 HTTP 답까지 정해진다.
	 *
	 * <p><b>정보 노출이 아니다.</b> {@code GET /posts/{id}} 가 비로그인에 열려 있어 존재
	 * 여부는 이미 공개 정보다 (§4.2 §4.4). 비공개 자원이라면 반대가 맞고, 1차의 board 에는
	 * 그런 자원이 없다.
	 */
	@Test
	@DisplayName("타인의 삭제된 글을 수정하면 P001 이다 — P002 가 아니다")
	void 타인의_삭제된_글_수정은_P001() {
		Post post = savedPost(720L, "작성자닉네임", "삭제된 남의 글", "본문");
		post.softDelete();
		this.postRepository.saveAndFlush(post);

		assertThatThrownBy(() -> this.postService.update(
				post.getId(), user(721L), new PostUpdateRequest("탈취 제목", "탈취 본문", null)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.as("없는 글이 먼저다 — 조회를 권한 판정보다 앞에 둔다 "
						+ "(sp-docs/api-contract.md §4.4)")
				.isEqualTo(ErrorCode.POST_NOT_FOUND);
	}

	// --- 삭제 (P-07, sp-docs/requirements/board.md §5 규칙 3) ---

	/**
	 * 검증표 "본인 글 삭제 → 204, {@code deleted = true}, 행 존재". 상태 코드는
	 * {@code PostControllerTest} 가 보고, 여기서는 <b>Soft Delete 라서 행이 남는 것</b>을 본다
	 * ({@code PostRepository.softDeleteIfActive} 의 조건부 UPDATE — 2026-12-09 B-40 전에는
	 * {@code Post.softDelete()}).
	 */
	@Test
	@DisplayName("본인 글 삭제는 deleted = true 이고 행이 남는다")
	void 본인_글_삭제는_soft_delete_다() {
		Post post = savedPost(709L, "작성자닉네임", "삭제될 글", "본문");

		this.postService.delete(post.getId(), user(709L));

		assertThat(this.postRepository.findById(post.getId()))
				.as("Soft Delete 다 — 행이 사라지면 \"삭제된 댓글입니다\" 표시의 근거도 사라진다")
				.isPresent()
				.get()
				.extracting(Post::isDeleted)
				.isEqualTo(true);
	}

	/** 검증표 "ADMIN 이 타인 글 삭제 → 204". 수정과 달리 허용된다 (sp-docs/security.md §5.2). */
	@Test
	@DisplayName("ADMIN 은 타인 글을 삭제할 수 있다")
	void ADMIN_은_타인_글을_삭제할_수_있다() {
		Post post = savedPost(710L, "작성자닉네임", "관리자가 지울 글", "본문");

		this.postService.delete(post.getId(), admin(711L));

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().isDeleted()).isTrue();
	}

	/** 검증표 "타인(일반)이 삭제 → 403 {@code P002}". */
	@Test
	@DisplayName("타인(일반 USER)의 삭제는 P002 이고 글이 남는다")
	void 타인_일반_사용자의_삭제는_P002() {
		Post post = savedPost(712L, "작성자닉네임", "남의 글", "본문");

		assertThatThrownBy(() -> this.postService.delete(post.getId(), user(713L)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.POST_FORBIDDEN);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().isDeleted()).isFalse();
	}

	/**
	 * 검증표 <b>"타인의 삭제된 글 삭제 → 404 {@code P001}"</b>. §4.4 는 수정과 <b>삭제</b>를
	 * 함께 못박는다 (sp-docs/api-contract.md §4.4) — {@link #타인의_삭제된_글_수정은_P001()}
	 * 과 같은 규칙이고 경로만 다르다.
	 *
	 * <p><b>이 한 행이 변이 둘을 함께 잡는다</b>(실측). 둘 다 이 테스트가 없으면 199개 전부를
	 * 통과한다 — B-07 리뷰가 그것을 측정해 검증표에 행을 추가했다.
	 *
	 * <table border="1">
	 * <caption>이 테스트가 잡는 변이 (실측)</caption>
	 * <tr><th>변이</th><th>관측값</th></tr>
	 * <tr><td>권한 판정을 {@code deleted} 판정보다 앞으로 (조회를
	 * {@code findById} 로 바꾸고 삭제 여부를 뒤에서 본다)</td>
	 * <td>{@code POST_FORBIDDEN} — 403 이 된다</td></tr>
	 * <tr><td>없는·삭제된 글에 조용히 성공 (예외를 던지지 않고 빠져나간다)</td>
	 * <td>예외가 아예 나지 않는다 — HTTP 로는 <b>204</b> 다</td></tr>
	 * </table>
	 *
	 * <p><b>호출자를 일반 {@code USER} 로 둔다.</b> ADMIN 이면 순서를 뒤집은 변이에서도 권한
	 * 판정을 통과해 {@code P001} 이 나오므로 그 변이가 보이지 않는다 — 삭제는 ADMIN 에게
	 * 열려 있기 때문이다 (sp-docs/security.md §5.2).
	 *
	 * <p>수정 쪽과 같은 이유로 <b>삭제된 행</b>을 쓴다. 행이 아예 없는 id 로는 선후가
	 * 관측되지 않는다 — 비교할 {@code writer_id} 가 없다.
	 */
	@Test
	@DisplayName("타인의 삭제된 글을 삭제하면 P001 이다 — P002 도 아니고 조용한 성공도 아니다")
	void 타인의_삭제된_글_삭제는_P001() {
		Post post = savedPost(722L, "작성자닉네임", "삭제된 남의 글", "본문");
		post.softDelete();
		this.postRepository.saveAndFlush(post);

		assertThatThrownBy(() -> this.postService.delete(post.getId(), user(723L)))
				.as("조용히 성공하면 없는 글에 204 가 나간다")
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.as("없는 글이 먼저다 — 조회를 권한 판정보다 앞에 둔다 "
						+ "(sp-docs/api-contract.md §4.4)")
				.isEqualTo(ErrorCode.POST_NOT_FOUND);
	}

	/**
	 * 검증표 "게시글 삭제 후 하위 댓글 → 전부 {@code deleted = true}"
	 * (sp-docs/requirements/board.md §5 규칙 3).
	 *
	 * <p><b>{@code comment_count} 는 그대로다</b> (sp-docs/domain-model.md §5 의 표 셋째 줄) —
	 * 감소시키는 변이를 이 단언이 잡는다. 다른 게시글의 댓글은 건드리지 않는 것도 함께 본다:
	 * {@code where c.post.id = :postId} 를 빼는 변이가 거기서 빨개진다.
	 */
	@Test
	@DisplayName("게시글 삭제 시 하위 댓글이 전부 deleted = true 가 되고 comment_count 는 그대로다")
	void 삭제_시_하위_댓글도_deleted_가_된다() {
		Post target = savedPost(714L, "작성자닉네임", "삭제될 글", "본문");
		savedComment(target, 715L, "댓글1");
		savedComment(target, 716L, "댓글2");
		target.increaseCommentCount();
		target.increaseCommentCount();
		this.postRepository.saveAndFlush(target);

		Post other = savedPost(717L, "다른작성자", "남는 글", "본문");
		savedComment(other, 715L, "남는 댓글");

		this.postService.delete(target.getId(), user(714L));

		assertThat(활성_댓글_수(target.getId()))
				.as("하위 댓글이 전부 deleted = true 가 된다 "
						+ "(sp-docs/requirements/board.md §5 규칙 3)")
				.isZero();
		assertThat(this.postRepository.findById(target.getId()).orElseThrow().getCommentCount())
				.as("게시글 삭제에서는 comment_count 를 그대로 둔다 (sp-docs/domain-model.md §5)")
				.isEqualTo(2);
		assertThat(활성_댓글_수(other.getId()))
				.as("다른 게시글의 댓글은 건드리지 않는다")
				.isEqualTo(1);
	}

	/**
	 * <b>수정·삭제 경로는 {@code MemberClient} 를 호출하지 않는다</b>
	 * (sp-docs/api-contract.md §4.2, sp-docs/requirements/board.md §7). 수정 시 스냅샷을
	 * 갱신하지 않으므로 닉네임을 다시 얻을 이유가 없고, 활성 프로필은 생성에만 필요하다
	 * (§5 규칙 8). 그래서 <b>member 장애가 수정·삭제를 막지 않는다.</b>
	 */
	@Test
	@DisplayName("수정·삭제는 MemberClient 를 호출하지 않는다")
	void 수정과_삭제는_member_를_호출하지_않는다() {
		Post post = savedPost(718L, "작성자닉네임", "원래 제목", "원래 본문");

		this.postService.update(
				post.getId(), user(718L), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));
		this.postService.delete(post.getId(), user(718L));

		verifyNoInteractions(this.memberClient);
	}

	// --- 카테고리 수정 (P-11, sp-docs/requirements/board.md §8, sp-docs/api-contract.md §4.4) ---
	//
	// sp-docs/plan/phase2-board.md B-19 검증표의 수정 행이다. 작성의 P003 과 member 호출 횟수,
	// 잘못된 값(C001·C002)은 PostControllerTest 가 실제 MemberClient 와 스텁 서버로 보고, 목록
	// 필터는 PostControllerTest 와 PostQueryRepositoryTest 가 본다. ErrorCode 가 상태와 코드를
	// 함께 들고 그 대응을 ErrorCodeTest 가 핀하므로, 여기서는 코드만 단언하면 HTTP 답까지
	// 정해진다.

	/**
	 * B-19 검증표 "USER 가 자기 {@code FREE} 글을 {@code NOTICE} 로 → 403 {@code P003}, 카테고리
	 * 불변". 자기 글이라 {@code P002} 를 지나고, 공지로 바꾸는 수정이라 {@code P003} 이다
	 * (sp-docs/requirements/board.md §8).
	 *
	 * <p>공지와 무관한 변경은 USER 도 할 수 있다 — 그 반대 조합은
	 * {@link #USER_가_공지와_무관하게_바꾸면_반영된다()} 다.
	 */
	@Test
	@DisplayName("USER 가 자기 FREE 글을 NOTICE 로 바꾸면 P003 이고 카테고리가 그대로다")
	void USER_가_자기_글을_공지로_바꾸면_P003() {
		Post post = savedPost(724L, PostCategory.FREE);

		assertThatThrownBy(() -> this.postService.update(post.getId(), user(724L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", PostCategory.NOTICE)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.NOTICE_FORBIDDEN);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.FREE);
	}

	/**
	 * B-19 검증표 "USER 의 {@code NOTICE} 글(테스트 데이터)을 그 USER 가 {@code FREE} 로 → 403
	 * {@code P003}". <b>공지에서 빼는 것도 공지를 다루는 수정이다</b> (§8 의 "공지 권한 — 수정").
	 * USER 가 공지를 가질 수 없으므로 픽스처를 저장소로 직접 만든다.
	 */
	@Test
	@DisplayName("USER 가 자기 NOTICE 글을 FREE 로 바꾸면 P003 이고 카테고리가 그대로다")
	void USER_가_자기_공지를_빼면_P003() {
		Post post = savedPost(724L, PostCategory.NOTICE);

		assertThatThrownBy(() -> this.postService.update(post.getId(), user(724L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", PostCategory.FREE)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.NOTICE_FORBIDDEN);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.NOTICE);
	}

	/**
	 * B-19 검증표 "USER 의 {@code NOTICE} 글을 그 USER 가 {@code category} 생략·같은 값으로 수정
	 * → 200, {@code category} 가 {@code NOTICE} 그대로 — 판정을 거치지 않는다". §8 의 「바뀌지
	 * 않는 수정(생략하거나 같은 값)은 이 판정을 거치지 않는다」 를 두 입력으로 본다.
	 *
	 * <p><b>제목이 바뀐 것을 함께 본다.</b> 거부됐다면 예외가 나므로 수정이 실제로 일어났는지가
	 * "판정을 거치지 않았다" 의 관측이다. {@link #USER_가_자기_공지를_빼면_P003()} 과 픽스처
	 * (USER 자기의 {@code NOTICE} 글)·요청자가 같고 카테고리가 바뀌는지만 다르다.
	 *
	 * <p><b>두 입력이 서로를 대신하지 않는다.</b> 생략을 거르는 검사를 뺀 변이는 {@code null}
	 * 입력만, 같은 값을 거르는 검사를 뺀 변이는 {@code NOTICE} 입력만 빨갛게 했다 (B-19 실측).
	 */
	@ParameterizedTest
	@NullSource
	@EnumSource(value = PostCategory.class, names = "NOTICE")
	@DisplayName("USER 가 자기 NOTICE 글을 카테고리 생략·같은 값으로 수정하면 반영되고 NOTICE 그대로다")
	void 바뀌지_않는_수정은_공지_판정을_거치지_않는다(PostCategory requested) {
		Post post = savedPost(724L, PostCategory.NOTICE);

		PostDetailResponse updated = this.postService.update(post.getId(), user(724L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", requested));

		assertThat(updated.title()).isEqualTo("바뀐 제목");
		assertThat(updated.category()).isEqualTo(PostCategory.NOTICE);
		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.NOTICE);
	}

	/**
	 * B-19 검증표 "USER 가 자기 {@code QNA} 글을 {@code category} 생략으로 수정 → 200,
	 * {@code category: QNA}". 생략은 지금 값을 유지한다 (§8 의 수정 규칙) — 기본값
	 * {@code FREE} 로 되돌리지 않는다.
	 */
	@Test
	@DisplayName("USER 가 자기 QNA 글을 카테고리 생략으로 수정하면 QNA 그대로다")
	void 카테고리를_생략한_수정은_지금_값을_유지한다() {
		Post post = savedPost(724L, PostCategory.QNA);

		PostDetailResponse updated = this.postService.update(post.getId(), user(724L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

		assertThat(updated.category()).isEqualTo(PostCategory.QNA);
		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.QNA);
	}

	/**
	 * 검증표에 없는 행이다 — 완료 기준의 "카테고리가 {@code NOTICE} 로 바뀌거나 {@code NOTICE}
	 * 에서 바뀔 때<b>만</b> ADMIN 을 요구하고" 의 "만" 쪽이다. 카테고리가 바뀌어도 공지와
	 * 무관하면 USER 가 할 수 있다 (§8).
	 *
	 * <p>{@link #USER_가_자기_글을_공지로_바꾸면_P003()} 과 픽스처(USER 자기의 {@code FREE} 글)·
	 * 요청자가 같고 바꾸려는 값만 다르다 — 판정을 "바뀌면 전부 ADMIN" 으로 넓힌 변이에서
	 * 빨개진 것은 이 테스트 하나였다 (B-19 실측).
	 */
	@Test
	@DisplayName("USER 가 자기 FREE 글을 QNA 로 바꾸면 반영된다 — 공지와 무관한 변경이다")
	void USER_가_공지와_무관하게_바꾸면_반영된다() {
		Post post = savedPost(724L, PostCategory.FREE);

		PostDetailResponse updated = this.postService.update(post.getId(), user(724L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", PostCategory.QNA));

		assertThat(updated.category()).isEqualTo(PostCategory.QNA);
		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.QNA);
	}

	/**
	 * B-19 검증표 "USER 가 남의 글을 {@code NOTICE} 로 → 403 {@code P002} ({@code P003} 아님)".
	 * <b>소유권이 공지 권한보다 먼저다</b> (§8 의 판정 순서) — 남의 글이면 카테고리를 볼 것도
	 * 없이 {@code P002} 다. 순서를 뒤집으면 USER 는 공지 판정에서 먼저 걸려 {@code P003} 이
	 * 된다 — 그 변이에서 빨개진 것은 이 테스트 하나였다 (B-19 실측).
	 */
	@Test
	@DisplayName("USER 가 남의 글을 NOTICE 로 바꾸면 P002 다 — P003 이 아니다")
	void USER_가_남의_글을_공지로_바꾸면_P002() {
		Post post = savedPost(725L, PostCategory.FREE);

		assertThatThrownBy(() -> this.postService.update(post.getId(), user(724L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", PostCategory.NOTICE)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.as("소유권이 공지 권한보다 먼저다 (sp-docs/requirements/board.md §8)")
				.isEqualTo(ErrorCode.POST_FORBIDDEN);
	}

	/**
	 * B-19 검증표 "USER 가 지운 자기 글을 {@code NOTICE} 로 → 404 {@code P001} ({@code P003}
	 * 아님)". <b>없는 글이 가장 먼저다</b> (sp-docs/api-contract.md §4.4). 자기 글이라
	 * 소유권은 통과하므로, 공지 판정이 조회보다 앞서면 {@code P003} 이 나온다.
	 *
	 * <p>행이 없는 id 가 아니라 <b>삭제된 행</b>을 쓴다 — 행을 읽고 공지 판정을 한 뒤에 삭제
	 * 여부를 보는 구현은 행이 없으면 404 밖에 낼 수 없어, 삭제된 행에서만 순서가 갈린다
	 * (§4.4 의 블록인용과 같은 이유).
	 */
	@Test
	@DisplayName("USER 가 지운 자기 글을 NOTICE 로 바꾸면 P001 이다 — P003 이 아니다")
	void USER_가_지운_자기_글을_공지로_바꾸면_P001() {
		Post post = savedPost(724L, PostCategory.FREE);
		post.softDelete();
		this.postRepository.saveAndFlush(post);

		assertThatThrownBy(() -> this.postService.update(post.getId(), user(724L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", PostCategory.NOTICE)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.as("없는 글이 먼저다 (sp-docs/api-contract.md §4.4)")
				.isEqualTo(ErrorCode.POST_NOT_FOUND);
	}

	/**
	 * B-19 검증표 "ADMIN 이 남의 글을 {@code NOTICE} 로 → 403 {@code P002}". §8 의 「ADMIN 도
	 * 남의 글을 공지로 바꿀 수 없다」 — 수정은 작성자 본인만이다 (sp-docs/security.md §5.2).
	 * 반대 조합(ADMIN 의 자기 글)은 {@link #ADMIN_은_자기_글을_공지로_바꾸고_되돌린다()} 다.
	 *
	 * <p><b>이 행은 판정 순서를 가르지 않는다.</b> ADMIN 은 공지 판정을 통과하므로 어느 순서든
	 * {@code P002} 다 — 소유권과 공지 판정의 순서를 뒤집은 변이에서 이 테스트는 녹색이었다
	 * (B-19 실측). 순서는 {@link #USER_가_남의_글을_공지로_바꾸면_P002()} 가 본다.
	 */
	@Test
	@DisplayName("ADMIN 이 남의 글을 NOTICE 로 바꾸면 P002 이고 카테고리가 그대로다")
	void ADMIN_이_남의_글을_공지로_바꾸면_P002() {
		Post post = savedPost(724L, PostCategory.FREE);

		assertThatThrownBy(() -> this.postService.update(post.getId(), admin(726L),
				new PostUpdateRequest("바뀐 제목", "바뀐 본문", PostCategory.NOTICE)))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.POST_FORBIDDEN);

		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.FREE);
	}

	/**
	 * B-19 검증표 "ADMIN 이 자기 글을 {@code NOTICE} 로, 다시 {@code FREE} 로 → 200
	 * {@code category: NOTICE}, 200 {@code category: FREE}". 공지로 바꾸는 쪽과 공지에서 빼는
	 * 쪽이 둘 다 ADMIN 에게 열려 있다 (§8, sp-docs/security.md §5.2 의 "공지로 바꾸기·공지에서
	 * 빼기").
	 */
	@Test
	@DisplayName("ADMIN 이 자기 글을 NOTICE 로 바꾸고 다시 FREE 로 되돌린다")
	void ADMIN_은_자기_글을_공지로_바꾸고_되돌린다() {
		Post post = savedPost(726L, PostCategory.FREE);

		PostDetailResponse toNotice = this.postService.update(post.getId(), admin(726L),
				new PostUpdateRequest("공지 제목", "공지 본문", PostCategory.NOTICE));

		assertThat(toNotice.category()).isEqualTo(PostCategory.NOTICE);
		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.NOTICE);

		PostDetailResponse backToFree = this.postService.update(post.getId(), admin(726L),
				new PostUpdateRequest("공지 제목", "공지 본문", PostCategory.FREE));

		assertThat(backToFree.category()).isEqualTo(PostCategory.FREE);
		assertThat(this.postRepository.findById(post.getId()).orElseThrow().getCategory())
				.isEqualTo(PostCategory.FREE);
	}

	/**
	 * 완료 기준 <b>"게시글 삭제의 두 효과가 한 로컬 트랜잭션이다"</b>
	 * (sp-docs/domain-model.md §5, sp-docs/plan/phase1.md §6 B-07). 검증표의 두 줄 — "삭제 중
	 * 예외 발생 → 둘 다 롤백, 두 단언이 각각 반증 가능해야 한다" 와 "한 번의 삭제에 커밋이
	 * 정확히 한 번 — 변이 셋(A·B·C)을 돌린다" — 이 여기 있다.
	 *
	 * <p>빈 하나를 스파이로 바꾸고 커밋 기록기를 더해야 하므로 중첩 클래스이고, 바깥 클래스의
	 * {@code postService} 에는 스파이가 아닌 원래 빈이 들어 있으므로 여기서 다시 주입받는다.
	 *
	 * <table border="1">
	 * <caption>{@code delete} 변이별 실패 (실측, 전체 198개 기준)</caption>
	 * <tr><th>변이</th><th>무엇이 깨지나</th><th>실측 결과</th></tr>
	 * <tr><td><b>A</b> — {@code @Transactional} 제거</td><td>트랜잭션이 아예 없다</td>
	 * <td><b>9개 실패.</b> {@link #커밋이_정확히_한_번이다()} 는 집계 전에
	 * {@code InvalidDataAccessApiUsageException} 이 난다 —
	 * {@code softDeleteByPostId} 의 {@code flushAutomatically} 가 트랜잭션 없이
	 * {@code flush} 를 부른다. {@link #둘_다_롤백된다()} 는 <b>댓글 단언</b>이 빨개진다
	 * (활성 댓글 2 기대, 0 관측 — 주입한 UPDATE 가 그 자리에서 커밋됐다)</td></tr>
	 * <tr><td><b>B</b> — {@code @Transactional(noRollbackFor = …)}</td>
	 * <td>트랜잭션은 있고 원자성만 깨진다</td>
	 * <td><b>1개 실패 — {@link #둘_다_롤백된다()} 하나뿐.</b> 거기서
	 * <b>{@code post.deleted} 단언</b>이 빨개진다</td></tr>
	 * <tr><td><b>C</b> — 연산마다 자기 트랜잭션 ({@code TransactionTemplate} 둘)</td>
	 * <td><b>독립적으로 커밋되는 트랜잭션 둘</b></td>
	 * <td><b>2개 실패, 둘 다 진짜 단언 실패.</b>
	 * {@link #커밋이_정확히_한_번이다()} 의 집계가 <b>2</b> 였다</td></tr>
	 * </table>
	 *
	 * <p><b>2026-12-09 B-40 뒤 A 는 위와 다르게 빨갛다</b> — 글 삭제의 1) 이 조건부 UPDATE
	 * ({@code PostRepository.softDeleteIfActive})라 트랜잭션이 없으면 그 문장에서
	 * {@code InvalidDataAccessApiUsageException}(Executing an update/delete query)이 난다.
	 * {@link #커밋이_정확히_한_번이다()} 는 그 예외로, {@link #둘_다_롤백된다()} 는 예외 타입 단언에서 빨갛고 댓글
	 * 단언에 닿지 않는다. 댓글 단언의 반증은 경계를 두고 연쇄만 트랜잭션 밖({@code Propagation.NOT_SUPPORTED})에서
	 * 부르는 변이가 보인다 — 활성 댓글 2 기대, 0 관측 (B-40 의 리뷰가 쟀다).
	 *
	 * <p><b>두 단언이 각각 반증 가능하다</b>(sp-docs/process/review-policy.md §4.1) — B-40 전에는 A 가 댓글 단언을, B 가
	 * {@code post.deleted} 단언을 따로 빨갛게 만들었다. 통과하는 것으로는 부족하고 깨뜨려
	 * 봐야 알 수 있는 부분이다.
	 *
	 * <p><b>집계 2 는 측정값이고 예측값이 아니다</b>(sp-docs/review-cases.md §2.2 — 옛 리뷰 정책의 앞 판이 숫자를 두 번
	 * 틀렸다). AU-09 의 같은 변이는 3이었다. 여기서 하나 적은 이유는 {@code PostReader} 가
	 * 쓰는 파생 쿼리({@code findByIdAndDeletedFalse})에 {@code SimpleJpaRepository} 의 기본
	 * {@code @Transactional} 이 적용되지 않아 그 조회가 트랜잭션을 열지 않기 때문이다
	 * (sp-docs/review-cases.md §2.4 의 마지막 블록인용이 같은 사실을 변이 A 에 대해 적는다). <b>단언은 "정확히 한
	 * 번" 에만 걸고 이 수치에 걸지 않는다.</b>
	 *
	 * <p><b>C 가 핵심이고 행위 단언으로 잡히지 않는다</b>
	 * (sp-docs/review-cases.md §2.1). 정상 경로는 두 효과가 여전히 둘 다 일어나므로
	 * 통과하고, 실패를 주입해도 "한 트랜잭션" 과 "첫 트랜잭션이 롤백된 두 트랜잭션" 이 관측상
	 * 구별되지 않는다. 그래서 커밋 횟수를 직접 센다.
	 *
	 * <p>위 실측에서 {@link #둘_다_롤백된다()} 가 C 에서도 빨개졌지만 <b>거기에 기대지
	 * 않는다.</b> 이 변이 형태는 첫 쓰기가 스파이 바깥({@code post.deleted} 쪽)에 있어 그것이
	 * 먼저 커밋되지만, 스파이가 가로채는 연산이 첫 쓰기가 되는 형태에서는 아무것도 커밋되지
	 * 않아 두 단언이 <b>"한 트랜잭션이어서" 가 아니라 "애초에 아무것도 쓰이지 않아서"</b>
	 * 통과한다(sp-docs/review-cases.md §2.1). <b>C 를 잡는 것은 경계 관측이다.</b>
	 *
	 * <p><b>이 셋이 잡힌다는 것은 아무것도 증명하지 않는다</b>(sp-docs/process/review-policy.md §4.1). 변이 테스트는 반증
	 * 도구다 — 잡히지 않은 변이가 발견이다.
	 *
	 * <p>C 의 손상이 이 항목에서 뜻하는 것: <b>게시글은 사라졌는데 댓글이 살아 있거나, 댓글만
	 * 지워지고 게시글이 목록에 남는다</b> (sp-docs/domain-model.md §5).
	 */
	@Nested
	@DisplayName("게시글 삭제와 하위 댓글 삭제가 한 로컬 트랜잭션이다")
	@ContextConfiguration(classes = PhysicalCommitRecorder.Config.class)
	class 삭제_트랜잭션_경계 {

		/** 댓글 연쇄 삭제 지점에 실패를 주입한다. 나머지 메서드는 실제 빈에 위임된다. */
		@MockitoSpyBean
		private CommentRepository spyCommentRepository;

		/** <b>경계를 관측하는 지점이다.</b> 세는 법은 {@link PhysicalCommitRecorder} 다. */
		@Autowired
		private PhysicalCommitRecorder 커밋_기록기;

		/** {@code spyCommentRepository} 를 주입받은 쪽이다. 바깥 클래스의 것과 다른 인스턴스다. */
		@Autowired
		private PostService postService;

		@Autowired
		private PostRepository postRepository;

		/**
		 * <b>JPA 를 거치지 않고 읽는다.</b> 롤백 여부를 보는 것이므로 영속성 컨텍스트가 아니라
		 * 커밋된 행을 봐야 한다. {@link #둘_다_롤백된다()} 는 쓰기에도 쓴다 — 거기에 이유가
		 * 적혀 있다.
		 */
		@Autowired
		private JdbcTemplate jdbcTemplate;

		/**
		 * 검증표 <b>"한 번의 삭제에 커밋이 정확히 한 번"</b>. 경계 자체를 관측하므로 행위
		 * 단언으로 대체할 수 없다 (sp-docs/process/review-policy.md §4.1).
		 *
		 * <p><b>새로 연 트랜잭션의 커밋만 센다</b> — 세는 법은 {@link PhysicalCommitRecorder} 다.
		 * 참여 트랜잭션의 완료는 물리 트랜잭션의 커밋이 아니다.
		 *
		 * <p><b>단언은 "정확히 한 번" 에만 걸고 다른 수치를 예측값으로 쓰지 않는다</b>(§4.1).
		 */
		@Test
		@DisplayName("한 번의 삭제에 물리 트랜잭션이 정확히 하나 커밋된다")
		void 커밋이_정확히_한_번이다() {
			Post post = 댓글_둘인_게시글을_만든다(719L);

			// 준비가 끝난 뒤에 센다. 세는 구간을 delete 한 번으로 좁혀 둔다
			List<String> 커밋된_물리_트랜잭션 = this.커밋_기록기.물리_커밋(
					() -> this.postService.delete(post.getId(), new LoginMember(719L, ROLE_USER)));

			assertThat(커밋된_물리_트랜잭션)
					.as("post.deleted 와 하위 댓글의 deleted 가 한 로컬 트랜잭션이다 "
							+ "(sp-docs/domain-model.md §5)")
					.hasSize(1);
		}

		/**
		 * 검증표 <b>"삭제 중 예외 발생 → {@code post.deleted} 와 댓글 {@code deleted} 둘 다
		 * 롤백. 두 단언이 각각 반증 가능해야 한다"</b>.
		 *
		 * <p><b>스텁이 실제 UPDATE 를 돌린 뒤에 throw 한다.</b> 그냥 {@code willThrow} 로
		 * 가로채면 UPDATE 가 발행될 자리가 사라져 "댓글도 롤백된다" 가 <b>어떤 구현에서도
		 * 참</b>이 된다 — {@code @Transactional} 이 아예 없어도 통과하는 반증 불가능한 단언이다
		 * (sp-docs/process/review-policy.md §4.1). 되돌릴 효과를 실제로 만들어야 단언이
		 * 일한다.
		 *
		 * <p>{@code post.deleted} 쪽도 <b>커밋된 값으로는 미반영이 정상</b>이다. 2026-12-09 B-40 부터 글
		 * 삭제의 조건부 UPDATE 가 연쇄 앞에서 같은 트랜잭션 안에 {@code true} 를 쓰므로, 롤백되면 되돌아가고
		 * 커밋되면(변이 B) 남는다. B-40 전에는 관리 엔티티의 변경이 커밋 시점에 flush 되어 — 스텁이 연쇄의
		 * {@code flushAutomatically} 를 지나지 않는다 — 롤백되면 쓰이지 않았다.
		 *
		 * <p><b>UPDATE 를 {@code JdbcTemplate} 으로 발행한다.</b> 리포지터리는 JDK 프록시이고
		 * 스파이가 그것을 {@code delegatesTo} 로 감싸므로 {@code callRealMethod()} 를 쓸 수
		 * 없다("Cannot call abstract real method"). {@code JpaTransactionManager} 가 같은
		 * {@code DataSource} 의 커넥션을 트랜잭션에 묶으므로 이 UPDATE 는 <b>서비스의
		 * 트랜잭션에 참여한다</b> — 경계가 없으면 그 자리에서 커밋되고, 있으면 함께 롤백된다.
		 */
		@Test
		@DisplayName("댓글 연쇄 삭제가 실패하면 post.deleted 도 댓글 deleted 도 커밋되지 않는다")
		void 둘_다_롤백된다() {
			Post post = 댓글_둘인_게시글을_만든다(719L);

			willAnswer(invocation -> {
				// 이 문장의 짝은 CommentRepository.softDeleteByPostId 다. 둘이 어긋나면 아래
				// 단언이 그 자리에서 터진다 — 영향 행 수를 버리면 0행이 되어도 조용하고,
				// 되돌릴 효과가 없으므로 댓글 단언이 반증 불가능해진다
				// (sp-docs/process/review-policy.md §4.1 "실패할 수 없는 단언을 쓰지 않는다")
				int updated = this.jdbcTemplate.update(
						"UPDATE comment SET deleted = TRUE WHERE post_id = ? AND deleted = FALSE",
						(Long) invocation.getArgument(0));
				assertThat(updated)
						.as("주입한 UPDATE 가 실제로 행을 바꿔야 이 테스트가 일한다")
						.isEqualTo(2);
				throw new DataIntegrityViolationException("댓글 연쇄 삭제 실패");
			}).given(this.spyCommentRepository).softDeleteByPostId(anyLong());

			assertThatThrownBy(() ->
					this.postService.delete(post.getId(), new LoginMember(719L, ROLE_USER)))
					.isInstanceOf(DataIntegrityViolationException.class);

			assertThat(커밋된_삭제_여부(post.getId()))
					.as("두 효과가 한 로컬 트랜잭션이다 (sp-docs/domain-model.md §5)")
					.isFalse();
			assertThat(커밋된_활성_댓글_수(post.getId()))
					.as("발행된 UPDATE 도 함께 되돌아간다 — 댓글이 활성으로 남아 있어야 한다")
					.isEqualTo(2);
		}

		private Post 댓글_둘인_게시글을_만든다(long writerId) {
			Post post = this.postRepository.saveAndFlush(Post.builder()
					.writerId(writerId)
					.writerNickname("작성자닉네임")
					.title("경계 관측 대상")
					.content("본문")
					.build());
			this.spyCommentRepository.saveAllAndFlush(List.of(
					Comment.builder().post(post).writerId(writerId)
							.writerNickname("댓글작성자").content("댓글1").build(),
					Comment.builder().post(post).writerId(writerId)
							.writerNickname("댓글작성자").content("댓글2").build()));
			return post;
		}

		private boolean 커밋된_삭제_여부(Long postId) {
			return Boolean.TRUE.equals(this.jdbcTemplate.queryForObject(
					"SELECT deleted FROM post WHERE id = ?", Boolean.class, postId));
		}

		private long 커밋된_활성_댓글_수(Long postId) {
			Long count = this.jdbcTemplate.queryForObject(
					"SELECT COUNT(*) FROM comment WHERE post_id = ? AND deleted = FALSE",
					Long.class, postId);
			return count == null ? 0 : count;
		}

	}

	/**
	 * sp-docs/plan/phase1.md §6 B-11 의 "검증" 표다. <b>조회수 증가가 좁은 UPDATE 이고, 그
	 * 조회가 {@code comment_count} 를 덮어쓰지 않는다.</b>
	 *
	 * <h2>무엇이 결함이었나</h2>
	 *
	 * <p>B-11 전의 {@code getDetail} 은 관리 엔티티의 조회수를 메모리에서 올렸고, 더티 체킹이
	 * 변경되지 않은 컬럼까지 전부 UPDATE 에 실어 <b>그 트랜잭션이 읽은 {@code comment_count} 를
	 * 그대로 다시 썼다</b> — SELECT 와 flush 사이에 커밋된 댓글 작성의 증가가 조회 하나로
	 * 소실된다 (sp-docs/api-contract.md §4.5 가 지키라고 적은 등식
	 * 「{@code comment_count} = 답글을 포함한 활성 댓글 수」 가 어긋난다 — 1차의 그 절은 그 값이 댓글
	 * 목록의 {@code totalElements} 와 같다고 적었다). 조회수 자체도 같은 성질이어서 동시 조회가 같은
	 * 값을 읽으면 하나가 소실된다.
	 *
	 * <p><b>B-18 뒤로 {@code comment_count} 쪽은 {@code Post} 의 {@code @DynamicUpdate} 로도
	 * 막힌다</b> — 더티 체킹의 UPDATE 가 바뀐 컬럼만 싣는다. 그래서 조회수 증가를 엔티티 변경으로
	 * 되돌린 변이에서 이 클래스의 테스트 중 빨개지는 것은
	 * {@link #동시_조회에서_증가가_소실되지_않는다()} 하나였다 (B-18 실측 — 그때 전체 378 개 중
	 * 실패 1).
	 *
	 * <p><b>소실은 DB 가 아니라 애플리케이션에서 일어나므로 H2 에서 재현된다</b> — 실제 MySQL
	 * 이 필요하지 않다. 다만 <b>읽기가 쓰기보다 먼저 일어나도록 끼워넣기를 강제한다</b>
	 * (sp-docs/plan/phase1.md §6 B-11 의 블록인용). <b>강제는 결정성의 보장이고, 강제가 없으면
	 * 공허해진다는 뜻이 아니다</b> — 강제 없이도 잡히는지는 이 자리에서 측정하지 않았다.
	 *
	 * <h2>강제하는 지점 — {@code post} 를 바꾸는 문장이 발행되기 직전</h2>
	 *
	 * <p>{@link StatementRecorder} 가 {@code update post …} 를 보면 그 스레드에서 훅을 돌린다.
	 * Hibernate 의 {@code StatementInspector} 라 문장이 JDBC 로 넘어가기 <b>전에</b> 불리므로,
	 * 그 시점에 조회수를 올리는 트랜잭션은 아직 {@code post} 에 쓴 것이 없다.
	 *
	 * <p><b>B-21(2026-11-16) 뒤로 그 트랜잭션은 조회수 판정이고, {@code post} 앞에 판정
	 * 행({@code post_view})을 쓴다</b> (sp-docs/requirements/board.md §9.3). 훅의 대상은 테이블 이름
	 * 뒤의 공백까지 본다 — {@code update post_view} 에서 멈추면 그 지점은 {@code post} 를 바꾸기
	 * 직전이 아니다.
	 *
	 * <ul>
	 * <li><b>동시 조회</b>는 집결지에 세운다 — 모두 모일 때까지 어느 스레드도 {@code post} 에 쓰지
	 * 않으므로, 엔티티 증가 구현이면 그 읽기들이 모두 같은 조회수를 보았다는 뜻이 된다
	 * <li><b>댓글 끼워넣기</b>는 그 자리에서 댓글 작성을 <b>다른 스레드로 끝까지(커밋까지)</b>
	 * 돌린다. 같은 스레드로 부르면 조회의 트랜잭션에 참여해 따로 커밋되지 않아 "그 사이에
	 * 커밋된 증가" 가 만들어지지 않는다
	 * </ul>
	 *
	 * <p><b>커밋 시점에 모이게 하면 올바른 구현이 교착한다.</b> 좁은 UPDATE 는 실행 시점에
	 * {@code post} 행 락을 잡으므로, 먼저 실행한 스레드가 집결지를 기다리는 동안 나머지가 그
	 * 락을 기다린다. 발행 직전에 세우면 모두 모인 뒤에 실행이 시작되어 락이 차례로 풀린다.
	 *
	 * <p>이 중첩 클래스의 {@code writerId} 는 931~939 를 쓴다. 바깥 클래스의
	 * {@code @AfterEach} 는 그 대역을 지우지 않으므로 여기서 지운다.
	 * {@code comment.post_id} 에 FK 가 있으므로 ({@code fk_comment_post_id}) 댓글을 먼저 지운다.
	 * {@code post_view.post_id} 에는 FK 가 없어 글을 지워도 판정 행이 남으므로 그것도 먼저 지운다.
	 */
	@Nested
	@DisplayName("조회수 증가가 좁은 UPDATE 이고 조회가 comment_count 를 덮어쓰지 않는다")
	@ContextConfiguration(classes = PostServiceTest.StatementRecorderConfig.class)
	class 조회수_증가의_모양과_동시성 {

		/**
		 * 동시 조회 수. <b>2 이상이어야 소실이 일어날 자리가 있다</b> — 하나뿐이면 덮어쓸
		 * 다른 읽기가 없다.
		 */
		private static final int 동시_요청 = 3;

		private static final long 끼워넣기_대역 = 931L;

		private static final long 동시_조회_대역 = 932L;

		private static final long 조회_문장_대역 = 933L;

		private static final long 응답_모양_대역 = 934L;

		private static final long 같은_키_대역 = 935L;

		/** 상세의 {@code attachments} 문장 (B-24). */
		private static final long 첨부_대역 = 936L;

		/** 집결지·끼워넣기에서 기다리는 한도. 넘으면 강제가 일어나지 않은 것이므로 시끄럽게 터진다. */
		private static final int 집결_한도_초 = 10;

		@Autowired
		private PostService postService;

		@Autowired
		private PostRepository postRepository;

		/** 끼워넣는 댓글 작성의 주체다. 조회 트랜잭션 밖에서 스스로 커밋한다. */
		@Autowired
		private CommentService commentService;

		/** 바깥 클래스의 {@code @MockitoBean} 이 이 컨텍스트에도 상속된다. */
		@Autowired
		private MemberClient memberClient;

		@Autowired
		private JdbcTemplate jdbcTemplate;

		/**
		 * <b>조회 트랜잭션에 묶이지 않은 커넥션</b>을 얻는 자리다. {@code JdbcTemplate} 으로는
		 * 그것을 얻을 수 없다 — {@code DataSourceUtils} 가 현재 트랜잭션의 커넥션을 돌려준다.
		 */
		@Autowired
		private DataSource dataSource;

		@Autowired
		private ObjectMapper objectMapper;

		@Autowired
		private StatementRecorder 발행된_문장;

		@AfterEach
		void 픽스처_정리() {
			this.발행된_문장.비운다();
			// comment.post_id 에 FK 가 있으므로 (fk_comment_post_id) 댓글을 먼저 지운다
			this.jdbcTemplate.update("DELETE FROM comment WHERE post_id IN "
					+ "(SELECT id FROM post WHERE writer_id BETWEEN 931 AND 939)");
			this.jdbcTemplate.update("DELETE FROM post_view WHERE post_id IN "
					+ "(SELECT id FROM post WHERE writer_id BETWEEN 931 AND 939)");
			// attachment.post_id 에 FK 가 있으므로 (fk_attachment_post_id) 첨부를 먼저 지운다 (B-24)
			this.jdbcTemplate.update("DELETE FROM attachment WHERE post_id IN "
					+ "(SELECT id FROM post WHERE writer_id BETWEEN 931 AND 939)");
			this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 931 AND 939");
		}

		/**
		 * 검증표 <b>"댓글 작성과 상세 조회를 끼워넣기 → {@code comment_count} 가 덮어써지지
		 * 않는다. 조회수 증가를 엔티티 변경으로 되돌리면 깨진다"</b>.
		 *
		 * <p>조회수를 올리는 트랜잭션이 {@code post} 를 바꾸기 <b>직전</b>에 댓글 작성을 끼워
		 * 커밋시킨다 — 엔티티 증가 구현이면 그 트랜잭션이 게시글을 읽은 <b>뒤</b>다. B-18 전에는
		 * 엔티티 증가 구현이면 뒤따르는 전체 컬럼 UPDATE 가 읽어 둔 {@code comment_count} 를 다시
		 * 써서 그 증가를 지웠다.
		 *
		 * <p><b>검증표의 「되돌리면 깨진다」 는 이 테스트에 대해 B-18 전의 사실이다.</b> B-18 뒤로
		 * {@code Post} 가 {@code @DynamicUpdate} 라 엔티티 증가의 UPDATE 가 {@code comment_count}
		 * 를 싣지 않는다 — 조회수 증가를 엔티티 변경으로 되돌린 변이에서 이 테스트는 녹색이었고,
		 * 그 변이는 {@link #동시_조회에서_증가가_소실되지_않는다()} 가 잡았다 (B-18 실측). 조회수
		 * 증가를 엔티티 변경으로 되돌리고 {@code @DynamicUpdate} 까지 뺀 변이에서는 이 테스트가
		 * 빨개졌다 (B-18 실측).
		 *
		 * <p><b>전제를 못박는 단언은 훅 안에서 읽은 값이다.</b> 조회의 {@code post} 쓰기가 나가기 전에
		 * {@link DataSource} 에서 직접 얻은 커넥션으로 {@code comment_count} 를 읽어 그 값이
		 * 이미 1 인 것을 본다 — 그래야 그 증가가 <b>다른 트랜잭션이 따로 커밋한 것</b>임이
		 * 관측된다. {@code JdbcTemplate} 으로는 안 된다: {@code DataSourceUtils} 를 지나 그
		 * 트랜잭션의 커넥션을 쓰므로 아직 커밋되지 않은 변경까지 보인다.
		 *
		 * <p><b>커밋된 뒤에 읽는 단언들로는 그 구별이 되지 않는다</b>(실측). 끼워넣기를 같은
		 * 스레드로 돌려 댓글 작성이 조회의 트랜잭션에 <b>참여</b>하게 만들면 — {@code Thread}
		 * 를 {@code start} 가 아니라 {@code run} 으로 돌리는 변이 — 그 댓글이 조회와 함께
		 * 커밋되어 테스트가 읽는 시점에는 보이므로 커밋 뒤의 단언이 전부 통과한다. 그때
		 * 빨개지는 것은 훅 안에서 읽은 위 단언 하나다.
		 *
		 * <p>나머지 단언은 마지막 단언이 공허해지는 경우를 막는다. 끼워넣기가 실제로
		 * 일어났는지(훅이 돌지 않으면 아무것도 보지 못한다), 끼워넣은 댓글이 실패하지
		 * 않았는지, 그 댓글 행이 활성으로 남아 있는지, 조회가 {@code post} 를 바꾸었는지
		 * (아예 바꾸지 않았다면 덮어쓸 수도 없다).
		 */
		@Test
		@DisplayName("조회 트랜잭션 도중에 댓글이 커밋되어도 comment_count 가 덮어써지지 않는다")
		void 조회가_끼워넣은_댓글의_증가를_덮어쓰지_않는다() {
			given(this.memberClient.findActiveNickname(끼워넣기_대역)).willReturn(MEMBER_NICKNAME);
			Post post = 게시글을_만든다(끼워넣기_대역);
			AtomicBoolean 끼워넣었다 = new AtomicBoolean();
			AtomicReference<Throwable> 끼워넣기_실패 = new AtomicReference<>();
			// -1 은 "훅이 읽지 않았다" 다. 읽지 않았으면 아래 단언이 그 값으로 빨개진다
			AtomicInteger 쓰기_전_집계 = new AtomicInteger(-1);
			// 끼운 댓글 작성도 update post 를 발행하므로 훅을 한 번만 돌린다. 스레드마다 한 번인
			// StatementRecorder 의 소진 표시로는 막히지 않는다 — 그쪽은 다른 스레드다
			this.발행된_문장.훅을_건다(sql -> sql.startsWith("update post "), () -> {
				if (끼워넣었다.compareAndSet(false, true)) {
					끼워넣기_실패.set(다른_스레드에서_댓글을_작성한다(post.getId()));
					쓰기_전_집계.set(조회_트랜잭션_밖에서_읽은_집계(post.getId()));
				}
			});

			this.postService.getDetail(post.getId(), null, REMOTE_ADDR);

			assertThat(끼워넣었다)
					.as("조회가 post 를 바꾸는 문장을 발행하지 않았으면 끼워넣기가 일어나지 않는다")
					.isTrue();
			assertThat(끼워넣기_실패.get())
					.as("끼워넣은 댓글 작성이 실패하면 아래 단언은 소실을 보는 것이 아니다")
					.isNull();
			assertThat(쓰기_전_집계.get())
					.as("조회의 쓰기가 나가기 전에, 조회 트랜잭션에 묶이지 않은 커넥션에서 이미 "
							+ "1 이다 — 그 증가는 다른 트랜잭션이 따로 커밋한 것이다")
					.isEqualTo(1);
			assertThat(커밋된_활성_댓글_수(post.getId()))
					.as("끼워넣은 댓글 행이 활성으로 남아 있다 — 집계가 이 수와 같아야 한다 "
							+ "(sp-docs/api-contract.md §4.5)")
					.isEqualTo(1);
			assertThat(커밋된_조회수(post.getId()))
					.as("조회수가 오르지 않았으면 조회가 post 를 바꾸지 않은 것이고 "
							+ "아래 단언이 공허해진다")
					.isEqualTo(1L);
			assertThat(커밋된_집계(post.getId()))
					.as("조회 하나가 그 사이에 커밋된 comment_count 증가를 덮어쓰지 않는다 "
							+ "(sp-docs/plan/phase1.md §6 B-11, sp-docs/api-contract.md §4.5)")
					.isEqualTo(1);
		}

		/**
		 * 검증표 <b>"같은 글을 동시 조회 N건 → {@code view_count} = N. 소실 없음"</b>.
		 *
		 * <p>엔티티 증가 구현이면 세 트랜잭션이 모두 0 을 읽어 메모리에서 1 로 올리므로 커밋된
		 * 조회수가 1 에서 멈춘다.
		 *
		 * <p><b>조회자를 스레드마다 다르게 둔다.</b> B-21(2026-11-16) 뒤로 같은 조회자는 24시간에 한
		 * 번만 센다 — sp-docs/plan/phase2-board.md B-21 의 검증표가 이 줄을 「서로 다른 조회자의 동시
		 * 조회 N건」 으로 고쳤다. 주소가 서로 다른 비로그인 조회자다.
		 */
		@Test
		@DisplayName("서로 다른 조회자의 같은 글 동시 조회 3건이면 view_count 가 3 이다")
		void 동시_조회에서_증가가_소실되지_않는다() throws InterruptedException {
			Post post = 게시글을_만든다(동시_조회_대역);
			모든_스레드를_post_UPDATE_직전에_모은다();

			List<Throwable> 실패 = 동시에_실행한다(
					i -> this.postService.getDetail(post.getId(), null, "192.0.2." + (11 + i)));

			assertThat(실패).as("동시 조회가 실패하면 아래 단언은 소실을 보는 것이 아니다").isEmpty();
			assertThat(커밋된_조회수(post.getId()))
					.as("동시 조회에서 view_count 증가가 소실되지 않는다 "
							+ "(sp-docs/plan/phase1.md §6 B-11)")
					.isEqualTo(동시_요청);
		}

		/**
		 * sp-docs/plan/phase2-board.md B-24 검증표 <b>「상세의 {@code attachments} → 활성만, {@code id}
		 * 오름차순, 원소의 키가 §4.7 의 모양」</b>의 서비스 쪽과, 첨부를 읽는 문장이 하나라는 것.
		 *
		 * <p><b>{@code attachment} 를 읽는 SELECT 가 하나이고 {@code id} 로 정렬한다.</b> 첨부를 원소마다
		 * 따로 읽는 구현이면 그 SELECT 가 첨부 수만큼 는다. 정렬은 문장으로 본다 — H2 는 {@code ORDER BY} 가 없어도 기본 키 순서로 돌려줘서
		 * 결과만으로는 정렬을 뺀 변이가 보이지 않는다. MySQL 은 {@code ORDER BY} 없는 순서를 보장하지
		 * 않는다.
		 *
		 * <p>지운 첨부를 가운데 두고, 다른 글의 활성 첨부도 둔다 — 그 글의 활성만 실린다.
		 */
		@Test
		@DisplayName("상세의 attachments 는 그 글의 활성 첨부를 id 오름차순으로 한 문장에서 읽는다")
		void 상세의_첨부는_활성만_id_순서로_한_문장이다() throws Exception {
			Post post = 게시글을_만든다(첨부_대역);
			Post 다른_글 = 게시글을_만든다(첨부_대역);
			long 첫째 = 첨부_행을_둔다(post, "first.png", false);
			첨부_행을_둔다(post, "deleted.png", true);
			long 셋째 = 첨부_행을_둔다(post, "third.png", false);
			첨부_행을_둔다(다른_글, "other.png", false);
			this.발행된_문장.비운다();

			PostDetailResponse detail = this.postService.getDetail(post.getId(), null, REMOTE_ADDR);

			assertThat(detail.attachments()).extracting(AttachmentResponse::id).containsExactly(첫째, 셋째);
			assertThat(detail.attachments()).extracting(AttachmentResponse::originalFilename)
					.containsExactly("first.png", "third.png");
			List<String> 첨부_SELECT = this.발행된_문장.발행된_attachment_SELECT();
			assertThat(첨부_SELECT).as("attachment 를 읽는 SELECT 는 하나다").hasSize(1);
			assertThat(첨부_SELECT.get(0)).as("올린 순서(id 오름차순)는 문장이 정한다")
					.containsPattern("order by [a-z0-9_]+\\.id( asc)?$");
			Map<String, Object> serialized = this.objectMapper.readValue(
					this.objectMapper.writeValueAsString(detail.attachments().get(0)),
					new TypeReference<Map<String, Object>>() { });
			assertThat(serialized.keySet()).as("sp-docs/api-contract.md §4.7 의 첨부 하나의 모양")
					.isEqualTo(Set.of("id", "originalFilename", "contentType", "size", "createdAt"));
		}

		/** 첨부 행 하나를 이 서비스를 거치지 않고 둔다. 파일은 두지 않는다 — 상세는 파일을 열지 않는다. */
		private long 첨부_행을_둔다(Post post, String originalFilename, boolean deleted) {
			String storageKey = UUID.randomUUID().toString();
			this.jdbcTemplate.update("INSERT INTO attachment (post_id, storage_key, original_filename, "
							+ "content_type, size, deleted, created_at, updated_at) "
							+ "VALUES (?, ?, ?, 'image/png', 1, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
					post.getId(), storageKey, originalFilename, deleted);
			return this.jdbcTemplate.queryForObject(
					"SELECT id FROM attachment WHERE storage_key = ?", Long.class, storageKey);
		}

		/**
		 * 검증표 <b>"발행된 UPDATE 의 모양 → {@code view_count} 만 싣는다.
		 * {@code comment_count}·{@code title}·{@code content} 가 실리지 않는다"</b>.
		 *
		 * <p><b>{@code hasSize(1)} 이 두 가지를 본다.</b> 수집기가 꽂히지 않으면 빈 목록에서
		 * 터지므로 문장을 못 보는 수단이 조용히 통과하지 않고
		 * (sp-docs/process/review-policy.md §4.1), <b>엔티티가 더티로 남으면</b> 더티 체킹의
		 * UPDATE 가 한 문장 더 붙어 그 자리에서 터진다 — 좁은 UPDATE 를 두고 엔티티 메서드를
		 * 함께 부르는 변이가 그것이다.
		 *
		 * <p><b>좁은 UPDATE 를 엔티티 증가로 <i>바꾸는</i> 변이는 B-18 뒤로 이 테스트를
		 * 지난다</b> — {@code Post} 가 {@code @DynamicUpdate} 라 더티 체킹의 UPDATE 도
		 * {@code comment_count}·{@code title}·{@code content} 를 싣지 않고 문장도 하나다. 그
		 * 변이는 {@link #동시_조회에서_증가가_소실되지_않는다()} 가 잡았다 (B-18 실측).
		 *
		 * <p>{@code writer_} 로 {@code writer_id}·{@code writer_nickname} 을 함께 본다.
		 */
		@Test
		@DisplayName("상세 조회가 발행한 post UPDATE 는 view_count 만 싣는다")
		void 조회의_UPDATE_는_좁다() {
			Post post = 게시글을_만든다(조회_문장_대역);
			this.발행된_문장.비운다();

			this.postService.getDetail(post.getId(), null, REMOTE_ADDR);

			List<String> post_UPDATE = this.발행된_문장.발행된_post_UPDATE();
			assertThat(post_UPDATE)
					.as("수집기가 꽂히지 않았으면 빈 목록이고, 엔티티가 더티로 남으면 두 문장이다")
					.hasSize(1);
			assertThat(post_UPDATE.get(0))
					.as("엔티티 더티 체킹의 전체 컬럼 UPDATE 가 아니다 "
							+ "(sp-docs/plan/phase1.md §6 B-11)")
					.contains("view_count")
					.doesNotContain("comment_count", "title", "content", "writer_");
		}

		/**
		 * 검증표 <b>"상세 조회 1회 → {@code view_count} 가 1 증가하고 응답이
		 * sp-docs/api-contract.md §4.3 의 여덟 키다"</b>. 수단을 좁은 UPDATE 로 바꾼 뒤에도
		 * P-05 의 동작과 §4.3 의 모양이 그대로인 것을 본다 (B-05 의 완료 기준).
		 *
		 * <p><b>"여덟 키" 는 1차 계약의 수다</b> (sp-docs/plan/phase1.md §6 머리의 블록인용).
		 * B-19 가 2026-11-11 {@code D-18} 의 {@code category}·{@code likeCount} 를, B-21 이
		 * {@code liked} 를, B-24 가 {@code attachments} 를 더했다 — 이제 §4.3 의 상세 줄 그대로다.
		 *
		 * <p>조회수 쪽은 처음 보는 조회자의 조회다 — B-21 뒤로 같은 조회자의 재조회는 세지 않는다
		 * (sp-docs/requirements/board.md §9.2).
		 *
		 * <p><b>커밋된 값과 응답의 값을 함께 본다.</b> 좁은 UPDATE 는 영속성 컨텍스트의
		 * 엔티티를 지나지 않으므로 둘이 어긋날 수 있다 — DB 는 올랐는데 응답이 증가 전 값을
		 * 싣는 상태가 그것이다.
		 *
		 * <p>기대 키는 <b>리터럴</b>이다. DTO 의 레코드 컴포넌트에서 뽑으면 필드가 늘거나 줄
		 * 때 기대값이 함께 움직여 단언이 아무것도 보지 못한다. HTTP 응답 쪽의 같은 단언은
		 * {@code PostControllerTest} 가 본다.
		 */
		@Test
		@DisplayName("상세 조회 1회면 view_count 가 1 증가하고 응답 키가 상세 모양이다")
		void 상세_조회_1회의_조회수와_응답_모양() throws Exception {
			Post post = 게시글을_만든다(응답_모양_대역);

			PostDetailResponse detail = this.postService.getDetail(post.getId(), null, REMOTE_ADDR);

			assertThat(커밋된_조회수(post.getId()))
					.as("처음 보는 조회자의 상세 조회는 view_count 를 1 올린다 (P-05, "
							+ "sp-docs/requirements/board.md §9.2)")
					.isEqualTo(1L);
			assertThat(detail.viewCount())
					.as("응답에도 증가된 값이 실린다 — 저장만 하고 옛 값을 돌려주면 "
							+ "클라이언트가 증가를 보지 못한다")
					.isEqualTo(1L);
			Map<String, Object> serialized = this.objectMapper.readValue(
					this.objectMapper.writeValueAsString(detail),
					new TypeReference<Map<String, Object>>() { });
			assertThat(serialized.keySet())
					.as("상세는 목록 항목의 키에 content·liked·attachments 를 더한 것이다 — "
							+ "sp-docs/api-contract.md §4.3 의 상세 줄 그대로다")
					.isEqualTo(Set.of(
							"id", "title", "category", "content", "writerId", "writerNickname",
							"viewCount", "commentCount", "likeCount", "liked", "attachments", "createdAt"));
		}

		/**
		 * sp-docs/plan/phase2-board.md B-21 의 검증표 <b>"같은 키의 동시 첫 조회 N건 →
		 * {@code view_count} +1, 응답 전부 200"</b> 의 저장 쪽이다. 200 은 여기서 예외 없이 끝난
		 * 것으로 본다 — HTTP 의 UNIQUE 충돌 경로는 {@code PostControllerTest} 가 본다.
		 *
		 * <p><b>모든 스레드를 판정 INSERT 직전에 모은다.</b> 그 시점에 모두가 조건부 UPDATE 의 0 행과
		 * 존재 확인의 「없음」 을 지났으므로 모두 INSERT 를 낸다 — 하나만 들어가고 나머지는 UNIQUE
		 * 충돌이다 (sp-docs/requirements/board.md §9.3). 모으지 않으면 먼저 커밋한 스레드의 행을 뒤의
		 * 스레드가 존재 확인에서 보고 충돌 없이 끝날 수 있어, 충돌 경로를 지났는지가 운에 달린다.
		 * 한도 안에 모이지 않으면 그 스레드가 실패로 남아 첫 단언에서 터진다.
		 *
		 * <p>H2 에서 같은 키의 두 번째 INSERT 는 앞 트랜잭션이 끝날 때까지 기다렸다가 UNIQUE 위반이
		 * 된다 (B-21 실측). 기다림은 H2 의 잠금 한도 안이어야 한다 — 앞 트랜잭션은 그 뒤에 좁은
		 * UPDATE 하나를 내고 커밋한다.
		 */
		@Test
		@DisplayName("같은 키의 동시 첫 조회 3건은 view_count 를 1 올리고 모두 예외 없이 끝난다")
		void 같은_키의_동시_첫_조회는_한_번만_센다() throws InterruptedException {
			Post post = 게시글을_만든다(같은_키_대역);
			모든_스레드를_판정_INSERT_직전에_모은다();

			List<Throwable> 실패 = 동시에_실행한다(
					i -> this.postService.getDetail(post.getId(), null, REMOTE_ADDR));

			assertThat(실패)
					.as("판정 INSERT 의 UNIQUE 충돌이 상세 조회를 실패시키지 않는다 "
							+ "(sp-docs/requirements/board.md §9.3)")
					.isEmpty();
			assertThat(커밋된_조회수(post.getId()))
					.as("같은 키의 동시 조회는 한 번만 센다 (sp-docs/requirements/board.md §9.2)")
					.isEqualTo(1L);
			assertThat(판정_행_수(post.getId())).as("판정 행은 UNIQUE 가 하나로 묶는다").isEqualTo(1);
		}

		/**
		 * <b>끼워넣기를 강제한다.</b> {@code update post …} 가 발행되기 직전에 스레드를 세워,
		 * {@code 동시_요청} 개가 모두 모인 뒤에야 {@code post} 의 첫 쓰기가 실행되게 한다.
		 */
		private void 모든_스레드를_post_UPDATE_직전에_모은다() {
			모든_스레드를_문장_직전에_모은다(sql -> sql.startsWith("update post "), "post UPDATE");
		}

		/** 판정 행의 INSERT 가 발행되기 직전에 스레드를 세운다 (B-21). */
		private void 모든_스레드를_판정_INSERT_직전에_모은다() {
			모든_스레드를_문장_직전에_모은다(sql -> sql.startsWith("insert into post_view"), "판정 INSERT");
		}

		/**
		 * {@code 대상} 문장이 발행되기 직전에 스레드를 세워 {@code 동시_요청} 개가 모두 모인 뒤에야
		 * 그 문장이 실행되게 한다.
		 *
		 * <p>한도 안에 모이지 않으면 {@link IllegalStateException} 으로 터진다 — 강제가
		 * 일어나지 않은 측정이 통과하지 않게 한다.
		 */
		private void 모든_스레드를_문장_직전에_모은다(Predicate<String> 대상, String 지점) {
			CyclicBarrier 집결지 = new CyclicBarrier(동시_요청);
			this.발행된_문장.훅을_건다(대상, () -> {
				try {
					집결지.await(집결_한도_초, TimeUnit.SECONDS);
				}
				catch (InterruptedException | BrokenBarrierException | TimeoutException ex) {
					throw new IllegalStateException(
							지점 + " 직전에 모든 스레드가 모이지 않았다 — 끼워넣기가 강제되지 "
									+ "않았으므로 이 측정은 경합을 볼 수 없다", ex);
				}
			});
		}

		/** 스레드 번호를 받는 작업을 {@code 동시_요청} 개 스레드로 동시에 돌리고 실패를 모은다. */
		private List<Throwable> 동시에_실행한다(IntConsumer 작업) throws InterruptedException {
			ExecutorService 풀 = Executors.newFixedThreadPool(동시_요청);
			try {
				List<Future<?>> 결과 = new ArrayList<>();
				for (int i = 0; i < 동시_요청; i++) {
					int index = i;
					결과.add(풀.submit(() -> 작업.accept(index)));
				}

				List<Throwable> 실패 = new ArrayList<>();
				for (Future<?> future : 결과) {
					try {
						future.get(집결_한도_초 * 3L, TimeUnit.SECONDS);
					}
					catch (ExecutionException ex) {
						실패.add(ex.getCause());
					}
					catch (TimeoutException ex) {
						실패.add(ex);
					}
				}
				return 실패;
			}
			finally {
				풀.shutdownNow();
			}
		}

		/**
		 * 댓글 작성을 <b>다른 스레드에서 커밋까지</b> 돌리고 실패를 돌려준다 (없으면
		 * {@code null}).
		 *
		 * <p>부르는 쪽이 조회 트랜잭션 안이므로 같은 스레드로 부를 수 없다 — 그러면 그
		 * 트랜잭션에 참여해 따로 커밋되지 않는다.
		 */
		private Throwable 다른_스레드에서_댓글을_작성한다(Long postId) {
			AtomicReference<Throwable> 실패 = new AtomicReference<>();
			Thread 작성 = new Thread(() -> {
				try {
					this.commentService.create(postId, 끼워넣기_대역,
							new CommentCreateRequest("끼워넣은 댓글", null));
				}
				catch (Throwable ex) {
					실패.set(ex);
				}
			});
			작성.start();
			try {
				작성.join(집결_한도_초 * 1000L);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return ex;
			}
			if (작성.isAlive()) {
				작성.interrupt();
				return new IllegalStateException("끼워넣은 댓글 작성이 한도 안에 커밋되지 않았다");
			}
			return 실패.get();
		}

		private Post 게시글을_만든다(long writerId) {
			return this.postRepository.saveAndFlush(Post.builder()
					.writerId(writerId)
					.writerNickname("글작성자")
					.title("조회수 증가 대상")
					.content("본문")
					.build());
		}

		/** JPA 를 거치지 않고 커밋된 값을 읽는다. 다른 스레드가 커밋한 것을 봐야 한다. */
		private long 커밋된_조회수(Long postId) {
			Long count = this.jdbcTemplate.queryForObject(
					"SELECT view_count FROM post WHERE id = ?", Long.class, postId);
			return count == null ? 0 : count;
		}

		/**
		 * {@code comment_count} 를 <b>조회 트랜잭션에 묶이지 않은 커넥션</b>으로 읽는다.
		 *
		 * <p>{@link DataSource#getConnection()} 을 직접 부른다 — {@code JdbcTemplate} 은
		 * {@code DataSourceUtils} 를 지나 현재 트랜잭션의 커넥션을 쓰므로, 훅 안에서 부르면
		 * 아직 커밋되지 않은 변경까지 보인다. 커밋된 값만 보여야 "다른 트랜잭션이 우리 쓰기
		 * 전에 따로 커밋했다" 가 관측된다.
		 */
		private int 조회_트랜잭션_밖에서_읽은_집계(Long postId) {
			try (Connection 묶이지_않은_커넥션 = this.dataSource.getConnection();
					PreparedStatement 문장 = 묶이지_않은_커넥션.prepareStatement(
							"SELECT comment_count FROM post WHERE id = ?")) {
				문장.setLong(1, postId);
				try (ResultSet 결과 = 문장.executeQuery()) {
					if (!결과.next()) {
						throw new IllegalStateException("픽스처 게시글이 없다: " + postId);
					}
					return 결과.getInt(1);
				}
			}
			catch (SQLException ex) {
				throw new IllegalStateException("묶이지 않은 커넥션으로 집계를 읽지 못했다", ex);
			}
		}

		private int 커밋된_집계(Long postId) {
			Integer count = this.jdbcTemplate.queryForObject(
					"SELECT comment_count FROM post WHERE id = ?", Integer.class, postId);
			return count == null ? 0 : count;
		}

		private int 커밋된_활성_댓글_수(Long postId) {
			Integer count = this.jdbcTemplate.queryForObject(
					"SELECT COUNT(*) FROM comment WHERE post_id = ? AND deleted = FALSE",
					Integer.class, postId);
			return count == null ? 0 : count;
		}

		private int 판정_행_수(Long postId) {
			Integer count = this.jdbcTemplate.queryForObject(
					"SELECT COUNT(*) FROM post_view WHERE post_id = ?", Integer.class, postId);
			return count == null ? 0 : count;
		}

	}

	/**
	 * sp-docs/plan/phase2-board.md B-18 의 "검증" 표다. <b>글 수정·삭제가 발행하는
	 * {@code update post} 가 집계 컬럼을 싣지 않고, 그래서 읽기와 쓰기 사이에 커밋된 집계 증감을
	 * 지우지 않는다</b> (sp-docs/domain-model.md §6 의 규칙 「엔티티 갱신이 집계 컬럼을 싣지
	 * 않는다」). 감소의 끼워넣기는 검증표 밖이고 완료 기준의 「증감」 때문에 둔다.
	 *
	 * <h2>고치기 전의 코드에서 잰 값</h2>
	 *
	 * <p>완료 기준 「고치기 전에 아래 검증표 첫 줄이 빨개지는 것을 보았다」 의 기록이다. {@code Post} 에
	 * 갱신 컬럼을 좁히는 설정이 없던 코드에 이 클래스를 돌려 열여섯 개가 모두 빨개졌다 (B-18
	 * 실측). 끼워넣기는 모두 {@link 끼워넣기#확인한다} 를 지났고 마지막 단언에서 빨개졌다.
	 * <ul>
	 * <li>증가의 끼워넣기 여덟(수정 넷, 삭제 넷) — 1 이어야 할 집계가 0 이었다. 검증표 첫
	 * 줄(수정과 댓글 작성)도 그중 하나다
	 * <li>감소의 끼워넣기 여섯(수정 셋, 삭제 셋) — 0 이어야 할 집계가 1 이었다
	 * <li>문장 모양 둘 — 수정과 삭제가 같은 문장을 냈다: {@code update post set attachment_count=?,
	 * category=?,comment_count=?,content=?,deleted=?,like_count=?,title=?,updated_at=?,
	 * view_count=?,writer_id=?,writer_nickname=? where id=?}
	 * </ul>
	 *
	 * <p>고친 수단과 그 이유, 택하지 않은 수단을 잰 값은 {@link Post} 의 클래스 주석에 있다.
	 *
	 * <h2>강제하는 지점 — 수정·삭제의 {@code update post} 가 발행되기 직전</h2>
	 *
	 * <p>{@link 조회수_증가의_모양과_동시성} 과 같은 수단이다. {@link StatementRecorder} 의 훅이
	 * 수정·삭제의 {@code update post} 직전에 집계를 바꾸는 쓰기를 <b>다른 스레드로 커밋까지</b>
	 * 돌린다. 그 시점에 수정·삭제는 {@code post} 를 읽었고 아직 쓰지 않았다 — 그 문장은 2026-12-09 B-40 부터
	 * 수정·삭제의 조건부 UPDATE({@code PostRepository.updateIfActive}·{@code softDeleteIfActive})다. B-40 전에는
	 * 수정은 커밋의 flush 에서, 삭제는 {@code softDeleteByPostId} 의 {@code flushAutomatically} 에서 더티 체킹의
	 * UPDATE 로 그 문장을 냈다.
	 * 같은 스레드로 부르면 끼운 쓰기가 수정·삭제의 트랜잭션에 참여해 따로 커밋되지 않는다.
	 *
	 * <p>이 중첩 클래스의 {@code writerId} 는 981~989 를 쓴다. 바깥 클래스의 {@code @AfterEach}
	 * 는 그 대역을 지우지 않으므로 여기서 지운다. {@code comment.post_id} 에 FK 가 있으므로
	 * ({@code fk_comment_post_id}) 댓글을 먼저 지운다.
	 */
	@Nested
	@DisplayName("글 수정·삭제가 집계 컬럼을 싣지 않고 끼워넣은 집계 증감을 지우지 않는다")
	@ContextConfiguration(classes = PostServiceTest.StatementRecorderConfig.class)
	class 수정_삭제와_집계_끼워넣기 {

		private static final long 작성자 = 981L;

		/** 끼워넣는 댓글 작성의 주체다. 글 작성자와 다른 계정이다. */
		private static final long 댓글_작성자 = 982L;

		/** 끼운 쓰기를 기다리는 한도. 넘으면 강제가 일어나지 않은 것이므로 시끄럽게 터진다. */
		private static final int 끼워넣기_한도_초 = 10;

		/** 수정·삭제가 발행한 {@code update post} 에 없어야 하는 컬럼이다 (완료 기준의 넷). */
		private static final String[] 집계_컬럼 = {
				"view_count", "comment_count", "like_count", "attachment_count"};

		@Autowired
		private PostService postService;

		@Autowired
		private PostRepository postRepository;

		/** 검증표의 수정·댓글 작성 끼워넣기에서 끼우는 쓰기의 주체다. 스스로 커밋한다. */
		@Autowired
		private CommentService commentService;

		/** 바깥 클래스의 {@code @MockitoBean} 이 이 컨텍스트에도 상속된다. */
		@Autowired
		private MemberClient memberClient;

		@Autowired
		private JdbcTemplate jdbcTemplate;

		/**
		 * <b>수정·삭제의 트랜잭션에 묶이지 않은 커넥션</b>을 얻는 자리다 — 이유는
		 * {@link 조회수_증가의_모양과_동시성} 의 같은 필드에 있다.
		 */
		@Autowired
		private DataSource dataSource;

		/** 좁은 UPDATE 를 끼울 때 그 쓰기가 자기 트랜잭션으로 커밋되게 연다. */
		@Autowired
		private PlatformTransactionManager transactionManager;

		@Autowired
		private StatementRecorder 발행된_문장;

		@AfterEach
		void 픽스처_정리() {
			this.발행된_문장.비운다();
			this.jdbcTemplate.update("DELETE FROM comment WHERE post_id IN "
					+ "(SELECT id FROM post WHERE writer_id BETWEEN 981 AND 989)");
			this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 981 AND 989");
		}

		/**
		 * 검증표 <b>"글 수정이 {@code post} 를 읽은 뒤, 수정이 flush 되기 전에 댓글 작성(좁은
		 * UPDATE)이 커밋된다 → {@code comment_count} 가 그 증가를 유지한다. 수단을 빼면
		 * 깨진다"</b>.
		 *
		 * <p>끼우는 쓰기는 실제 댓글 작성 경로({@code CommentService.create})다. 마지막 단언 앞의
		 * 단언들은 그것이 공허해지는 경우를 막는다 — 끼워넣기가 일어났는지, 끼운 쓰기가 수정의
		 * 쓰기 전에 따로 커밋됐는지({@link 끼워넣기#확인한다}), 댓글 행이 활성으로 남았는지, 수정이
		 * 실제로 {@code post} 를 바꾸었는지(바꾸지 않았다면 덮어쓸 수도 없다).
		 */
		@Test
		@DisplayName("글 수정 도중에 댓글 작성이 커밋되어도 comment_count 가 그 증가를 유지한다")
		void 수정이_끼워넣은_댓글_작성의_증가를_지우지_않는다() {
			given(this.memberClient.findActiveNickname(댓글_작성자)).willReturn(MEMBER_NICKNAME);
			Post post = 게시글을_만든다();
			끼워넣기 기록 = 다음_post_UPDATE_직전에_끼운다(post.getId(), "comment_count", 1,
					() -> this.commentService.create(post.getId(), 댓글_작성자,
							new CommentCreateRequest("끼워넣은 댓글", null)));

			this.postService.update(
					post.getId(), user(작성자), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

			기록.확인한다();
			assertThat(커밋된_활성_댓글_수(post.getId()))
					.as("끼워넣은 댓글 행이 활성으로 남아 있다 — 집계가 이 수와 같아야 한다 "
							+ "(sp-docs/domain-model.md §6)")
					.isEqualTo(1);
			assertThat(커밋된_제목(post.getId()))
					.as("수정이 post 를 바꾸지 않았으면 아래 단언이 공허해진다")
					.isEqualTo("바뀐 제목");
			assertThat(커밋된_값(post.getId(), "comment_count"))
					.as("글 수정이 그 사이에 커밋된 comment_count 증가를 지우지 않는다 "
							+ "(sp-docs/plan/phase2-board.md B-18)")
					.isEqualTo(1);
		}

		/**
		 * 검증표 <b>"같은 끼워넣기를 {@code view_count}·{@code like_count}·
		 * {@code attachment_count} 의 좁은 UPDATE 로 → 같음"</b>. 문장은 {@code PostRepository} 의
		 * 것을 직접 부른다. {@code comment_count} 는
		 * {@link #수정이_끼워넣은_댓글_작성의_증가를_지우지_않는다()} 가 실제 댓글 작성으로 본다.
		 */
		@ParameterizedTest(name = "{0}")
		@EnumSource(value = 집계.class, names = {"VIEW_COUNT", "LIKE_COUNT", "ATTACHMENT_COUNT"})
		@DisplayName("글 수정 도중에 집계의 좁은 UPDATE 가 커밋되어도 그 증가가 남는다")
		void 수정이_끼워넣은_집계_증가를_지우지_않는다(집계 대상) {
			Post post = 게시글을_만든다();
			끼워넣기 기록 = 다음_post_UPDATE_직전에_끼운다(post.getId(), 대상.컬럼, 1,
					() -> 좁은_UPDATE_를_커밋한다(대상.컬럼, 대상.좁은_증가, post.getId()));

			this.postService.update(
					post.getId(), user(작성자), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

			기록.확인한다();
			assertThat(커밋된_제목(post.getId()))
					.as("수정이 post 를 바꾸지 않았으면 아래 단언이 공허해진다")
					.isEqualTo("바뀐 제목");
			assertThat(커밋된_값(post.getId(), 대상.컬럼))
					.as("글 수정이 그 사이에 커밋된 " + 대상.컬럼 + " 증가를 지우지 않는다 "
							+ "(sp-docs/plan/phase2-board.md B-18)")
					.isEqualTo(1);
		}

		/**
		 * 검증표 <b>"글 삭제와 집계 증가의 끼워넣기 → 같음"</b>. 완료 기준이 집계마다를 요구하므로
		 * 넷 모두 본다.
		 *
		 * <p>삭제는 {@code comment_count} 를 그대로 둔다 (sp-docs/domain-model.md §5 의 표) — 그래서
		 * 끼운 증가가 그대로 남는 것이 기대값이다. 증가의 좁은 UPDATE 는 모두 {@code deleted = false} 를
		 * 조건으로 갖지만(2026-12-08 B-36 부터 {@code comment_count} 도, 2026-12-14 B-43 부터 {@code view_count} 도),
		 * 끼우는 시점에 삭제는 아직 쓰지 않았으므로 1 행이다 — {@link 끼워넣기#확인한다} 가 그것을 본다.
		 */
		@ParameterizedTest(name = "{0}")
		@EnumSource(집계.class)
		@DisplayName("글 삭제 도중에 집계의 좁은 UPDATE 가 커밋되어도 그 증가가 남는다")
		void 삭제가_끼워넣은_집계_증가를_지우지_않는다(집계 대상) {
			Post post = 게시글을_만든다();
			끼워넣기 기록 = 다음_post_UPDATE_직전에_끼운다(post.getId(), 대상.컬럼, 1,
					() -> 좁은_UPDATE_를_커밋한다(대상.컬럼, 대상.좁은_증가, post.getId()));

			this.postService.delete(post.getId(), user(작성자));

			기록.확인한다();
			assertThat(커밋된_삭제_여부(post.getId()))
					.as("삭제가 post 를 바꾸지 않았으면 아래 단언이 공허해진다")
					.isTrue();
			assertThat(커밋된_값(post.getId(), 대상.컬럼))
					.as("글 삭제가 그 사이에 커밋된 " + 대상.컬럼 + " 증가를 지우지 않는다 "
							+ "(sp-docs/plan/phase2-board.md B-18)")
					.isEqualTo(1);
		}

		/**
		 * 완료 기준 「수정·삭제와 집계 증감을 끼워넣어도 증감이 남는다」 의 <b>감소</b> 쪽이다.
		 * 검증표의 끼워넣기는 모두 증가라서 따로 둔다. 감소 문장이 있는 셋을 본다 —
		 * {@code view_count} 에는 감소 문장이 없다.
		 *
		 * <p>집계를 1 로 커밋해 두고 시작한다. 그래야 끼운 감소가 만든 0 과, 수정이 읽어 둔 1 을
		 * 다시 쓴 결과가 갈린다.
		 */
		@ParameterizedTest(name = "{0}")
		@EnumSource(value = 집계.class, names = {"COMMENT_COUNT", "LIKE_COUNT", "ATTACHMENT_COUNT"})
		@DisplayName("글 수정 도중에 집계의 좁은 감소가 커밋되어도 그 감소가 남는다")
		void 수정이_끼워넣은_집계_감소를_되돌리지_않는다(집계 대상) {
			Post post = 집계가_1_인_게시글을_만든다(대상);
			끼워넣기 기록 = 다음_post_UPDATE_직전에_끼운다(post.getId(), 대상.컬럼, 0,
					() -> 좁은_UPDATE_를_커밋한다(대상.컬럼, 대상.좁은_감소, post.getId()));

			this.postService.update(
					post.getId(), user(작성자), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

			기록.확인한다();
			assertThat(커밋된_제목(post.getId()))
					.as("수정이 post 를 바꾸지 않았으면 아래 단언이 공허해진다")
					.isEqualTo("바뀐 제목");
			assertThat(커밋된_값(post.getId(), 대상.컬럼))
					.as("글 수정이 그 사이에 커밋된 " + 대상.컬럼 + " 감소를 되돌리지 않는다 "
							+ "(sp-docs/plan/phase2-board.md B-18)")
					.isZero();
		}

		/** {@link #수정이_끼워넣은_집계_감소를_되돌리지_않는다(집계)} 와 같은 감소의 끼워넣기를 글 삭제로. */
		@ParameterizedTest(name = "{0}")
		@EnumSource(value = 집계.class, names = {"COMMENT_COUNT", "LIKE_COUNT", "ATTACHMENT_COUNT"})
		@DisplayName("글 삭제 도중에 집계의 좁은 감소가 커밋되어도 그 감소가 남는다")
		void 삭제가_끼워넣은_집계_감소를_되돌리지_않는다(집계 대상) {
			Post post = 집계가_1_인_게시글을_만든다(대상);
			끼워넣기 기록 = 다음_post_UPDATE_직전에_끼운다(post.getId(), 대상.컬럼, 0,
					() -> 좁은_UPDATE_를_커밋한다(대상.컬럼, 대상.좁은_감소, post.getId()));

			this.postService.delete(post.getId(), user(작성자));

			기록.확인한다();
			assertThat(커밋된_삭제_여부(post.getId()))
					.as("삭제가 post 를 바꾸지 않았으면 아래 단언이 공허해진다")
					.isTrue();
			assertThat(커밋된_값(post.getId(), 대상.컬럼))
					.as("글 삭제가 그 사이에 커밋된 " + 대상.컬럼 + " 감소를 되돌리지 않는다 "
							+ "(sp-docs/plan/phase2-board.md B-18)")
					.isZero();
		}

		/**
		 * 검증표 <b>"수정·삭제가 발행한 {@code update post} → 집계 컬럼이 없다"</b> 중 수정.
		 *
		 * <p>{@code hasSize(1)} 은 수집기가 꽂히지 않아 빈 목록인 경우를 막는다. 바뀐 컬럼이 실린
		 * 것을 함께 보는 것은 그 문장이 수정의 것인지 확인하려는 것이다.
		 */
		@Test
		@DisplayName("글 수정이 발행한 post UPDATE 에 집계 컬럼이 없다")
		void 수정의_UPDATE_는_집계를_싣지_않는다() {
			Post post = 게시글을_만든다();
			this.발행된_문장.비운다();

			this.postService.update(
					post.getId(), user(작성자), new PostUpdateRequest("바뀐 제목", "바뀐 본문", null));

			List<String> post_UPDATE = this.발행된_문장.발행된_post_UPDATE();
			assertThat(post_UPDATE)
					.as("수집기가 꽂히지 않았으면 빈 목록이다")
					.hasSize(1);
			assertThat(post_UPDATE.get(0))
					.as("수정이 바꾼 컬럼은 실린다")
					.contains("title", "content");
			assertThat(post_UPDATE.get(0))
					.as("엔티티 갱신이 집계 컬럼을 싣지 않는다 (sp-docs/domain-model.md §6)")
					.doesNotContain(집계_컬럼);
		}

		/** 검증표 <b>"수정·삭제가 발행한 {@code update post} → 집계 컬럼이 없다"</b> 중 삭제. */
		@Test
		@DisplayName("글 삭제가 발행한 post UPDATE 에 집계 컬럼이 없다")
		void 삭제의_UPDATE_는_집계를_싣지_않는다() {
			Post post = 게시글을_만든다();
			this.발행된_문장.비운다();

			this.postService.delete(post.getId(), user(작성자));

			List<String> post_UPDATE = this.발행된_문장.발행된_post_UPDATE();
			assertThat(post_UPDATE)
					.as("수집기가 꽂히지 않았으면 빈 목록이다")
					.hasSize(1);
			assertThat(post_UPDATE.get(0))
					.as("삭제가 바꾼 컬럼은 실린다")
					.contains("deleted");
			assertThat(post_UPDATE.get(0))
					.as("엔티티 갱신이 집계 컬럼을 싣지 않는다 (sp-docs/domain-model.md §6)")
					.doesNotContain(집계_컬럼);
		}

		/**
		 * 다음 {@code update post} 가 발행되기 직전에 {@code 끼울_쓰기} 를 다른 스레드로 커밋까지
		 * 돌리고, 이어서 묶이지 않은 커넥션으로 {@code 컬럼} 을 읽어 둔다. {@code 끼운_뒤_값} 은 끼운
		 * 쓰기가 커밋된 뒤의 {@code 컬럼} 값이다 — {@link 끼워넣기#확인한다} 가 읽어 둔 값과 대조한다.
		 *
		 * <p>끼운 쓰기도 {@code update post} 를 발행하므로 훅을 한 번만 돌린다 —
		 * {@link 조회수_증가의_모양과_동시성} 의 같은 자리와 같은 이유다.
		 */
		private 끼워넣기 다음_post_UPDATE_직전에_끼운다(
				Long postId, String 컬럼, long 끼운_뒤_값, Runnable 끼울_쓰기) {
			끼워넣기 기록 = new 끼워넣기(끼운_뒤_값);
			this.발행된_문장.훅을_건다(sql -> sql.startsWith("update post"), () -> {
				if (기록.끼워넣었다.compareAndSet(false, true)) {
					기록.실패.set(다른_스레드에서_커밋까지_돌린다(끼울_쓰기));
					기록.쓰기_전_값.set(묶이지_않은_커넥션으로_읽는다(postId, 컬럼));
				}
			});
			return 기록;
		}

		/**
		 * {@code PostRepository} 의 좁은 UPDATE 하나를 <b>자기 트랜잭션으로</b> 커밋한다. 영향 행
		 * 수가 1 이 아니면 터진다 — 증감이 일어나지 않았으면 끼워넣기가 아무것도 만들지 않는다.
		 */
		private void 좁은_UPDATE_를_커밋한다(
				String 컬럼, ToIntBiFunction<PostRepository, Long> 문장, Long postId) {
			Integer 영향_행 = new TransactionTemplate(this.transactionManager)
					.execute(status -> 문장.applyAsInt(this.postRepository, postId));
			if (영향_행 == null || 영향_행 != 1) {
				throw new IllegalStateException(컬럼 + " 의 좁은 UPDATE 가 1 행이 아니다: " + 영향_행);
			}
		}

		/** 집계를 좁은 증가로 1 로 커밋해 둔 게시글. 감소의 끼워넣기가 쓴다. */
		private Post 집계가_1_인_게시글을_만든다(집계 대상) {
			Post post = 게시글을_만든다();
			좁은_UPDATE_를_커밋한다(대상.컬럼, 대상.좁은_증가, post.getId());
			return post;
		}

		/** 쓰기를 다른 스레드에서 커밋까지 돌리고 실패를 돌려준다 (없으면 {@code null}). */
		private Throwable 다른_스레드에서_커밋까지_돌린다(Runnable 쓰기) {
			AtomicReference<Throwable> 실패 = new AtomicReference<>();
			Thread 스레드 = new Thread(() -> {
				try {
					쓰기.run();
				}
				catch (Throwable ex) {
					실패.set(ex);
				}
			});
			스레드.start();
			try {
				스레드.join(끼워넣기_한도_초 * 1000L);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return ex;
			}
			if (스레드.isAlive()) {
				스레드.interrupt();
				return new IllegalStateException("끼운 쓰기가 한도 안에 커밋되지 않았다");
			}
			return 실패.get();
		}

		/**
		 * {@code 컬럼} 을 <b>수정·삭제의 트랜잭션에 묶이지 않은 커넥션</b>으로 읽는다. 커밋된 값만
		 * 보여야 "끼운 쓰기가 수정·삭제의 쓰기 전에 따로 커밋했다" 가 관측된다.
		 */
		private long 묶이지_않은_커넥션으로_읽는다(Long postId, String 컬럼) {
			try (Connection 묶이지_않은_커넥션 = this.dataSource.getConnection();
					PreparedStatement 문장 = 묶이지_않은_커넥션.prepareStatement(
							"SELECT " + 컬럼 + " FROM post WHERE id = ?")) {
				문장.setLong(1, postId);
				try (ResultSet 결과 = 문장.executeQuery()) {
					if (!결과.next()) {
						throw new IllegalStateException("픽스처 게시글이 없다: " + postId);
					}
					return 결과.getLong(1);
				}
			}
			catch (SQLException ex) {
				throw new IllegalStateException("묶이지 않은 커넥션으로 " + 컬럼 + " 을 읽지 못했다", ex);
			}
		}

		private Post 게시글을_만든다() {
			return this.postRepository.saveAndFlush(Post.builder()
					.writerId(작성자)
					.writerNickname("글작성자")
					.title("원래 제목")
					.content("원래 본문")
					.build());
		}

		/** JPA 를 거치지 않고 커밋된 값을 읽는다. 다른 스레드가 커밋한 것을 봐야 한다. */
		private long 커밋된_값(Long postId, String 컬럼) {
			Long value = this.jdbcTemplate.queryForObject(
					"SELECT " + 컬럼 + " FROM post WHERE id = ?", Long.class, postId);
			return value == null ? -1 : value;
		}

		private String 커밋된_제목(Long postId) {
			return this.jdbcTemplate.queryForObject(
					"SELECT title FROM post WHERE id = ?", String.class, postId);
		}

		private boolean 커밋된_삭제_여부(Long postId) {
			return Boolean.TRUE.equals(this.jdbcTemplate.queryForObject(
					"SELECT deleted FROM post WHERE id = ?", Boolean.class, postId));
		}

		private int 커밋된_활성_댓글_수(Long postId) {
			Integer count = this.jdbcTemplate.queryForObject(
					"SELECT COUNT(*) FROM comment WHERE post_id = ? AND deleted = FALSE",
					Integer.class, postId);
			return count == null ? 0 : count;
		}

		/** 한 번의 끼워넣기가 남긴 관측. {@link #확인한다} 가 끼워넣기 자체를 단언한다. */
		private static final class 끼워넣기 {

			private final AtomicBoolean 끼워넣었다 = new AtomicBoolean();

			private final AtomicReference<Throwable> 실패 = new AtomicReference<>();

			/** 끼운 쓰기가 커밋된 뒤의 값이다. */
			private final long 끼운_뒤_값;

			/** -1 은 "훅이 읽지 않았다" 다. 읽지 않았으면 그 값으로 빨개진다. */
			private final AtomicLong 쓰기_전_값 = new AtomicLong(-1);

			끼워넣기(long 끼운_뒤_값) {
				this.끼운_뒤_값 = 끼운_뒤_값;
			}

			void 확인한다() {
				assertThat(this.끼워넣었다)
						.as("수정·삭제가 post 를 바꾸는 문장을 발행하지 않았으면 끼워넣기가 일어나지 않는다")
						.isTrue();
				assertThat(this.실패.get())
						.as("끼운 쓰기가 실패하면 뒤의 단언은 덮어쓰기를 보는 것이 아니다")
						.isNull();
				assertThat(this.쓰기_전_값.get())
						.as("수정·삭제의 쓰기가 나가기 전에, 그 트랜잭션에 묶이지 않은 커넥션에서 이미 "
								+ "끼운 쓰기의 결과다 — 그 변경은 다른 트랜잭션이 따로 커밋한 것이다")
						.isEqualTo(this.끼운_뒤_값);
			}

		}

	}

	/**
	 * B-18 의 끼워넣기가 바꾸는 집계와 그 좁은 UPDATE. 문장은 {@code PostRepository} 의 것이다
	 * (sp-docs/plan/phase2-board.md B-18 의 검증표).
	 */
	enum 집계 {

		/** {@code view_count} 에는 감소 문장이 없다. */
		VIEW_COUNT("view_count", PostRepository::increaseViewCount, null),

		COMMENT_COUNT("comment_count",
				PostRepository::increaseCommentCount, PostRepository::decreaseCommentCount),

		LIKE_COUNT("like_count", PostRepository::increaseLikeCount, PostRepository::decreaseLikeCount),

		/**
		 * 상한은 이 끼워넣기의 대상이 아니다 — 판정에 끼지 않게 {@code int} 의 최댓값을 준다.
		 * 상한의 정책값을 여기 옮겨 적지 않는다.
		 */
		ATTACHMENT_COUNT("attachment_count",
				(repository, id) -> repository.increaseAttachmentCount(id, Integer.MAX_VALUE),
				PostRepository::decreaseAttachmentCount);

		private final String 컬럼;

		private final ToIntBiFunction<PostRepository, Long> 좁은_증가;

		private final ToIntBiFunction<PostRepository, Long> 좁은_감소;

		집계(String 컬럼, ToIntBiFunction<PostRepository, Long> 좁은_증가,
				ToIntBiFunction<PostRepository, Long> 좁은_감소) {
			this.컬럼 = 컬럼;
			this.좁은_증가 = 좁은_증가;
			this.좁은_감소 = 좁은_감소;
		}

	}

	/**
	 * sp-docs/plan/phase2-board.md <b>B-40</b> 의 검증표 ①~⑧ 이다 — 글 수정·삭제의 확인과 쓰기 사이의 창
	 * (sp-docs/requirements/board.md §5 규칙 11, sp-docs/domain-model.md §6 의 글 수정·삭제 흐름, 2026-12-09
	 * {@code D-54}). 순차의 판정 순서와 거부 응답은 이 클래스 밖의 B-07·B-19 테스트가 그대로 보고(예:
	 * {@code 타인의_삭제된_글_수정은_P001}), 수정의 응답 키 집합은 {@code PostControllerTest} 가 본다.
	 *
	 * <h2>무엇을 고쳤나</h2>
	 *
	 * <p>수정·삭제는 글을 잠그지 않고 읽어 판정한 뒤 엔티티를 고쳐 더티 체킹으로 썼다. B-18 의 {@code @DynamicUpdate}
	 * 로 그 UPDATE 는 바뀐 컬럼만 실었지만 {@code where} 에 {@code id} 만 걸어, 판정 뒤 쓰기 전에 지워진 글에 썼다 —
	 * 수정은 200 으로 답하며 지운 글의 제목·내용을 바꿨고, 같은 글을 지우는 두 요청은 둘 다 204 였으며 나중에 쓴 쪽도
	 * 연쇄의 문장을 다시 냈다. 고친 모양은 0) 잠그지 않는 확인(404 {@code P001} → 403 {@code P002} → 403
	 * {@code P003}) 뒤 1) {@code deleted = false} 를 조건으로 건 UPDATE 하나이고, 1) 이 0 행이면 404 {@code P001} 이며
	 * 삭제는 연쇄를 내지 않는다 ({@code PostService.update}·{@code delete}, {@code PostRepository.updateIfActive}·
	 * {@code softDeleteIfActive}).
	 *
	 * <h2>고치기 전의 코드에서 잰 값</h2>
	 *
	 * <p>완료 기준 「고치기 전에 검증표 ①~③·⑥ 과 ⑧ 의 같은 내용 줄이 지금 코드에서 단언의 실패로 빨간 것을 보았다」
	 * 의 기록이다 — sp-board {@code 90af6a6} 의 main 코드에 이 클래스를 넣어 전체 스위트를 돌렸고, 924 중 이 클래스의
	 * 열(① 둘·② 셋·③ 둘·⑥ 둘·⑧ 의 같은 내용)이 단언의 실패로 빨갛고 나머지는 녹색이었다. 변이표의 첫 줄로 사본에서
	 * 다시 돌려도 같았다 (B-40 실측).
	 * <ul>
	 * <li>①·② — 수정이 200, 삭제가 204 였다(거부 단언이 빨갰다). 그 단언이 끝 상태 단언보다 앞이라 끝 상태는 이
	 * 클래스가 보지 않았다 — 지운 글의 제목·내용이 바뀐 것과 진 삭제가 연쇄의 문장을 낸 것은 2026-12-09 {@code D-54}
	 * 가 쟀다
	 * <li>③ — 같다. 가드는 녹색이었다 — 수정·삭제의 UPDATE 가 끼운 삭제의 커밋을 기다린 뒤 썼다
	 * <li>⑥ — 쓰기가 수정은 {@code update post set content=?,title=? where id=?}, 삭제는
	 * {@code update post set deleted=? where id=?} 였다 (더티 체킹 — 작성과 같은 초 안이라 {@code updated_at} 이
	 * 실리지 않았다). {@code where} 에 {@code deleted} 가 없다
	 * <li>⑧ 의 같은 내용 — {@code updated_at} 이 과거로 둔 값 그대로였다 (UPDATE 가 없다)
	 * <li>④·⑤·⑦ 과 ⑧ 의 나머지 — 녹색
	 * </ul>
	 *
	 * <h2>고친 뒤의 변이 — 어느 단언이 무엇을 잡나</h2>
	 *
	 * <p>sp-docs/plan/phase2-board.md B-40 의 변이표를 사본에 하나씩 넣고 전체 스위트를 돌린 결과다 (B-40 실측 — 표의
	 * 칸과 모두 같았다). 잡은 테스트만 적는다. 고친 코드에서 1) 이 H2 에 낸 문장은 수정이
	 * {@code update post p1_0 set title=?,content=?,category=coalesce(?,p1_0.category),updated_at=? where p1_0.id=? and
	 * p1_0.deleted=false}, 삭제가 {@code update post p1_0 set deleted=true,updated_at=? where p1_0.id=? and
	 * p1_0.deleted=false} 다.
	 * <ul>
	 * <li>1) 의 0 행을 무시한다 — ①~③(수정 200·삭제 204)
	 * <li>수정의 1) 의 비우기({@code clearAutomatically})를 뺀다 — ⑥ 의 수정(쓰기가 둘이다 — 1) 뒤에 커밋 때의
	 * {@code update post set content=?,title=? where id=?})
	 * <li>수정의 1) 앞에서 관리 상태의 엔티티를 고친다 — ⑥ 의 수정(1) 앞에 자동 flush 의
	 * {@code update post set content=?,title=? where id=?} 가 나간다)
	 * <li>수정의 1) 이 {@code updated_at} 을 싣지 않는다 — ⑥ 의 수정({@code set} 이 {@code title}·{@code content}·
	 * {@code category} 뿐), ⑧ 의 고친다·같은 내용({@code updated_at} 이 그대로)
	 * <li>삭제의 1) 이 {@code updated_at} 을 싣지 않는다 — ⑥ 의 삭제({@code set} 이 {@code deleted} 뿐), ⑧ 의 지운다
	 * <li>작성자·공지 판정을 1) 뒤로 옮긴다 — ⑤ 의 남의 글 둘과 공지(거부가 {@code update post} 를 냈다가
	 * 되돌렸다 — 응답은 그대로다). 지운 글 둘은 0) 에서 거부되어 녹색이다
	 * <li>생략한 카테고리를 0) 이 읽은 값으로 채운다 — ⑦ 둘({@code FREE} 로 되돌렸다)
	 * </ul>
	 * 이 클래스 밖의 테스트는 B-18 의 {@code 수정의_UPDATE_는_집계를_싣지_않는다}(post UPDATE 가 하나다)가 비우기를 뺀
	 * 변이와 1) 앞에서 고친 변이에서 빨갰고, 나머지는 모든 변이에서 녹색이었다.
	 *
	 * <h2>⑤~⑧ 이 필요한 까닭</h2>
	 *
	 * <p>①~④ 는 응답과 끝 상태를 본다. 그것만으로는 변이가 산다 — 작성자·공지 판정을 1) 뒤로 옮기면 거부의 응답은
	 * 그대로이고 그 거부가 {@code update post} 를 냈다가 되돌린다(⑤ 가 잡는다). 1) 의 비우기를 빼거나 1) 앞에서 관리
	 * 상태의 엔티티를 고치면 조건 없는 UPDATE 가 하나 더 나가지만 경합에서는 되돌아가거나 그 행의 락을 쥔 채라
	 * 응답과 끝 상태가 같다(⑥). 1) 이 {@code updated_at} 을 싣지 않으면 응답과 제목·내용·{@code deleted} 가 같다
	 * (⑥·⑧). 생략한 카테고리를 0) 의 값으로 채우면 순차의 응답과 상태가 같다(⑦).
	 *
	 * <h2>끼워넣기 — 고치거나 지우는 스레드의 {@code update post} 직전</h2>
	 *
	 * <p>{@link StatementRecorder} 가 {@code update post} 를 보면 그 스레드에서 훅을 돌린다. 고친 구현에서는 1) 의 조건부
	 * UPDATE 이고, 고치기 전의 구현에서는 수정은 커밋 때, 삭제는 연쇄({@code softDeleteByPostId})의
	 * {@code flushAutomatically} 때 나가는 더티 체킹 UPDATE 다 — 어느 쪽이든 판정 읽기는 끝났고 아직 쓰기가 없는 자리라
	 * 같은 테스트를 두 구현에 그대로 돌린다. 끼운 수정·삭제도 {@code update post} 를 내므로 고치거나 지우는 스레드에서만
	 * 끼운다 — {@link 수정_삭제와_집계_끼워넣기} 가 훅을 한 번만 돌리는 것과 같은 까닭이다. ①·②·④·⑦ 은 끼운 일을 다른
	 * 스레드에서 커밋까지 돌린다. ③ 과 ④·⑦ 의 미룬 쪽은 끼운 일을 다른 스레드의 바깥 트랜잭션에서 쓰게 하고 커밋을
	 * {@link #커밋_지연_밀리초} 미룬다 — 고치거나 지우는 쪽의 {@code update post} 가 그 사이에 나가 그 행의 락을 기다린다.
	 * H2 의 잠금 대기 한도(2000 ms — H2 2.3.232 의 {@code Constants.INITIAL_LOCK_TIMEOUT}) 안이다.
	 *
	 * <p>픽스처 글의 {@code writerId} 는 1391~1399 를 쓴다. 2026-12-09 에 소스 전체에서 1381~1399 의 수를 쓰는 곳이 없는
	 * 것을 확인하고 골랐다. 바깥 클래스의 {@code @AfterEach} 가 지우는 대역이 아니므로 여기서 지운다. 답글을 두지 않으므로
	 * 댓글을 먼저 지우고 글을 지운다({@code fk_comment_post_id}).
	 */
	@Nested
	@DisplayName("글 수정·삭제 — post 의 쓰기는 deleted 를 조건으로 건 UPDATE 하나이고 확인 뒤 지워진 글에 쓰지 않는다")
	@ContextConfiguration(classes = PostServiceTest.StatementRecorderConfig.class)
	class 수정_삭제의_조건부_쓰기 {

		/** 이 클래스의 글을 모두 쓰는 계정. 수정과 작성자의 삭제도 이 계정이 한다. */
		private static final long 작성자 = 1391L;

		/** 남의 글을 고치거나 지우려는 계정 — ⑤ 의 {@code P002}. 글을 쓰지 않는다. */
		private static final long 남 = 1392L;

		/** 남의 글을 지울 수 있는 계정 (sp-docs/security.md §5.2). 글을 쓰지 않는다. */
		private static final long 관리자 = 1393L;

		private static final String 원래_제목 = "원래 제목";

		private static final String 원래_본문 = "원래 본문";

		/** ⑧ 이 {@code updated_at} 을 두는 과거 시각. */
		private static final LocalDateTime 과거_시각 = LocalDateTime.of(2026, 3, 1, 12, 0, 0);

		/** 끼운 일을 기다리는 한도. 넘으면 끼워넣기가 일어나지 않은 것이므로 터진다. */
		private static final int 대기_한도_초 = 10;

		/**
		 * 미룬 끼워넣기에서 끼운 일이 훅이 돌아간 뒤 커밋을 미루는 시간. 고치거나 지우는 쪽의 {@code update post} 가 그
		 * 사이에 나가 그 행의 락을 기다린다. H2 의 잠금 대기 한도(2000 ms)보다 넉넉히 짧아야 기다리는 쪽이 시간 초과로
		 * 끝나지 않는다.
		 */
		private static final long 커밋_지연_밀리초 = 500;

		@Autowired
		private PostService postService;

		@Autowired
		private PostRepository postRepository;

		@Autowired
		private CommentRepository commentRepository;

		/** 미룬 끼워넣기의 바깥 트랜잭션을 연다. */
		@Autowired
		private PlatformTransactionManager transactionManager;

		@Autowired
		private JdbcTemplate jdbcTemplate;

		/**
		 * <b>고치거나 지우는 쪽의 트랜잭션에 묶이지 않은 커넥션</b>을 얻는 자리다 — 끼운 일이 커밋한 값을 그 트랜잭션
		 * 밖에서 읽는다. 이유는 {@link 조회수_증가의_모양과_동시성} 의 같은 필드에 있다.
		 */
		@Autowired
		private DataSource dataSource;

		@Autowired
		private StatementRecorder 발행된_문장;

		@AfterEach
		void 픽스처_정리() {
			this.발행된_문장.비운다();
			this.jdbcTemplate.update("DELETE FROM comment WHERE post_id IN "
					+ "(SELECT id FROM post WHERE writer_id BETWEEN 1391 AND 1399)");
			this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 1391 AND 1399");
		}

		// --- 창에 끼워 넣는 측정 ---

		/**
		 * 검증표 <b>①「수정의 판정 읽기 뒤 {@code update post} 직전에, 다른 스레드가 실제 삭제 경로로 같은 글을 지우고
		 * 커밋한다 — 작성자의 삭제와 ADMIN 의 삭제」 → 404 {@code P001}. 그 글은 {@code deleted} 이고 제목·내용·카테고리가
		 * 처음 그대로이며 하위 댓글이 지워졌다</b> (sp-docs/requirements/board.md §5 규칙 11). 끝 상태는
		 * {@link #끼운_삭제가_이긴_끝_상태다} 가 본다. 수정은 카테고리도 바꾼다 — 그래야 「카테고리가 처음 그대로」 가
		 * 수정의 쓰기를 가른다.
		 */
		@ParameterizedTest(name = "끼우는 삭제 {0}")
		@ValueSource(strings = {"작성자", "ADMIN"})
		@DisplayName("수정의 판정 뒤 update post 직전에 그 글이 지워지면 404 P001 이고 지운 글의 제목·내용·카테고리가 그대로다")
		void 판정_뒤에_지워진_글은_고치지_않는다(String 끼우는_이) {
			Post post = 댓글_둘인_글을_만든다();
			끼운_쓰기 끼운_삭제 = update_post_직전에_끼운다(post.getId(),
					() -> this.postService.delete(post.getId(), 계정(끼우는_이)));

			Throwable 거부 = catchThrowable(() -> 고친다(post, "창 안의 제목", "창 안의 본문", PostCategory.QNA));

			assertThat(끼운_삭제.끝났다)
					.as("글 삭제가 수정의 판정 뒤, update post 전에 커밋돼야 이 측정이 창을 본다. 수정이 던진 것: %s", 거부)
					.isTrue();
			끼운_삭제가_이긴_끝_상태다(post, 끼운_삭제.커밋한_updated_at.get(), 거부);
		}

		/**
		 * 검증표 <b>②「삭제의 판정 읽기 뒤 {@code update post} 직전에, 다른 스레드가 실제 삭제 경로로 같은 글을 지우고
		 * 커밋한다 — 작성자 둘, 작성자와 ADMIN」 → 404 {@code P001}. 모은 문장의 {@code update comment} 는 끼운 삭제의
		 * 하나다 — 진 쪽은 연쇄를 내지 않는다</b> (sp-docs/requirements/board.md §5 규칙 11). 작성자와 ADMIN 은 두 차례를
		 * 다 본다.
		 */
		@ParameterizedTest(name = "지우는 이 {0}, 끼우는 이 {1}")
		@CsvSource({"작성자, 작성자", "작성자, ADMIN", "ADMIN, 작성자"})
		@DisplayName("삭제의 판정 뒤 update post 직전에 그 글이 지워지면 404 P001 이고 연쇄를 다시 내지 않는다")
		void 판정_뒤에_지워진_글은_다시_지우지_않는다(String 지우는_이, String 끼우는_이) {
			Post post = 댓글_둘인_글을_만든다();
			끼운_쓰기 끼운_삭제 = update_post_직전에_끼운다(post.getId(),
					() -> this.postService.delete(post.getId(), 계정(끼우는_이)));

			Throwable 거부 = catchThrowable(() -> this.postService.delete(post.getId(), 계정(지우는_이)));

			assertThat(끼운_삭제.끝났다)
					.as("글 삭제가 삭제의 판정 뒤, update post 전에 커밋돼야 이 측정이 창을 본다. 삭제가 던진 것: %s", 거부)
					.isTrue();
			끼운_삭제가_이긴_끝_상태다(post, 끼운_삭제.커밋한_updated_at.get(), 거부);
		}

		/**
		 * 검증표 <b>③「①·② 의 끼운 삭제가 쓰고 커밋하기 전에 수정·삭제의 {@code update post} 가 나간다」 → 그 커밋을
		 * 기다린 뒤 404 {@code P001}. 끝 상태는 ①·② 와 같다</b> — 이 테스트는 ① 의 수정이다. 끼운 삭제의 커밋이 훅이
		 * 돌아간 뒤라는 것과 수정이 그 커밋을 기다렸다는 것을 함께 본다 ({@link #끼운_쓰기를_기다린_뒤다}) — 끝 상태만
		 * 보면 커밋이 그 UPDATE 보다 먼저 된 실행도 녹색이라 ③ 이 조용히 ① 이 된다 (B-37 의 ③ 과 같은 까닭).
		 */
		@Test
		@DisplayName("끼운 글 삭제가 쓰고 커밋하기 전에 수정의 update post 가 나가면 그 커밋을 기다린 뒤 404 P001 이고 끝 상태가 같다")
		void 커밋_전의_삭제를_기다린_수정도_지운_글을_고치지_않는다() {
			Post post = 댓글_둘인_글을_만든다();
			미룬_커밋 끼운_삭제 = update_post_직전에_쓰고_커밋을_미룬다(post.getId(),
					() -> this.postService.delete(post.getId(), user(작성자)));

			Throwable 거부 = catchThrowable(() -> 고친다(post, "창 안의 제목", "창 안의 본문", PostCategory.QNA));
			long 수정이_끝난_시각 = System.nanoTime();

			끼운_쓰기를_기다린_뒤다(끼운_삭제, 수정이_끝난_시각, 거부);
			끼운_삭제가_이긴_끝_상태다(post, 끼운_삭제.쓴_updated_at.get(), 거부);
		}

		/**
		 * 검증표 <b>③</b> 의 ② 쪽 — 지우는 요청이 끼운 삭제(ADMIN)의 커밋을 기다린다. 나머지는
		 * {@link #커밋_전의_삭제를_기다린_수정도_지운_글을_고치지_않는다()} 와 같다.
		 */
		@Test
		@DisplayName("끼운 글 삭제가 쓰고 커밋하기 전에 삭제의 update post 가 나가면 그 커밋을 기다린 뒤 404 P001 이고 끝 상태가 같다")
		void 커밋_전의_삭제를_기다린_삭제도_다시_지우지_않는다() {
			Post post = 댓글_둘인_글을_만든다();
			미룬_커밋 끼운_삭제 = update_post_직전에_쓰고_커밋을_미룬다(post.getId(),
					() -> this.postService.delete(post.getId(), admin(관리자)));

			Throwable 거부 = catchThrowable(() -> this.postService.delete(post.getId(), user(작성자)));
			long 삭제가_끝난_시각 = System.nanoTime();

			끼운_쓰기를_기다린_뒤다(끼운_삭제, 삭제가_끝난_시각, 거부);
			끼운_삭제가_이긴_끝_상태다(post, 끼운_삭제.쓴_updated_at.get(), 거부);
		}

		/**
		 * 검증표 <b>④「반대 차례 — 삭제의 {@code update post} 직전에 다른 스레드가 같은 글을 고치고 커밋한다」 → 삭제
		 * 204, 끼운 수정 200. 끝 상태는 고친 제목·내용으로 지워진 글이고 하위 댓글이 지워졌다</b>. 끼운 수정은 글을 지우지
		 * 않으므로 삭제의 1) 이 1 행이다. 끼운 수정의 200 은 훅이 그것을 커밋까지 기다렸다는 것으로 본다 — 실패하면 훅이
		 * 터져 삭제가 그것으로 끝난다.
		 */
		@Test
		@DisplayName("삭제의 판정 뒤 update post 직전에 그 글이 고쳐지면 삭제는 그대로 지우고 고친 제목·내용으로 지워진 글이 된다")
		void 판정_뒤에_고쳐진_글도_지운다() {
			Post post = 댓글_둘인_글을_만든다();
			끼운_쓰기 끼운_수정 = update_post_직전에_끼운다(post.getId(),
					() -> 고친다(post, "끼운 제목", "끼운 본문", null));

			Throwable 실패 = catchThrowable(() -> this.postService.delete(post.getId(), user(작성자)));

			assertThat(끼운_수정.끝났다)
					.as("글 수정이 삭제의 판정 뒤, update post 전에 커밋돼야 이 측정이 창을 본다. 삭제가 던진 것: %s", 실패)
					.isTrue();
			assertThat(실패).as("삭제는 204 다 — 고쳐진 글도 지워지지 않은 글이다").isNull();
			고친_뒤에_지워진_끝_상태다(post);
		}

		/**
		 * 검증표 <b>④</b> 의 미룬 쪽 — 끼운 수정이 쓰고 커밋하기 전에 삭제의 {@code update post} 가 나간다. 삭제는 그
		 * 커밋을 기다린 뒤 지운다. 끼운 수정의 200 은 {@link #끼운_쓰기를_기다린_뒤다} 가 본다.
		 */
		@Test
		@DisplayName("끼운 글 수정이 쓰고 커밋하기 전에 삭제의 update post 가 나가면 그 커밋을 기다린 뒤 지우고 끝 상태가 같다")
		void 커밋_전의_수정을_기다린_삭제도_지운다() {
			Post post = 댓글_둘인_글을_만든다();
			미룬_커밋 끼운_수정 = update_post_직전에_쓰고_커밋을_미룬다(post.getId(),
					() -> 고친다(post, "끼운 제목", "끼운 본문", null));

			Throwable 실패 = catchThrowable(() -> this.postService.delete(post.getId(), user(작성자)));
			long 삭제가_끝난_시각 = System.nanoTime();

			끼운_쓰기를_기다린_뒤다(끼운_수정, 삭제가_끝난_시각, 실패);
			assertThat(실패).as("삭제는 204 다 — 고쳐진 글도 지워지지 않은 글이다").isNull();
			고친_뒤에_지워진_끝_상태다(post);
		}

		// --- 거부와 쓰기의 모양 ---

		/**
		 * 검증표 <b>⑤「순차 거부 다섯 — 수정의 지운 글({@code P001})·남의 글({@code P002})·USER 가 공지로 바꾸기
		 * ({@code P003}), 삭제의 지운 글({@code P001})·남의 글({@code P002}) — 가 낸 문장」 → 문장은 확인의 SELECT
		 * 하나다 — 쓰기가 없고, 거부는 1) 앞에서 난다</b>. 지운 글은 실제 삭제 경로로 지운다.
		 *
		 * <p><b>①~④ 와 B-07·B-19 의 403 테스트가 가르지 못하는 모양을 가른다.</b> 작성자·공지 판정을 1) 뒤로 옮기면
		 * 거부의 응답은 그대로이지만 그 거부가 {@code update post} 를 냈다가 되돌린다 (D-54 가 쟀다).
		 *
		 * <p>쓰기가 없는지를 먼저 보고, 모은 문장이 확인의 SELECT 하나인지를 본다 — 수집기가 꽂히지 않았으면 빈 목록이라
		 * 뒤의 단언이 빨갛다.
		 */
		@ParameterizedTest(name = "{0}")
		@ValueSource(strings = {"수정_지운_글", "수정_남의_글", "수정_USER_의_공지", "삭제_지운_글", "삭제_남의_글"})
		@DisplayName("순차의 거부(P001·P002·P003)는 조건부 UPDATE 앞에서 나서 확인의 SELECT 하나만 낸다")
		void 순차의_거부는_확인만_하고_쓰지_않는다(String 거부) {
			Post post = 글을_만든다();
			if (거부.endsWith("지운_글")) {
				this.postService.delete(post.getId(), user(작성자));
			}
			ErrorCode 기대 = switch (거부) {
				case "수정_지운_글", "삭제_지운_글" -> ErrorCode.POST_NOT_FOUND;
				case "수정_남의_글", "삭제_남의_글" -> ErrorCode.POST_FORBIDDEN;
				case "수정_USER_의_공지" -> ErrorCode.NOTICE_FORBIDDEN;
				default -> throw new IllegalArgumentException(거부);
			};
			this.발행된_문장.비운다();

			Throwable 결과 = catchThrowable(() -> {
				switch (거부) {
					case "수정_지운_글" -> 고친다(post, "고칠 수 없는 제목", "고칠 수 없는 본문", null);
					case "수정_남의_글" -> this.postService.update(post.getId(), user(남),
							new PostUpdateRequest("남이 고친 제목", "남이 고친 본문", null));
					case "수정_USER_의_공지" -> 고친다(post, 원래_제목, 원래_본문, PostCategory.NOTICE);
					case "삭제_지운_글" -> this.postService.delete(post.getId(), user(작성자));
					case "삭제_남의_글" -> this.postService.delete(post.getId(), user(남));
					default -> throw new IllegalArgumentException(거부);
				}
			});

			assertThat(결과)
					.as("거부의 응답은 그대로다 (sp-docs/api-contract.md §4.4, sp-docs/requirements/board.md §8)")
					.isInstanceOf(BusinessException.class)
					.extracting(e -> ((BusinessException) e).getErrorCode())
					.isEqualTo(기대);
			assertThat(this.발행된_문장.발행된_쓰기())
					.as("거부는 1) 앞에서 난다 — update post 를 냈다가 되돌리지 않는다 "
							+ "(sp-docs/domain-model.md §6 의 글 수정·삭제 흐름)")
					.isEmpty();
			List<String> 문장 = this.발행된_문장.발행된_모든_문장();
			assertThat(문장)
					.as("문장은 확인의 SELECT 하나다 — 수집기가 꽂히지 않았으면 빈 목록이다")
					.hasSize(1);
			assertThat(문장.get(0)).as("확인은 post 를 읽는다").startsWith("select ").contains(" from post ");
		}

		/**
		 * 검증표 <b>⑥「정상 수정이 낸 쓰기」 → {@code update post} 하나다 — {@code where} 가 {@code id} 와
		 * {@code deleted} 를 보고 {@code title}·{@code content}·{@code updated_at} 을, 카테고리는 고른 수단대로 싣는다.
		 * 집계 컬럼이 없다</b> (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름 1)). 카테고리는 {@code coalesce} 로
		 * 늘 싣는다 — 생략해도 같은 문장이다 ({@code PostRepository.updateIfActive}). 싣는 컬럼을 그 넷으로 못박으므로
		 * 집계 컬럼이 없는 것도 그 단언이 본다.
		 *
		 * <p>쓰기 문장의 목록을 통째로 세므로 커밋 때의 더티 체킹 UPDATE 나 1) 앞의 자동 flush 가 붙어도 빨개진다.
		 * <b>{@code where} 의 조건을 싣는 컬럼보다 먼저 본다</b> — B-37 의 ⑤ 와 같은 까닭이다. 더티 체킹은 작성과 같은 초
		 * 안에 고치면 {@code updated_at} 을 싣지 않을 수 있어, 컬럼을 먼저 보면 그 변이를 잡는 단언이 초 경계에 달린다.
		 * 컬럼 단언의 설명에는 문장 전체를 싣는다.
		 */
		@Test
		@DisplayName("정상 수정의 쓰기는 post 를 id 와 deleted 조건으로 고르고 title·content·category·updated_at 만 싣는 UPDATE 하나다")
		void 정상_수정의_쓰기는_조건부_UPDATE_하나다() {
			Post post = 글을_만든다();
			this.발행된_문장.비운다();

			PostDetailResponse 응답 = 고친다(post, "쓰기 모양을 본 제목", "쓰기 모양을 본 본문", null);

			assertThat(응답.title()).as("수정이 일어나지 않았다면 아래 단언은 아무것도 보지 못한다")
					.isEqualTo("쓰기 모양을 본 제목");
			List<String> 쓰기 = this.발행된_문장.발행된_쓰기();
			assertThat(쓰기)
					.as("쓰기는 하나다 — 커밋 때의 더티 체킹 UPDATE 도, 1) 앞의 자동 flush 의 UPDATE 도 붙지 않는다. 수집기가 꽂히지 않았으면 빈 목록이다")
					.hasSize(1);
			String 문장 = 쓰기.get(0);
			assertThat(StatementRecorder.쓰기의_머리(문장)).isEqualTo("update post");
			assertThat(문장)
					.as("id 와 deleted 가 where 의 조건이다 — 지워지지 않은 글에만 쓴다 "
							+ "(sp-docs/domain-model.md §6 의 글 수정·삭제 흐름)")
					.containsPattern(" where .*\\bid ?= ?\\?")
					.containsPattern(" where .*\\bdeleted\\b");
			assertThat(StatementRecorder.갱신하는_컬럼(문장))
					.as("title·content·category·updated_at 만 싣는다 — 집계 컬럼이 없다. 문장: %s", 문장)
					.containsExactlyInAnyOrder("title", "content", "category", "updated_at");
		}

		/**
		 * 검증표 <b>⑥「정상 삭제가 낸 쓰기」 → {@code update post} 하나다 — {@code where} 가 {@code id} 와 {@code deleted}
		 * 를 보고 {@code deleted}·{@code updated_at} 을 싣는다. 집계 컬럼이 없다. 삭제는 그 뒤에 {@code update comment}
		 * 하나를 낸다</b> (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름 1)·2)). 나머지는
		 * {@link #정상_수정의_쓰기는_조건부_UPDATE_하나다()} 와 같다.
		 */
		@Test
		@DisplayName("정상 삭제의 쓰기는 post 를 id 와 deleted 조건으로 고르고 deleted·updated_at 만 싣는 UPDATE 와 연쇄의 update comment 다")
		void 정상_삭제의_쓰기는_조건부_UPDATE_와_연쇄_하나씩이다() {
			Post post = 글을_만든다();
			this.발행된_문장.비운다();

			this.postService.delete(post.getId(), user(작성자));

			assertThat(커밋된_글을_읽는다(post.getId()).지워졌다())
					.as("삭제가 일어나지 않았다면 아래 단언은 아무것도 보지 못한다")
					.isTrue();
			List<String> 쓰기 = this.발행된_문장.발행된_쓰기();
			assertThat(쓰기)
					.as("post 의 쓰기 하나와 연쇄의 update comment 하나다. 수집기가 꽂히지 않았으면 빈 목록이다")
					.extracting(StatementRecorder::쓰기의_머리)
					.containsExactly("update post", "update comment");
			String 문장 = 쓰기.get(0);
			assertThat(문장)
					.as("id 와 deleted 가 where 의 조건이다 — 지워지지 않은 글만 지운다 "
							+ "(sp-docs/domain-model.md §6 의 글 수정·삭제 흐름)")
					.containsPattern(" where .*\\bid ?= ?\\?")
					.containsPattern(" where .*\\bdeleted\\b");
			assertThat(StatementRecorder.갱신하는_컬럼(문장))
					.as("deleted·updated_at 만 싣는다 — 집계 컬럼이 없다. 문장: %s", 문장)
					.containsExactlyInAnyOrder("deleted", "updated_at");
		}

		/**
		 * 검증표 <b>⑦「카테고리를 생략한 수정의 {@code update post} 직전에, 다른 스레드가 같은 글({@code FREE})을
		 * {@code QNA} 로 고치고 커밋한다」 → 200. 카테고리가 {@code QNA} 다. 응답의 {@code category} 는 0) 이 읽은
		 * {@code FREE} 다</b> — 생략한 카테고리는 쓰는 때의 값을 지키고 0) 이 읽은 값으로 채우지 않는다
		 * (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름). 응답은 sp-board {@code 90af6a6} 와 같다
		 * (sp-docs/plan/phase1.md D-54 의 「다루지 않는다」).
		 *
		 * <p>0) 의 값으로 채우는 변이는 순차의 응답과 상태가 같다 — 이 끼워넣기가 그것을 가른다.
		 */
		@Test
		@DisplayName("카테고리를 생략한 수정의 update post 직전에 그 글의 카테고리가 바뀌면 바뀐 카테고리가 남고 응답은 읽은 카테고리다")
		void 생략한_카테고리는_그_사이에_바뀐_값을_되돌리지_않는다() {
			Post post = 글을_만든다();
			끼운_쓰기 끼운_수정 = update_post_직전에_끼운다(post.getId(),
					() -> 고친다(post, "끼운 제목", "끼운 본문", PostCategory.QNA));

			AtomicReference<PostDetailResponse> 응답 = new AtomicReference<>();
			Throwable 실패 = catchThrowable(() -> 응답.set(고친다(post, "생략한 수정의 제목", "생략한 수정의 본문", null)));

			assertThat(끼운_수정.끝났다)
					.as("카테고리를 바꾸는 수정이 생략한 수정의 판정 뒤, update post 전에 커밋돼야 이 측정이 창을 본다. "
							+ "생략한 수정이 던진 것: %s", 실패)
					.isTrue();
			바뀐_카테고리가_남은_끝_상태다(post, 응답.get(), 실패);
		}

		/** 검증표 <b>⑦</b> 의 미룬 쪽 — 끼운 수정이 쓰고 커밋하기 전에 생략한 수정의 {@code update post} 가 나간다. */
		@Test
		@DisplayName("카테고리를 바꾸는 수정이 쓰고 커밋하기 전에 생략한 수정의 update post 가 나가면 그 커밋을 기다린 뒤 바뀐 카테고리가 남는다")
		void 커밋_전의_카테고리_수정을_기다린_수정도_그_값을_되돌리지_않는다() {
			Post post = 글을_만든다();
			미룬_커밋 끼운_수정 = update_post_직전에_쓰고_커밋을_미룬다(post.getId(),
					() -> 고친다(post, "끼운 제목", "끼운 본문", PostCategory.QNA));

			AtomicReference<PostDetailResponse> 응답 = new AtomicReference<>();
			Throwable 실패 = catchThrowable(() -> 응답.set(고친다(post, "생략한 수정의 제목", "생략한 수정의 본문", null)));
			long 수정이_끝난_시각 = System.nanoTime();

			끼운_쓰기를_기다린_뒤다(끼운_수정, 수정이_끝난_시각, 실패);
			바뀐_카테고리가_남은_끝_상태다(post, 응답.get(), 실패);
		}

		/**
		 * 검증표 <b>⑧「{@code updated_at} 을 과거로 둔 글을 고친다·같은 내용으로 고친다·지운다」 → 셋 다
		 * {@code updated_at} 이 바뀐다 — 초로 자른 값이다</b>. 1) 은 벌크 UPDATE 라 감사 리스너를 지나지 않으므로 그 값을
		 * 문장이 싣는다 — 감사가 쓰는 시각 제공자의 값이다 (sp-docs/domain-model.md §1.1). 같은 내용으로 고쳐도 1) 을
		 * 낸다 (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름). 과거로 두는 것은 같은 초 안의 두 시각이 구별되지 않아서다.
		 */
		@ParameterizedTest(name = "{0}")
		@ValueSource(strings = {"고친다", "같은_내용으로_고친다", "지운다"})
		@DisplayName("updated_at 을 과거로 둔 글을 고치거나 같은 내용으로 고치거나 지우면 updated_at 이 그때의 초로 자른 시각으로 바뀐다")
		void 수정과_삭제는_updated_at_을_초로_자른_지금으로_바꾼다(String 쓰기) {
			Post post = 글을_만든다();
			this.jdbcTemplate.update("UPDATE post SET updated_at = ? WHERE id = ?", 과거_시각, post.getId());
			LocalDateTime 쓰기_전 = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);

			switch (쓰기) {
				case "고친다" -> 고친다(post, "바뀐 제목", "바뀐 본문", null);
				case "같은_내용으로_고친다" -> 고친다(post, 원래_제목, 원래_본문, PostCategory.FREE);
				case "지운다" -> this.postService.delete(post.getId(), user(작성자));
				default -> throw new IllegalArgumentException(쓰기);
			}

			LocalDateTime 쓴_뒤 = LocalDateTime.now();
			LocalDateTime 저장된_시각 = 커밋된_글을_읽는다(post.getId()).갱신_시각();
			assertThat(저장된_시각)
					.as("과거로 둔 updated_at 이 바뀐다 — 벌크 UPDATE 는 감사 리스너를 지나지 않으므로 문장이 싣는다")
					.isNotEqualTo(과거_시각);
			assertThat(저장된_시각.getNano())
					.as("초로 자른 값이다 — 감사가 쓰는 시각과 같은 자르기다 (sp-docs/domain-model.md §1.1)")
					.isZero();
			assertThat(저장된_시각).as("쓴 때의 시각이다").isBetween(쓰기_전, 쓴_뒤);
		}

		// --- 끝 상태 ---

		/**
		 * ①·②·③ 의 끝 상태 — 끼운 삭제가 이겼다. 404 {@code P001}, 그 글은 지워졌고 제목·내용·카테고리가 처음 그대로이며
		 * 하위 댓글이 지워졌다. 모은 문장의 {@code update comment} 는 끼운 삭제의 하나다 — 진 쪽은 연쇄를 내지 않는다.
		 * {@code updated_at} 은 끼운 삭제가 쓴 값이다 — 같은 초 안이면 이 단언만으로는 진 쪽의 쓰기를 가르지 못하고
		 * (sp-docs/domain-model.md §1.1), 가르는 것은 제목·내용이다.
		 */
		private void 끼운_삭제가_이긴_끝_상태다(Post post, LocalDateTime 끼운_삭제가_쓴_시각, Throwable 거부) {
			assertThat(거부)
					.as("확인 뒤에 지워진 글은 고칠 수도 다시 지울 수도 없다 — 경합에서도 404 P001 이다 "
							+ "(sp-docs/requirements/board.md §5 규칙 11)")
					.isInstanceOf(BusinessException.class)
					.extracting(e -> ((BusinessException) e).getErrorCode())
					.isEqualTo(ErrorCode.POST_NOT_FOUND);
			커밋된_글 글 = 커밋된_글을_읽는다(post.getId());
			assertThat(글.지워졌다()).as("끼운 삭제가 커밋됐다").isTrue();
			assertThat(글.제목()).as("지운 글의 제목이 바뀌지 않는다 (sp-docs/requirements/board.md §5 규칙 11)")
					.isEqualTo(원래_제목);
			assertThat(글.본문()).as("지운 글의 내용이 바뀌지 않는다").isEqualTo(원래_본문);
			assertThat(글.카테고리()).as("지운 글의 카테고리가 바뀌지 않는다").isEqualTo(PostCategory.FREE);
			assertThat(활성_댓글_수(post.getId()))
					.as("하위 댓글이 지워졌다 (sp-docs/requirements/board.md §5 규칙 3)")
					.isZero();
			assertThat(this.발행된_문장.발행된_comment_UPDATE())
					.as("연쇄는 그 글을 지운 요청에서 한 번만 돈다 — 진 쪽은 연쇄를 내지 않는다 "
							+ "(sp-docs/requirements/board.md §5 규칙 11)")
					.hasSize(1);
			assertThat(글.갱신_시각())
					.as("지운 글의 updated_at 은 끼운 삭제가 쓴 값이다 (sp-docs/requirements/board.md §5 규칙 11)")
					.isEqualTo(끼운_삭제가_쓴_시각);
		}

		/** ④ 의 끝 상태 — 끼운 수정이 고친 제목·내용으로 지워진 글이고 하위 댓글이 지워졌다. */
		private void 고친_뒤에_지워진_끝_상태다(Post post) {
			커밋된_글 글 = 커밋된_글을_읽는다(post.getId());
			assertThat(글.지워졌다()).as("삭제가 고쳐진 글을 지웠다").isTrue();
			assertThat(글.제목()).as("끼운 수정의 제목이 남는다 — 삭제는 제목을 싣지 않는다").isEqualTo("끼운 제목");
			assertThat(글.본문()).as("끼운 수정의 내용이 남는다").isEqualTo("끼운 본문");
			assertThat(활성_댓글_수(post.getId()))
					.as("하위 댓글이 지워졌다 (sp-docs/requirements/board.md §5 규칙 3)")
					.isZero();
		}

		/** ⑦ 의 끝 상태 — 생략한 수정은 200 이고, 카테고리가 끼운 수정의 {@code QNA} 이며, 응답은 0) 이 읽은 {@code FREE} 다. */
		private void 바뀐_카테고리가_남은_끝_상태다(Post post, PostDetailResponse 응답, Throwable 실패) {
			assertThat(실패).as("생략한 수정은 200 이다").isNull();
			커밋된_글 글 = 커밋된_글을_읽는다(post.getId());
			assertThat(글.제목())
					.as("나중에 쓴 생략한 수정의 제목이다 — 그 수정이 쓰지 않았으면 아래 단언이 공허하다")
					.isEqualTo("생략한 수정의 제목");
			assertThat(글.카테고리())
					.as("생략한 카테고리는 쓰는 때의 값을 지킨다 — 0) 이 읽은 FREE 로 되돌리지 않는다 "
							+ "(sp-docs/domain-model.md §6 의 글 수정·삭제 흐름)")
					.isEqualTo(PostCategory.QNA);
			assertThat(응답.category())
					.as("응답의 category 는 0) 이 읽은 값이다 (sp-docs/plan/phase1.md D-54 의 「다루지 않는다」)")
					.isEqualTo(PostCategory.FREE);
		}

		/**
		 * ③ 과 ④·⑦ 의 미룬 쪽의 가드. 끼운 쓰기가 쓰고 커밋까지 끝났고, 그 커밋을 훅이 돌아간 뒤 — 이 스레드가
		 * {@code update post} 를 보낸 뒤 — 에 시작했으며, 이 스레드의 수정·삭제는 그 커밋이 시작된 뒤에 끝났다. 끝 상태만
		 * 보면 커밋이 그 UPDATE 보다 먼저 된 실행도 녹색이다 (sp-docs/plan/phase2-board.md B-40 의 ③). 마지막 단언은 그
		 * UPDATE 가 끼운 쓰기가 쥔 행의 락을 기다렸다는 것이다 — 락이 없으면 수정·삭제는 커밋을 시작하기
		 * {@link #커밋_지연_밀리초} 전에 끝난다.
		 */
		private void 끼운_쓰기를_기다린_뒤다(미룬_커밋 미룬_쓰기, long 끝난_시각, Throwable 결과) {
			assertThat(미룬_쓰기.끝날_때까지_기다린다())
					.as("끼운 쓰기가 쓰고 커밋까지 끝나야 이 측정이 창을 본다. 이 스레드의 수정·삭제가 던진 것: %s", 결과)
					.isNull();
			assertThat(미룬_쓰기.커밋을_시작한_시각.get() - 미룬_쓰기.훅이_돌아간_시각.get())
					.as("끼운 쓰기의 커밋은 훅이 돌아간 뒤 — 이 스레드가 update post 를 보낸 뒤 — 에 시작했다")
					.isPositive();
			assertThat(끝난_시각 - 미룬_쓰기.커밋을_시작한_시각.get())
					.as("이 스레드의 수정·삭제는 끼운 쓰기가 커밋을 시작한 뒤에 끝났다 — 그 커밋을 기다렸다")
					.isPositive();
		}

		// --- 끼워넣기 도구 ---

		/**
		 * ①·②·④·⑦ 의 끼워넣기. 모은 문장을 비우고, 이 스레드가 {@code update post} 를 내기 직전에 {@code 끼울_쓰기} 를
		 * 다른 스레드에서 커밋까지 돌린다 — 판정 읽기는 끝났고 아직 쓰기가 없는 자리다. 끼운 수정·삭제도
		 * {@code update post} 를 내므로 훅이 그 스레드에서도 불린다 — 이 스레드에서만 끼운다. 끼운 쓰기가 커밋한 뒤의
		 * {@code updated_at} 을 묶이지 않은 커넥션으로 읽어 둔다. 끝나지 않거나 실패하면 훅이
		 * {@link IllegalStateException} 을 던지고 이 스레드의 수정·삭제가 그것으로 끝난다.
		 */
		private 끼운_쓰기 update_post_직전에_끼운다(Long postId, Runnable 끼울_쓰기) {
			Thread 이_스레드 = Thread.currentThread();
			끼운_쓰기 기록 = new 끼운_쓰기();
			this.발행된_문장.비운다();
			this.발행된_문장.훅을_건다(sql -> sql.startsWith("update post "), () -> {
				if (Thread.currentThread() == 이_스레드) {
					다른_스레드에서_커밋까지_돌린다(끼울_쓰기);
					기록.커밋한_updated_at.set(묶이지_않은_커넥션으로_updated_at_을_읽는다(postId));
					기록.끝났다.set(true);
				}
			});
			return 기록;
		}

		/**
		 * ③ 과 ④·⑦ 의 미룬 쪽의 끼워넣기. 모은 문장을 비우고, 이 스레드가 {@code update post} 를 내기 직전에 다른
		 * 스레드의 바깥 트랜잭션에서 {@code 끼울_쓰기} 를 돌려 쓰게 하고 커밋은 미룬다. 서비스의 수정·삭제는
		 * {@code @Transactional} 이라 그 바깥 트랜잭션에 참여하고, 바깥 트랜잭션이 끝날 때 커밋된다.
		 *
		 * <p><b>끼운 일 뒤에 flush 한다</b> — 고치기 전의 수정은 커밋 때 더티 체킹으로 쓰므로, flush 가 없으면 그 쓰기가
		 * 커밋까지 밀려 행의 락을 쥐지 않고 이 측정이 기다림을 보지 못한다. 고친 구현의 1) 은 벌크 문장이라 이미 나갔고
		 * flush 할 것이 없다. 쓴 뒤의 {@code updated_at} 을 그 트랜잭션 안에서 읽어 둔다 — 끼운 일이 쓴 값이다.
		 *
		 * <p>훅은 그 쓰기를 기다렸다 돌아가고, 다른 스레드는 훅이 돌아간 뒤 {@link #커밋_지연_밀리초} 를 쉬고 커밋한다 — 이
		 * 스레드의 {@code update post} 는 그 사이에 나가 끼운 쓰기가 쥔 행의 락을 기다린다. 이 스레드에서만 끼운다 — 위
		 * 도구와 같은 까닭이다.
		 */
		private 미룬_커밋 update_post_직전에_쓰고_커밋을_미룬다(Long postId, Runnable 끼울_쓰기) {
			Thread 이_스레드 = Thread.currentThread();
			TransactionTemplate 바깥_트랜잭션 = new TransactionTemplate(this.transactionManager);
			미룬_커밋 기록 = new 미룬_커밋();
			this.발행된_문장.비운다();
			this.발행된_문장.훅을_건다(sql -> sql.startsWith("update post "), () -> {
				if (Thread.currentThread() != 이_스레드) {
					return;
				}
				CountDownLatch 썼다 = new CountDownLatch(1);
				CountDownLatch 훅이_돌아간다 = new CountDownLatch(1);
				기록.결과 = 기록.다른_스레드.submit(() -> 바깥_트랜잭션.executeWithoutResult(status -> {
					끼울_쓰기.run();
					status.flush();
					기록.쓴_updated_at.set(this.jdbcTemplate.queryForObject(
							"SELECT updated_at FROM post WHERE id = ?", LocalDateTime.class, postId));
					썼다.countDown();
					기다린다(훅이_돌아간다, "훅이 돌아가지 않았다 — 끼운 쓰기의 커밋을 이 스레드의 쓰기 뒤로 미룰 수 없다");
					쉰다(커밋_지연_밀리초);
					기록.커밋을_시작한_시각.set(System.nanoTime());
				}));
				기다린다(썼다, "끼운 쓰기가 쓰지 않았다 — 이 측정은 커밋을 기다리는 쪽을 볼 수 없다");
				기록.훅이_돌아간_시각.set(System.nanoTime());
				훅이_돌아간다.countDown();
			});
			return 기록;
		}

		/**
		 * 서비스의 수정·삭제를 다른 스레드에서 돌리고 커밋까지 기다린다. <b>다른 스레드여야 한다</b> — 부르는 스레드에는
		 * 그 스레드의 수정·삭제의 트랜잭션이 묶여 있어 같은 스레드의 호출은 그 트랜잭션에 참여한다. 끝나지 않거나
		 * 실패하면 {@link IllegalStateException} 으로 터진다.
		 */
		private void 다른_스레드에서_커밋까지_돌린다(Runnable 끼울_쓰기) {
			ExecutorService 다른_스레드 = Executors.newSingleThreadExecutor();
			try {
				다른_스레드.submit(끼울_쓰기).get(대기_한도_초, TimeUnit.SECONDS);
			}
			catch (InterruptedException | ExecutionException | TimeoutException ex) {
				throw new IllegalStateException("끼운 쓰기가 커밋되지 않았다 — 이 측정은 창을 볼 수 없다", ex);
			}
			finally {
				다른_스레드.shutdownNow();
			}
		}

		/**
		 * {@code updated_at} 을 <b>이 스레드의 트랜잭션에 묶이지 않은 커넥션</b>으로 읽는다. 커밋된 값만 보여야 「끼운 쓰기가
		 * 커밋한 값」 이다.
		 */
		private LocalDateTime 묶이지_않은_커넥션으로_updated_at_을_읽는다(Long postId) {
			try (Connection 묶이지_않은_커넥션 = this.dataSource.getConnection();
					PreparedStatement 문장 = 묶이지_않은_커넥션.prepareStatement(
							"SELECT updated_at FROM post WHERE id = ?")) {
				문장.setLong(1, postId);
				try (ResultSet 결과 = 문장.executeQuery()) {
					if (!결과.next()) {
						throw new IllegalStateException("픽스처 글이 없다: " + postId);
					}
					return 결과.getObject(1, LocalDateTime.class);
				}
			}
			catch (SQLException ex) {
				throw new IllegalStateException("묶이지 않은 커넥션으로 updated_at 을 읽지 못했다", ex);
			}
		}

		private void 기다린다(CountDownLatch 신호, String 실패하면) {
			try {
				if (!신호.await(대기_한도_초, TimeUnit.SECONDS)) {
					throw new IllegalStateException(실패하면);
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(실패하면, ex);
			}
		}

		private void 쉰다(long 밀리초) {
			try {
				Thread.sleep(밀리초);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("끼운 쓰기의 커밋을 미루는 동안 끊겼다", ex);
			}
		}

		/** ①·②·④·⑦ 의 끼운 쓰기. 훅이 커밋까지 돌렸는지와 그 뒤의 {@code updated_at} 이다. */
		private static final class 끼운_쓰기 {

			private final AtomicBoolean 끝났다 = new AtomicBoolean();

			private final AtomicReference<LocalDateTime> 커밋한_updated_at = new AtomicReference<>();

		}

		/**
		 * ③ 과 ④·⑦ 의 미룬 쪽의 끼운 쓰기. 시각은 {@link System#nanoTime()} 이고 0 이면 그 자리에 닿지 않았다. 다른
		 * 스레드는 훅이 돌 때 끼운 일을 넘겨받고, {@link #끝날_때까지_기다린다()} 가 닫는다.
		 */
		private final class 미룬_커밋 {

			private final ExecutorService 다른_스레드 = Executors.newSingleThreadExecutor();

			private final AtomicLong 훅이_돌아간_시각 = new AtomicLong();

			private final AtomicLong 커밋을_시작한_시각 = new AtomicLong();

			/** 끼운 일이 쓰고 커밋하기 전에 그 트랜잭션 안에서 읽은 {@code updated_at} — 끼운 일이 쓴 값이다. */
			private final AtomicReference<LocalDateTime> 쓴_updated_at = new AtomicReference<>();

			private volatile Future<?> 결과;

			/** 끼운 일이 끝나기를 기다린다. 커밋까지 끝났으면 {@code null}, 아니면 그 까닭이다. */
			Throwable 끝날_때까지_기다린다() {
				try {
					if (this.결과 == null) {
						return new IllegalStateException("훅이 돌지 않았다 — 이 스레드가 update post 를 내지 않았다");
					}
					this.결과.get(대기_한도_초 * 3L, TimeUnit.SECONDS);
					return null;
				}
				catch (ExecutionException ex) {
					return ex.getCause();
				}
				catch (InterruptedException | TimeoutException ex) {
					return ex;
				}
				finally {
					this.다른_스레드.shutdownNow();
				}
			}

		}

		// --- 픽스처 ---

		private PostDetailResponse 고친다(Post post, String 제목, String 본문, PostCategory 카테고리) {
			return this.postService.update(post.getId(), user(작성자), new PostUpdateRequest(제목, 본문, 카테고리));
		}

		/** {@code "작성자"} 는 글의 작성자, {@code "ADMIN"} 은 글을 쓰지 않은 ADMIN 이다. */
		private LoginMember 계정(String 누구) {
			return switch (누구) {
				case "작성자" -> user(작성자);
				case "ADMIN" -> admin(관리자);
				default -> throw new IllegalArgumentException(누구);
			};
		}

		/** {@code FREE} 의 글. 집계는 모두 0 이다. */
		private Post 글을_만든다() {
			return this.postRepository.saveAndFlush(Post.builder()
					.writerId(작성자)
					.writerNickname("글작성자")
					.title(원래_제목)
					.content(원래_본문)
					.build());
		}

		/**
		 * 활성 댓글 둘을 둔 {@code FREE} 의 글. 댓글은 집계를 거치지 않고 둔다 — 글 삭제는 {@code comment_count} 를 그대로
		 * 두므로 (sp-docs/domain-model.md §5 의 표) 여기서 보는 것은 연쇄의 전환뿐이다.
		 */
		private Post 댓글_둘인_글을_만든다() {
			Post post = 글을_만든다();
			this.commentRepository.saveAllAndFlush(List.of(
					Comment.builder().post(post).writerId(작성자)
							.writerNickname("댓글작성자").content("댓글1").build(),
					Comment.builder().post(post).writerId(작성자)
							.writerNickname("댓글작성자").content("댓글2").build()));
			return post;
		}

		/** JPA 를 거치지 않고 커밋된 글의 행을 읽는다. 다른 스레드가 커밋한 것을 봐야 한다. */
		private 커밋된_글 커밋된_글을_읽는다(Long postId) {
			return this.jdbcTemplate.queryForObject(
					"SELECT title, content, category, deleted, updated_at FROM post WHERE id = ?",
					(행, 번호) -> new 커밋된_글(행.getString("title"), 행.getString("content"),
							PostCategory.valueOf(행.getString("category")), 행.getBoolean("deleted"),
							행.getObject("updated_at", LocalDateTime.class)),
					postId);
		}

		private int 활성_댓글_수(Long postId) {
			Integer count = this.jdbcTemplate.queryForObject(
					"SELECT COUNT(*) FROM comment WHERE post_id = ? AND deleted = FALSE",
					Integer.class, postId);
			return count == null ? 0 : count;
		}

		/** 커밋된 글의 행 중 이 클래스가 보는 것. */
		private record 커밋된_글(String 제목, String 본문, PostCategory 카테고리, boolean 지워졌다,
				LocalDateTime 갱신_시각) {
		}

	}

	/**
	 * sp-docs/plan/phase2-board.md <b>B-43</b> 의 검증표 ①~④ 다 — 조회수 판정이 판정 중에 지워진 글에 쓰지 않는다
	 * (sp-docs/requirements/board.md §9.2·§9.3 의 +1 행, sp-docs/domain-model.md §4.5, 2026-12-14 {@code D-60}). 순차의
	 * 없는·삭제된 글은 B-21 의 테스트가 그대로 보고(예: {@code PostControllerTest} 의
	 * {@code 삭제된_글은_404_이고_판정_행이_없다}), 판정의 문장 차례와 격리 선언은 {@code ViewCountJudgeTest} 가 본다.
	 *
	 * <h2>무엇을 고쳤나</h2>
	 *
	 * <p>상세 조회는 404 판정·조회수 판정·응답의 읽기를 트랜잭션을 나눠 차례로 끝내고, 404 판정은 잠그지 않는 읽기다. 판정의
	 * +1 에 글 조건이 없어 404 판정 뒤 판정이 세기 전에 그 글이 지워지면 판정이 지워진 글에 썼다 — 응답은 그때도 404
	 * {@code P001} 이었다(응답의 읽기가 그 삭제를 본다). 고친 모양은 +1 의 {@code deleted = false} 조건이고, 0 행이면 판정이
	 * {@code P001} 을 던져 판정 트랜잭션을 되돌린다 ({@code ViewCountJudge}, {@code PostRepository.increaseViewCount}). 고친
	 * 코드에서 +1 이 H2 에 낸 문장은 {@code update post p1_0 set view_count=(p1_0.view_count+1) where p1_0.id=? and
	 * p1_0.deleted=false} 다 (B-43 실측).
	 *
	 * <h2>고치기 전의 코드에서 잰 값</h2>
	 *
	 * <p>완료 기준 「고치기 전에 아래 검증표 ①~③ 이 지금 코드에서 단언의 실패로 빨간 것을 보았다」 의 기록이다 — sp-board
	 * {@code b43792c} 의 main 코드에 이 클래스를 넣어 전체 스위트를 돌렸고, 950 중 ①·②·③ 이 단언의 실패로 빨갛고 나머지는
	 * 녹색이었다 (B-43 실측). 셋 다 응답(404 {@code P001})과 삭제의 커밋은 단언을 지났고 판정 행의 단언이 빨갰다.
	 * <ul>
	 * <li>① — 그 글에 조회자의 판정 행이 생겼다(기준 시각은 판정 시각)
	 * <li>② — 그 판정 행의 기준 시각이 25시간 전에서 판정 시각으로 옮겨졌다. 판정 행의 문장 단언은 녹색이었다 — 창이 지난
	 * 행의 길이었다
	 * <li>③ — ① 과 같다. 가드는 녹색이었다 — 판정의 +1 이 끼운 삭제의 커밋을 기다린 뒤 썼다
	 * <li>④ — 녹색
	 * </ul>
	 *
	 * <h2>고친 뒤의 변이 — 어느 단언이 무엇을 잡나</h2>
	 *
	 * <p>sp-docs/plan/phase2-board.md B-43 의 변이표를 사본에 하나씩 넣고 전체 스위트를 돌린 결과다 (B-43 실측 — 빨갛고
	 * 녹색인 칸이 표와 모두 같았다). 잡은 테스트만 적는다.
	 * <ul>
	 * <li>+1 의 0 행을 무시하고 커밋한다 — ①~③ 의 판정 행 단언(①·③ 은 판정 행이 남았고 ② 는 기준 시각이 옮겨졌다)
	 * <li>INSERT 뒤의 +1 만 고친다(기준 시각을 옮긴 자리는 조건 없는 +1 이고 0 행을 보지 않는다) — ② 의 판정 행 단언
	 * <li>조건부 UPDATE 에 글 조건을 {@code IN} 부분질의로 더 싣는다 — ④ 둘(그 문장에 {@code from post p1_0} 의 부분질의가
	 * 있다)
	 * <li>+1 에 조건을 두지 않고 판정의 첫머리에서 잠그지 않는 읽기로 글을 본다 — ①~③ 의 판정 행 단언과
	 * {@code ViewCountJudgeTest} 의 여섯
	 * <li>+1 에 조건을 두지 않고 +1 뒤에 잠그지 않는 읽기로 글을 다시 보아 지워졌으면 던진다 — 이 클래스는 녹색이고
	 * {@code ViewCountJudgeTest} 의 넷
	 * <li>+1 에 조건을 두지 않고 판정의 첫머리에서 글을 잠금 읽기로 본다 — ①~③ 의 가드(끼운 삭제가 판정의 잠금에 막혀 커밋하지
	 * 못했다), {@code ViewCountJudgeTest} 의 여섯, 동시 조회·끼워넣기·UNIQUE 충돌의 여섯
	 * <li>첫 조회의 +1 을 INSERT 앞으로 옮긴다(글 조건과 0 행의 되돌림은 그대로) — 이 클래스는 녹색이고
	 * {@code ViewCountJudgeTest} 의 넷과 {@link 조회수_증가의_모양과_동시성} 의 같은 키의 동시 첫 조회
	 * </ul>
	 * 표 밖으로 더 넣은 것 — 기준 시각을 옮긴 자리만 0 행을 무시하면 ② 가, INSERT 뒤만 0 행을 무시하면 ①·③ 이, 0 행에서
	 * {@code P001} 이 아닌 예외를 던지면 ①~③ 의 응답 단언이 빨갰다. 0 행이면 되돌림만 표시하고 응답의 읽기가 {@code P001}
	 * 을 내는 판정은 전체 스위트가 녹색이었다 — D-60 이 같은 응답과 끝 상태를 잰 다른 수단이고, 이 클래스가 못박는 것은
	 * 수단이 아니라 응답과 끝 상태다.
	 *
	 * <h2>②·④ 가 필요한 까닭</h2>
	 *
	 * <p>+1 을 부르는 자리 — 기준 시각을 옮긴 뒤와 INSERT 뒤 — 를 따로 본다. INSERT 뒤의 +1 만 고친 판정은 ①·③ 을 지나고
	 * ② 에서 빨갛다. 판정 행의 조건부 UPDATE 에 글 조건을 {@code IN} 부분질의로 더 실은 판정은 ①~③ 을 지난다 — H2 에서는
	 * 응답과 끝 상태가 같고, MySQL 에서는 그 부분질의가 글 행에 공유 락을 걸 수 있다 (sp-docs/domain-model.md §4.5). 그
	 * 판정은 ④ 가 본다.
	 *
	 * <h2>끼워넣기 — 상세 조회의 스레드의 {@code update post} 직전</h2>
	 *
	 * <p>{@link StatementRecorder} 가 {@code update post} 를 보면 그 스레드에서 훅을 돌린다. 상세 조회의 스레드에서 그 문장은
	 * 판정의 +1 이다 — 판정 행의 문장은 {@code update post_view} 다 ({@link 조회수_증가의_모양과_동시성} 의 B-21 문단). 그
	 * 자리는 판정 행을 쓰거나 기준 시각을 옮긴 뒤이고 아직 글에 쓰지 않은 자리라, 같은 테스트를 고친 판정과 고치기 전의
	 * 판정에 그대로 돌린다. 끼우는 글 삭제는 실제 경로({@code PostService.delete})를 다른 스레드에서 돌린다 — B-40 의
	 * 끼워넣기({@link 수정_삭제의_조건부_쓰기})와 같은 모양이다. 끼운 삭제도 {@code update post} 를 내므로 상세 조회의
	 * 스레드에서만 끼운다. ①·② 는 끼운 삭제를 커밋까지 돌린다. ③ 은 끼운 삭제를 다른 스레드의 바깥 트랜잭션에서 쓰게
	 * 하고 커밋을 {@link #커밋_지연_밀리초} 미룬다 — 판정의 +1 이 그 사이에 나가 그 행의 락을 기다린다. H2 의 잠금 대기
	 * 한도(2000 ms) 안이다 — 한도의 출처는 B-40 의 같은 문단에 있다.
	 *
	 * <p>조회자는 로그인 계정이다 — 비로그인은 판정 키만 다르다 (sp-docs/requirements/board.md §9.1). 창이 지난 판정 행은
	 * 판정을 거치지 않고 기준 시각을 지금보다 {@link #창이_지난_시간} 시간 앞으로 둔다.
	 *
	 * <p>픽스처 글의 {@code writerId} 는 1511~1519 를 쓴다. 2026-12-14 에 소스 전체에서 1510~1519 의 수를 쓰는 곳이 없는
	 * 것을 확인하고 골랐다. 바깥 클래스의 {@code @AfterEach} 가 지우는 대역이 아니므로 여기서 지운다 — 판정 행을 먼저
	 * 지운다({@code post_view.post_id} 에는 FK 가 없어 글을 지워도 판정 행이 남는다). 댓글을 두지 않는다.
	 *
	 * <h2>창이 지난 판정 행과 판정 행의 정리 작업 — 정리는 바깥 클래스가 대역으로 바꾼다</h2>
	 *
	 * <p>② 와 ④ 의 창이 지난 조회가 두는 판정 행은 실제 시계로 24시간보다 이른 행이라 판정 행의 정리 작업
	 * ({@code PostViewCleanup})이 지우는 행이다. 정리는 컨텍스트가 뜬 직후와 주기마다 스케줄러 스레드에서 돌고, 같은 JVM 의
	 * 테스트는 하나의 H2 DB 를 본다 (sp-docs/tech-stack.md §5.3). 정리가 그 행을 판정 전에 지우면 판정이 첫 조회의 길로 가
	 * ②·④ 의 문장 단언이 빨갛고, ② 의 판정 뒤에 지우면 ② 의 끝 상태 단언이 빨갛다 — 정리가 거짓 녹색을 만들지는 않는다.
	 * 대역이 없던 판에서 정리 주기를 줄여(환경변수 {@code VIEW_COUNT_CLEANUP_INTERVAL}) 이 클래스만 돌리면 그렇게 빨갰다
	 * (2026-12-14 B-43 리뷰·수정 실측).
	 *
	 * <p><b>시각을 골라 피하지 않는다.</b> 판정은 기준 시각이 판정 시각의 24시간 전 이하인 행을 창이 지난 것으로 보고, 정리는
	 * 정리 시각의 24시간 전보다 이른 행을 지운다 — 둘 다 실제 시계를 초로 자른다. 창이 지났는데 정리가 남기는 기준 시각은
	 * 판정과 정리의 비교가 만나는 경계이고, 픽스처를 둔 뒤 판정 전에 초가 바뀌면 그 시각도 정리가 지울 수 있는 시각이 된다.
	 * 경계의 행은 검증표 ② 의 「24시간보다 이전」 도 아니다. {@code ViewCountJudgeTest} 처럼 판정 시각을 미래로 줄 수도 없다
	 * — 상세 조회는 판정에 시각을 넘기지 않는다.
	 *
	 * <p><b>그래서 정리를 대역으로 바꾸고, 대역은 이 클래스가 아니라 바깥 클래스에 둔다</b>
	 * ({@link PostServiceTest#postViewCleanup}). 이 클래스를 돌리면 바깥 클래스의 인스턴스도 바깥 클래스의 설정으로 주입받는다
	 * — 대역을 이 클래스에만 두면 바깥 클래스의 컨텍스트가 따로 떠서 그 정리가 같은 H2 DB 의 그 행을 지운다. 그렇게 둔 판은 위
	 * 실행에서 그대로 빨갰고 바깥 클래스에 둔 판은 녹색이었다 (2026-12-14 B-43 리뷰·수정 실측). 바깥 클래스에 두면 이 클래스는
	 * 바깥 클래스와 같은 컨텍스트를 쓴다.
	 *
	 * <p>다른 테스트 클래스의 컨텍스트의 정리는 남는다 — 그 컨텍스트가 뜬 직후에 돌고 그 뒤로는 주기마다 돈다. 정리 주기를 줄여
	 * 전체 스위트를 돌리면 그 정리가 ② 를 빨갛게 했다 (같은 실측). 기본 주기({@code view-count.cleanup-interval})에서는 먼저
	 * 뜬 컨텍스트의 정리가 다음 주기 전에 이 클래스와 겹치지 않을 것으로 본다(추론 — 테스트 클래스는 한 JVM 에서 차례로 돌고,
	 * 그 정리는 그 컨텍스트가 뜬 직후에 돈다).
	 */
	@Nested
	@DisplayName("조회수 판정 — +1 은 지워지지 않은 글에만 쓰고 0행이면 판정을 되돌려 판정 중에 지워진 글에 쓰지 않는다")
	@ContextConfiguration(classes = PostServiceTest.StatementRecorderConfig.class)
	class 조회수_판정_중의_글_삭제 {

		/** 이 클래스의 글을 모두 쓰는 계정. 끼우는 글 삭제도 이 계정이 한다. */
		private static final long 작성자 = 1511L;

		/** 상세를 보는 로그인 계정. 글을 쓰지 않는다. */
		private static final long 조회자 = 1512L;

		/** 끼운 일을 기다리는 한도. 넘으면 끼워넣기가 일어나지 않은 것이므로 터진다. */
		private static final int 대기_한도_초 = 10;

		/**
		 * ③ 에서 끼운 삭제가 훅이 돌아간 뒤 커밋을 미루는 시간. 판정의 +1 이 그 사이에 나가 그 행의 락을 기다린다. H2 의
		 * 잠금 대기 한도(2000 ms)보다 넉넉히 짧아야 기다리는 쪽이 시간 초과로 끝나지 않는다.
		 */
		private static final long 커밋_지연_밀리초 = 500;

		/** 창이 지난 판정 행의 기준 시각을 지금보다 이만큼(시간) 앞으로 둔다 — 24시간보다 이전이다 (§9.2). */
		private static final long 창이_지난_시간 = 25;

		@Autowired
		private PostService postService;

		@Autowired
		private PostRepository postRepository;

		/** 창이 지난 판정 행의 판정 키를 상세 조회와 같은 곳에서 받는다. */
		@Autowired
		private ViewerKeyFactory viewerKeyFactory;

		/** ③ 의 바깥 트랜잭션을 연다. */
		@Autowired
		private PlatformTransactionManager transactionManager;

		@Autowired
		private JdbcTemplate jdbcTemplate;

		@Autowired
		private StatementRecorder 발행된_문장;

		@AfterEach
		void 픽스처_정리() {
			this.발행된_문장.비운다();
			this.jdbcTemplate.update("DELETE FROM post_view WHERE post_id IN "
					+ "(SELECT id FROM post WHERE writer_id BETWEEN 1511 AND 1519)");
			this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 1511 AND 1519");
		}

		// --- 창에 끼워 넣는 측정 ---

		/**
		 * 검증표 <b>①「첫 조회 — 판정의 {@code update post} 직전(INSERT 뒤)에 다른 스레드가 실제 삭제 경로로 그 글을
		 * 지우고 커밋한다」 → 404 {@code P001}. 끼운 삭제가 커밋됐고 그 글은 {@code deleted} 다. 그 글의 판정 행이 없고
		 * {@code view_count} 가 처음 그대로다</b>. 응답만으로는 가르지 못한다 — 고치기 전의 판정도 404 였다. 끝 상태는
		 * {@link #판정이_지워진_글에_쓰지_않았다} 가 본다.
		 */
		@Test
		@DisplayName("첫 조회의 판정 중 update post 직전에 그 글이 지워지면 404 P001 이고 판정 행도 조회수도 남지 않는다")
		void 첫_조회의_판정_중에_지워진_글에는_쓰지_않는다() {
			Post post = 글을_만든다();
			끼운_삭제 삭제 = update_post_직전에_지운다(post.getId());

			Throwable 거부 = catchThrowable(() -> 본다(post));

			assertThat(삭제.끝났다)
					.as("글 삭제가 판정의 update post 전에 커밋돼야 이 측정이 창을 본다. 상세 조회가 던진 것: %s", 거부)
					.isTrue();
			판정이_지워진_글에_쓰지_않았다(post, 거부, List.of());
		}

		/**
		 * 검증표 <b>②「창이 지난 판정 행(기준 시각이 24시간보다 이전)의 조회 — 판정의 {@code update post} 직전(조건부 UPDATE
		 * 뒤)에 ① 과 같은 삭제」 → 404 {@code P001}. 그 판정 행의 기준 시각과 {@code view_count} 가 처음 그대로다</b>.
		 *
		 * <p>판정이 창이 지난 행의 길로 갔는지 — 조건부 UPDATE 가 1 행이었는지 — 를 판정 행의 문장으로 함께 본다. 그 길이
		 * 아니면 이 테스트는 ① 을 다시 보는 것이다.
		 */
		@Test
		@DisplayName("창이 지난 조회의 판정 중 update post 직전에 그 글이 지워지면 404 P001 이고 기준 시각도 조회수도 처음 그대로다")
		void 창이_지난_조회의_판정_중에_지워진_글에는_쓰지_않는다() {
			Post post = 글을_만든다();
			판정_행 처음_판정_행 = 창이_지난_판정_행을_둔다(post);
			끼운_삭제 삭제 = update_post_직전에_지운다(post.getId());

			Throwable 거부 = catchThrowable(() -> 본다(post));

			assertThat(삭제.끝났다)
					.as("글 삭제가 판정의 update post 전에 커밋돼야 이 측정이 창을 본다. 상세 조회가 던진 것: %s", 거부)
					.isTrue();
			assertThat(판정_행의_문장()).extracting(조회수_판정_중의_글_삭제::종류)
					.as("판정이 창이 지난 행의 길로 갔다 — 조건부 UPDATE 가 1 행이면 존재 확인과 INSERT 가 없다")
					.containsExactly("update post_view");
			판정이_지워진_글에_쓰지_않았다(post, 거부, List.of(처음_판정_행));
		}

		/**
		 * 검증표 <b>③「① 의 삭제가 쓰고 커밋하기 전에 판정의 {@code update post} 가 나간다 — 끼운 삭제를 다른 스레드의
		 * 바깥 트랜잭션에 두고 H2 의 잠금 대기 한도(2000 ms) 안에서 커밋한다」 → 판정이 그 커밋을 기다린 뒤 404
		 * {@code P001}. 끝 상태가 ① 과 같다</b>. 끼운 삭제의 커밋이 훅이 돌아간 뒤라는 것과 상세 조회가 그 커밋 뒤에
		 * 끝났다는 것을 함께 본다 ({@link #끼운_삭제를_기다린_뒤다}) — 끝 상태만 보면 커밋이 +1 보다 먼저 된 실행도
		 * 녹색이라 ③ 이 조용히 ① 이 된다 (B-40 의 ③ 과 같은 까닭).
		 */
		@Test
		@DisplayName("끼운 글 삭제가 쓰고 커밋하기 전에 판정의 update post 가 나가면 그 커밋을 기다린 뒤 404 P001 이고 판정 행도 조회수도 남지 않는다")
		void 커밋_전의_삭제를_기다린_판정도_지워진_글에_쓰지_않는다() {
			Post post = 글을_만든다();
			미룬_삭제 삭제 = update_post_직전에_지우고_커밋을_미룬다(post.getId());

			Throwable 거부 = catchThrowable(() -> 본다(post));
			long 상세_조회가_끝난_시각 = System.nanoTime();

			끼운_삭제를_기다린_뒤다(삭제, 상세_조회가_끝난_시각, 거부);
			판정이_지워진_글에_쓰지_않았다(post, 거부, List.of());
		}

		// --- 판정 행의 문장 ---

		/**
		 * 검증표 <b>④「정상 판정 — 첫 조회와 창이 지난 조회 — 이 낸 판정 행의 문장」 → 첫 조회는 {@code update post_view}·
		 * {@code select … from post_view}·{@code insert into post_view} 가, 창이 지난 조회는 {@code update post_view} 가
		 * 모였다. 그 문장들에 {@code post} 를 읽는 부분질의가 없다</b> (sp-docs/domain-model.md §4.5 — 판정 행의 문장에는
		 * 글 조건을 싣지 않는다).
		 *
		 * <p>모은 문장의 종류를 먼저 본다 — 수집기가 꽂히지 않았으면 빈 목록이라 그 단언이 빨갛다. 부분질의는 {@code from}·
		 * {@code join} 뒤의 테이블 이름으로 본다 — {@code post_view} 는 {@code post} 가 아니다.
		 */
		@ParameterizedTest(name = "{0}")
		@ValueSource(strings = {"첫 조회", "창이 지난 조회"})
		@DisplayName("정상 판정의 판정 행 문장에는 post 를 읽는 부분질의가 없다")
		void 판정_행의_문장은_글을_읽지_않는다(String 조회) {
			Post post = 글을_만든다();
			List<String> 기대 = switch (조회) {
				case "첫 조회" -> List.of("update post_view", "select from post_view", "insert into post_view");
				case "창이 지난 조회" -> {
					창이_지난_판정_행을_둔다(post);
					yield List.of("update post_view");
				}
				default -> throw new IllegalArgumentException(조회);
			};
			this.발행된_문장.비운다();

			본다(post);

			List<String> 문장들 = 판정_행의_문장();
			assertThat(문장들).extracting(조회수_판정_중의_글_삭제::종류)
					.as("정상 판정의 판정 행 문장이 모였다 — 수집기가 꽂히지 않았으면 빈 목록이다")
					.containsExactlyElementsOf(기대);
			assertThat(문장들).allSatisfy(문장 -> assertThat(문장)
					.as("판정 행의 문장에 글 조건을 싣지 않는다 — post 를 읽는 부분질의가 없다 (sp-docs/domain-model.md §4.5)")
					.doesNotContainPattern("\\b(from|join) post\\b"));
		}

		// --- 끝 상태 ---

		/**
		 * ①·②·③ 의 끝 상태 — 404 {@code P001}, 끼운 삭제가 커밋되어 그 글은 지워졌고, 판정 행과 {@code view_count} 가
		 * 처음 그대로다. 응답은 고치기 전의 판정도 같다 — 가르는 것은 판정 행과 {@code view_count} 다.
		 */
		private void 판정이_지워진_글에_쓰지_않았다(Post post, Throwable 거부, List<판정_행> 처음_판정_행) {
			assertThat(거부)
					.as("판정 중에 지워진 글의 상세 조회는 404 P001 이다 (sp-docs/requirements/board.md §9.2)")
					.isInstanceOf(BusinessException.class)
					.extracting(e -> ((BusinessException) e).getErrorCode())
					.isEqualTo(ErrorCode.POST_NOT_FOUND);
			assertThat(지워졌다(post.getId())).as("끼운 삭제가 커밋됐다").isTrue();
			assertThat(판정_행들(post.getId()))
					.as("판정 중에 지워진 글에 판정 행을 새로 남기지도 기준 시각을 옮기지도 않는다 "
							+ "(sp-docs/requirements/board.md §9.2)")
					.containsExactlyElementsOf(처음_판정_행);
			assertThat(커밋된_조회수(post.getId()))
					.as("판정 중에 지워진 글의 view_count 가 오르지 않는다 (sp-docs/requirements/board.md §9.3 의 +1 행)")
					.isZero();
		}

		/**
		 * ③ 의 가드. 끼운 삭제가 쓰고 커밋까지 끝났고, 그 커밋을 훅이 돌아간 뒤 — 이 스레드가 판정의 {@code update post}
		 * 를 보낸 뒤 — 에 시작했으며, 상세 조회는 그 커밋이 시작된 뒤에 끝났다. 마지막 단언은 판정의 +1 이 끼운 삭제가
		 * 쥔 행의 락을 기다렸다는 것이다 — 락이 없으면 상세 조회는 끼운 삭제가 커밋을 시작하기
		 * {@link #커밋_지연_밀리초} 전에 끝난다.
		 */
		private void 끼운_삭제를_기다린_뒤다(미룬_삭제 삭제, long 끝난_시각, Throwable 거부) {
			assertThat(삭제.끝날_때까지_기다린다())
					.as("끼운 삭제가 쓰고 커밋까지 끝나야 이 측정이 창을 본다. 상세 조회가 던진 것: %s", 거부)
					.isNull();
			assertThat(삭제.커밋을_시작한_시각.get() - 삭제.훅이_돌아간_시각.get())
					.as("끼운 삭제의 커밋은 훅이 돌아간 뒤 — 이 스레드가 판정의 update post 를 보낸 뒤 — 에 시작했다")
					.isPositive();
			assertThat(끝난_시각 - 삭제.커밋을_시작한_시각.get())
					.as("상세 조회는 끼운 삭제가 커밋을 시작한 뒤에 끝났다 — 판정의 +1 이 그 커밋을 기다렸다")
					.isPositive();
		}

		// --- 끼워넣기 도구 ---

		/**
		 * ①·② 의 끼워넣기. 모은 문장을 비우고, 이 스레드가 {@code update post} — 판정의 +1 — 를 내기 직전에 그 글의
		 * 삭제를 실제 경로로 다른 스레드에서 커밋까지 돌린다. 끼운 삭제도 {@code update post} 를 내므로 훅이 그 스레드에서도
		 * 불린다 — 이 스레드에서만 끼운다. 끝나지 않거나 실패하면 훅이 {@link IllegalStateException} 을 던지고 상세 조회가
		 * 그것으로 끝난다.
		 */
		private 끼운_삭제 update_post_직전에_지운다(Long postId) {
			Thread 이_스레드 = Thread.currentThread();
			끼운_삭제 기록 = new 끼운_삭제();
			this.발행된_문장.비운다();
			this.발행된_문장.훅을_건다(sql -> sql.startsWith("update post "), () -> {
				if (Thread.currentThread() == 이_스레드) {
					다른_스레드에서_커밋까지_돌린다(() -> this.postService.delete(postId, user(작성자)));
					기록.끝났다.set(true);
				}
			});
			return 기록;
		}

		/**
		 * ③ 의 끼워넣기. 모은 문장을 비우고, 이 스레드가 {@code update post} 를 내기 직전에 다른 스레드의 바깥
		 * 트랜잭션에서 그 글의 삭제를 실제 경로로 돌려 쓰게 하고 커밋은 미룬다. {@code PostService.delete} 는
		 * {@code @Transactional} 이라 그 바깥 트랜잭션에 참여하고, 바깥 트랜잭션이 끝날 때 커밋된다. 삭제의 쓰기는 벌크
		 * 문장이라 그 안에서 이미 나갔다.
		 *
		 * <p>훅은 그 쓰기를 기다렸다 돌아가고, 다른 스레드는 훅이 돌아간 뒤 {@link #커밋_지연_밀리초} 를 쉬고 커밋한다 —
		 * 판정의 +1 은 그 사이에 나가 끼운 삭제가 쥔 행의 락을 기다린다. 이 스레드에서만 끼운다 — 위 도구와 같은 까닭이다.
		 */
		private 미룬_삭제 update_post_직전에_지우고_커밋을_미룬다(Long postId) {
			Thread 이_스레드 = Thread.currentThread();
			TransactionTemplate 바깥_트랜잭션 = new TransactionTemplate(this.transactionManager);
			미룬_삭제 기록 = new 미룬_삭제();
			this.발행된_문장.비운다();
			this.발행된_문장.훅을_건다(sql -> sql.startsWith("update post "), () -> {
				if (Thread.currentThread() != 이_스레드) {
					return;
				}
				CountDownLatch 썼다 = new CountDownLatch(1);
				CountDownLatch 훅이_돌아간다 = new CountDownLatch(1);
				기록.결과 = 기록.다른_스레드.submit(() -> 바깥_트랜잭션.executeWithoutResult(status -> {
					this.postService.delete(postId, user(작성자));
					썼다.countDown();
					기다린다(훅이_돌아간다, "훅이 돌아가지 않았다 — 끼운 삭제의 커밋을 판정의 +1 뒤로 미룰 수 없다");
					쉰다(커밋_지연_밀리초);
					기록.커밋을_시작한_시각.set(System.nanoTime());
				}));
				기다린다(썼다, "끼운 삭제가 쓰지 않았다 — 이 측정은 커밋을 기다리는 판정을 볼 수 없다");
				기록.훅이_돌아간_시각.set(System.nanoTime());
				훅이_돌아간다.countDown();
			});
			return 기록;
		}

		/**
		 * 글 삭제를 다른 스레드에서 돌리고 커밋까지 기다린다. <b>다른 스레드여야 한다</b> — 부르는 스레드에는 판정의
		 * 트랜잭션이 묶여 있어 같은 스레드의 호출은 그 트랜잭션에 참여한다. 끝나지 않거나 실패하면
		 * {@link IllegalStateException} 으로 터진다.
		 */
		private void 다른_스레드에서_커밋까지_돌린다(Runnable 끼울_쓰기) {
			ExecutorService 다른_스레드 = Executors.newSingleThreadExecutor();
			try {
				다른_스레드.submit(끼울_쓰기).get(대기_한도_초, TimeUnit.SECONDS);
			}
			catch (InterruptedException | ExecutionException | TimeoutException ex) {
				throw new IllegalStateException("끼운 글 삭제가 커밋되지 않았다 — 이 측정은 창을 볼 수 없다", ex);
			}
			finally {
				다른_스레드.shutdownNow();
			}
		}

		private void 기다린다(CountDownLatch 신호, String 실패하면) {
			try {
				if (!신호.await(대기_한도_초, TimeUnit.SECONDS)) {
					throw new IllegalStateException(실패하면);
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(실패하면, ex);
			}
		}

		private void 쉰다(long 밀리초) {
			try {
				Thread.sleep(밀리초);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("끼운 삭제의 커밋을 미루는 동안 끊겼다", ex);
			}
		}

		/** ①·② 의 끼운 삭제. 훅이 커밋까지 돌렸는지다. */
		private static final class 끼운_삭제 {

			private final AtomicBoolean 끝났다 = new AtomicBoolean();

		}

		/**
		 * ③ 의 끼운 삭제. 시각은 {@link System#nanoTime()} 이고 0 이면 그 자리에 닿지 않았다. 다른 스레드는 훅이 돌 때
		 * 끼운 일을 넘겨받고, {@link #끝날_때까지_기다린다()} 가 닫는다.
		 */
		private static final class 미룬_삭제 {

			private final ExecutorService 다른_스레드 = Executors.newSingleThreadExecutor();

			private final AtomicLong 훅이_돌아간_시각 = new AtomicLong();

			private final AtomicLong 커밋을_시작한_시각 = new AtomicLong();

			private volatile Future<?> 결과;

			/** 끼운 삭제가 끝나기를 기다린다. 커밋까지 끝났으면 {@code null}, 아니면 그 까닭이다. */
			Throwable 끝날_때까지_기다린다() {
				try {
					if (this.결과 == null) {
						return new IllegalStateException("훅이 돌지 않았다 — 이 스레드가 update post 를 내지 않았다");
					}
					this.결과.get(대기_한도_초 * 3L, TimeUnit.SECONDS);
					return null;
				}
				catch (ExecutionException ex) {
					return ex.getCause();
				}
				catch (InterruptedException | TimeoutException ex) {
					return ex;
				}
				finally {
					this.다른_스레드.shutdownNow();
				}
			}

		}

		// --- 픽스처 ---

		private void 본다(Post post) {
			this.postService.getDetail(post.getId(), user(조회자), REMOTE_ADDR);
		}

		/** {@code FREE} 의 글. 집계는 모두 0 이다. */
		private Post 글을_만든다() {
			return this.postRepository.saveAndFlush(Post.builder()
					.writerId(작성자)
					.writerNickname("글작성자")
					.title("판정 대상")
					.content("본문")
					.build());
		}

		/**
		 * 조회자의 판정 행을 판정을 거치지 않고 둔다 — 기준 시각은 지금보다 {@link #창이_지난_시간} 시간 앞이고 초로 자른다.
		 * 판정 키는 상세 조회가 쓰는 {@link ViewerKeyFactory} 에서 받는다. 영향 행이 1 이 아니면 그 자리에서 터진다.
		 */
		private 판정_행 창이_지난_판정_행을_둔다(Post post) {
			판정_행 행 = new 판정_행(this.viewerKeyFactory.keyOf(user(조회자), REMOTE_ADDR),
					LocalDateTime.now().minusHours(창이_지난_시간).truncatedTo(ChronoUnit.SECONDS));
			int inserted = this.jdbcTemplate.update(
					"INSERT INTO post_view (post_id, viewer_key, viewed_at) VALUES (?, ?, ?)",
					post.getId(), 행.판정_키(), 행.기준_시각());
			if (inserted != 1) {
				throw new IllegalStateException("판정 행 픽스처가 1 행이 아니다: " + inserted);
			}
			return 행;
		}

		/** 모은 문장 중 판정 행의 문장 — {@code post_view} 를 쓰거나 읽는 문장. 수집된 순서 그대로다. */
		private List<String> 판정_행의_문장() {
			return this.발행된_문장.발행된_모든_문장().stream()
					.filter(sql -> sql.startsWith("update post_view ") || sql.startsWith("insert into post_view ")
							|| (sql.startsWith("select ") && sql.contains(" from post_view ")))
					.toList();
		}

		/** 판정 행의 문장의 머리. {@link #판정_행의_문장()} 이 거른 문장만 받는다. */
		private static String 종류(String 판정_행의_문장) {
			if (판정_행의_문장.startsWith("update post_view ")) {
				return "update post_view";
			}
			if (판정_행의_문장.startsWith("insert into post_view ")) {
				return "insert into post_view";
			}
			return "select from post_view";
		}

		/** JPA 를 거치지 않고 커밋된 판정 행을 읽는다. 넣은 차례({@code id})다. */
		private List<판정_행> 판정_행들(Long postId) {
			return this.jdbcTemplate.query(
					"SELECT viewer_key, viewed_at FROM post_view WHERE post_id = ? ORDER BY id",
					(행, 번호) -> new 판정_행(행.getString("viewer_key"), 행.getObject("viewed_at", LocalDateTime.class)),
					postId);
		}

		/** JPA 를 거치지 않고 커밋된 값을 읽는다. 다른 스레드가 커밋한 것을 봐야 한다. */
		private long 커밋된_조회수(Long postId) {
			Long count = this.jdbcTemplate.queryForObject(
					"SELECT view_count FROM post WHERE id = ?", Long.class, postId);
			return count == null ? 0 : count;
		}

		private boolean 지워졌다(Long postId) {
			return Boolean.TRUE.equals(this.jdbcTemplate.queryForObject(
					"SELECT deleted FROM post WHERE id = ?", Boolean.class, postId));
		}

		/** 커밋된 판정 행 중 이 클래스가 보는 것. */
		private record 판정_행(String 판정_키, LocalDateTime 기준_시각) {
		}

	}

	/**
	 * 발행된 SQL 을 모으고, 지정한 문장이 <b>발행되기 직전에</b> 훅을 돌린다. Hibernate 의
	 * {@code StatementInspector} 라 문장이 JDBC 로 넘어가기 전에 불린다.
	 *
	 * <p><b>로그·통계 설정에 기대지 않는다.</b> {@code org.hibernate.SQL} 로거나
	 * {@code show-sql}·{@code generate_statistics} 를 읽는 수단은 그 설정이 꺼지면 조용히 빈
	 * 결과를 돌려준다. 이 수집기는 테스트가 직접 꽂고, 꽂히지 않으면 단언이 빈 목록에서
	 * 터진다 (sp-docs/process/review-policy.md §4.1).
	 *
	 * <p>{@code CommentServiceTest} 에 같은 모양의 수집기가 있다. 그쪽은 package-private 이고
	 * 다른 패키지라 여기서 쓸 수 없다 — 끌어올리려면 B-10 의 테스트 파일을 함께 고쳐야 한다.
	 *
	 * <p><b>스케줄러 스레드의 문장은 모으지 않고 훅도 돌리지 않는다.</b> 판정 행의 정리 작업
	 * ({@code PostViewCleanup}, B-21)이 컨텍스트가 뜬 직후 그 스레드에서 {@code delete from post_view}
	 * 를 낸다 — 테스트가 낸 문장이 아니다. 정리를 수집 창 안에서 스케줄러 스레드로 돌린 프로브에서
	 * {@code LikeServiceTest} 의 수집기가 그 문장을 모았고 첫 문장 단언이 빨갰다 (2026-11-17 B-21
	 * 실측). 테스트가 띄운 스레드의 문장은 그대로 모은다 — 동시 조회의 훅이 그 스레드에서 돈다. 스케줄러
	 * 스레드는 이름의 접두어로 가르고, 접두어는 컨텍스트의 스케줄러에서 받는다. 2026-12-14 B-43 부터 이 수집기를
	 * 꽂는 컨텍스트는 그 작업을 대역으로 바꾸므로({@link PostServiceTest#postViewCleanup}) 그 문장이 나지 않는다 — 대역을
	 * 거두면 다시 나므로 거르기를 그대로 둔다.
	 */
	static class StatementRecorder implements StatementInspector {

		private final List<String> 발행된_문장 = new CopyOnWriteArrayList<>();

		private final String 스케줄러_스레드_접두어;

		private volatile Predicate<String> 훅_대상 = sql -> false;

		private volatile Runnable 훅 = () -> {
		};

		/** 스레드마다 한 번만 돈다. 한 스레드가 두 번 모이면 집결지가 다시 닫혀 열리지 않는다. */
		private final ThreadLocal<Boolean> 훅_소진 = ThreadLocal.withInitial(() -> false);

		StatementRecorder(String 스케줄러_스레드_접두어) {
			this.스케줄러_스레드_접두어 = 스케줄러_스레드_접두어;
		}

		@Override
		public String inspect(String sql) {
			if (Thread.currentThread().getName().startsWith(this.스케줄러_스레드_접두어)) {
				return sql;
			}
			this.발행된_문장.add(sql);
			if (!this.훅_소진.get() && this.훅_대상.test(정규화(sql))) {
				this.훅_소진.set(true);
				this.훅.run();
			}
			return sql;
		}

		void 훅을_건다(Predicate<String> 대상, Runnable 훅) {
			this.훅_대상 = 대상;
			this.훅 = 훅;
		}

		void 비운다() {
			this.발행된_문장.clear();
			this.훅_대상 = sql -> false;
			this.훅 = () -> {
			};
			this.훅_소진.remove();
		}

		/**
		 * {@code post} 를 바꾸는 UPDATE 만. 소문자·공백이 정규화된 문장이다. 테이블 이름 뒤의 공백까지
		 * 본다 — {@code update post_view} 는 {@code post} 를 바꾸는 문장이 아니다 (B-21).
		 */
		List<String> 발행된_post_UPDATE() {
			return this.발행된_문장.stream()
					.map(StatementRecorder::정규화)
					.filter(sql -> sql.startsWith("update post "))
					.toList();
		}

		/** {@code attachment} 를 읽는 SELECT 만. 소문자·공백이 정규화된 문장이다 (B-24). */
		List<String> 발행된_attachment_SELECT() {
			return this.발행된_문장.stream()
					.map(StatementRecorder::정규화)
					.filter(sql -> sql.startsWith("select ") && sql.contains(" from attachment "))
					.toList();
		}

		/** {@code comment} 를 바꾸는 UPDATE 만. 소문자·공백이 정규화된 문장이다 (B-40). */
		List<String> 발행된_comment_UPDATE() {
			return this.발행된_문장.stream()
					.map(StatementRecorder::정규화)
					.filter(sql -> sql.startsWith("update comment "))
					.toList();
		}

		/** 쓰기 문장(UPDATE·INSERT·DELETE)만. 수집된 순서 그대로이고 정규화된 문장이다 (B-40). */
		List<String> 발행된_쓰기() {
			return this.발행된_문장.stream()
					.map(StatementRecorder::정규화)
					.filter(sql -> sql.startsWith("update ") || sql.startsWith("insert ")
							|| sql.startsWith("delete "))
					.toList();
		}

		/** 모은 문장 모두. 수집된 순서 그대로이고 정규화된 문장이다 (B-40). */
		List<String> 발행된_모든_문장() {
			return this.발행된_문장.stream()
					.map(StatementRecorder::정규화)
					.toList();
		}

		/**
		 * 정규화된 쓰기 문장의 머리 — {@code update <테이블>}, {@code insert into <테이블>},
		 * {@code delete from <테이블>} (B-40). {@code CommentServiceTest} 의 같은 이름의 메서드와 같다.
		 */
		static String 쓰기의_머리(String 정규화된_쓰기) {
			String[] 낱말 = 정규화된_쓰기.split(" ");
			return "update".equals(낱말[0])
					? 낱말[0] + " " + 낱말[1]
					: 낱말[0] + " " + 낱말[1] + " " + 낱말[2];
		}

		/**
		 * 정규화된 {@code update <테이블> [별칭] set … [where …]} 문장이 싣는 컬럼 이름들 (B-40). 문장의 차례이고 별칭
		 * 접두어({@code p1_0.})를 뗀다. 대입은 괄호 밖의 쉼표로 가른다 — {@code category=coalesce(?,p1_0.category)} 의
		 * 쉼표는 대입의 경계가 아니다. {@code set} 이 없으면 {@link IllegalArgumentException} 이다.
		 * {@code CommentServiceTest} 의 같은 이름의 메서드에 괄호를 더했다.
		 */
		static List<String> 갱신하는_컬럼(String 정규화된_UPDATE) {
			int set = 정규화된_UPDATE.indexOf(" set ");
			if (set < 0) {
				throw new IllegalArgumentException("set 절이 없다: " + 정규화된_UPDATE);
			}
			int where = 정규화된_UPDATE.indexOf(" where ", set);
			String 대입들 = 정규화된_UPDATE.substring(
					set + " set ".length(), where < 0 ? 정규화된_UPDATE.length() : where);
			List<String> 컬럼 = new ArrayList<>();
			int 깊이 = 0;
			int 시작 = 0;
			for (int i = 0; i <= 대입들.length(); i++) {
				char 글자 = i < 대입들.length() ? 대입들.charAt(i) : ',';
				if (글자 == '(') {
					깊이++;
				}
				else if (글자 == ')') {
					깊이--;
				}
				else if (글자 == ',' && 깊이 == 0) {
					String 이름 = 대입들.substring(시작, i).split("=")[0].trim();
					컬럼.add(이름.substring(이름.lastIndexOf('.') + 1));
					시작 = i + 1;
				}
			}
			return 컬럼;
		}

		private static String 정규화(String sql) {
			return sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
		}

	}

	/**
	 * {@link StatementRecorder} 를 Hibernate 에 꽂는다. {@code @TestConfiguration} 이므로
	 * {@code @SpringBootConfiguration} 탐색을 막지 않고 덧붙는다.
	 */
	@TestConfiguration
	static class StatementRecorderConfig {

		@Bean
		StatementRecorder statementRecorder(ThreadPoolTaskScheduler taskScheduler) {
			return new StatementRecorder(taskScheduler.getThreadNamePrefix());
		}

		@Bean
		HibernatePropertiesCustomizer statementRecorderRegistration(StatementRecorder recorder) {
			return properties -> properties.put(AvailableSettings.STATEMENT_INSPECTOR, recorder);
		}

	}

	/** sp-docs/api-contract.md §6 의 Claim 으로 만든 주체. {@code nickname} 은 없다. */
	private static LoginMember user(long accountId) {
		return new LoginMember(accountId, ROLE_USER);
	}

	private static LoginMember admin(long accountId) {
		return new LoginMember(accountId, ROLE_ADMIN);
	}

	private Post savedPost(long writerId, String nickname, String title, String content) {
		return this.postRepository.saveAndFlush(Post.builder()
				.writerId(writerId)
				.writerNickname(nickname)
				.title(title)
				.content(content)
				.build());
	}

	/**
	 * 카테고리를 정해 둔 글. USER 의 {@code NOTICE} 글처럼 API 로는 만들 수 없는 픽스처도
	 * 여기서 만든다 (B-19 검증표의 "테스트 데이터").
	 */
	private Post savedPost(long writerId, PostCategory category) {
		return this.postRepository.saveAndFlush(Post.builder()
				.writerId(writerId)
				.writerNickname("카테고리작성자")
				.title("원래 제목")
				.content("원래 본문")
				.category(category)
				.build());
	}

	private Comment savedComment(Post post, long writerId, String content) {
		return this.commentRepository.saveAndFlush(Comment.builder()
				.post(post)
				.writerId(writerId)
				.writerNickname("댓글작성자")
				.content(content)
				.build());
	}

	private long 활성_댓글_수(Long postId) {
		Long count = this.jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM comment WHERE post_id = ? AND deleted = FALSE",
				Long.class, postId);
		return count == null ? 0 : count;
	}

	private int rowCount(long writerId) {
		Integer count = this.jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM post WHERE writer_id = ?", Integer.class, writerId);
		return count == null ? 0 : count;
	}

}
