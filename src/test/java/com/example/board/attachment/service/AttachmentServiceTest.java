package com.example.board.attachment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.board.attachment.dto.AttachmentResponse;
import com.example.board.attachment.repository.AttachmentRepository;
import com.example.board.attachment.storage.AttachmentStorage;
import com.example.board.global.error.BusinessException;
import com.example.board.global.error.ErrorCode;
import com.example.board.global.security.LoginMember;
import com.example.board.post.entity.Post;
import com.example.board.post.repository.PostRepository;
import com.example.board.post.service.PostService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * sp-docs/plan/phase2-board.md B-23 검증 표 중 HTTP 로 만들 수 없는 경로다 — 동시 올리기, INSERT 가
 * 실패하는 경로, 판정과 조건부 UPDATE 사이에 지워진 글. B-24 검증 표의 같은 첨부의 동시 지우기와 B-35
 * 검증 표의 ④(일관된 지우기의 WARN 없음), B-38 검증표의 ②~⑥(지우기의 판정 뒤에 지워진 글과 지우기가 낸
 * 문장)도 여기다. 상태 코드·응답·판정 순서는
 * {@link com.example.board.attachment.controller.AttachmentControllerTest} 가 본다.
 *
 * <p>정본은 sp-docs/domain-model.md §6.2 (흐름·상한의 원자적 판정·실패하면 쓴 파일을 지운다),
 * sp-docs/requirements/board.md §11 이다.
 *
 * <p>리포지터리는 H2 를 그대로 쓴다 — 상한은 커밋된 행과 집계를 봐야 확인된다.
 * {@link AttachmentRepository}·{@link AttachmentStorage} 는 스파이다. 대역으로 바꾸는 것은 INSERT
 * 의 실패와, 파일 쓰기에서 스레드를 세우는 집결지뿐이고 나머지는 실제 빈에 위임된다. 커밋된 값은
 * {@code JdbcTemplate} 으로 읽는다 — 서비스가 스스로 커밋한다.
 *
 * <p><b>저장 루트는 테스트마다 비운 임시 디렉터리다</b> (sp-docs/tech-stack.md §4.5). 「남은 파일」 은
 * 그 디렉터리를 실제로 세어 본다.
 *
 * <p>픽스처의 {@code writerId} 는 1401~1449 를 쓴다. 같은 JVM 의 모든 테스트가 하나의 H2 DB 를
 * 보므로 (sp-docs/tech-stack.md §5.3) 2026-11-18 에 테스트 소스 전체에서 그 값을 쓰는 곳이 없는
 * 것을 확인하고 골랐다. {@code @AfterEach} 가 자기 대역의 글과 그 글의 첨부만 지운다 — 첨부를
 * 먼저 지운다({@code fk_attachment_post_id}).
 */
@SpringBootTest
@ActiveProfiles("test")
class AttachmentServiceTest {

	/** 글당 활성 첨부의 상한. 정본: sp-docs/requirements/board.md §11 의 「개수」 줄. 리터럴이다. */
	private static final int 상한 = 10;

	/** 동시 요청 수. 하나만 성공하고 나머지가 상한에 걸리려면 둘 이상이어야 한다. */
	private static final int 동시_요청 = 6;

	/** 집결지·출발선을 기다리는 한도. 넘으면 끼워넣기가 강제되지 않은 것이므로 터진다. */
	private static final int 대기_한도_초 = 10;

	/** PNG 머리 (sp-docs/requirements/board.md §11 의 표) 뒤에 이미지가 아닌 바이트. */
	private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3};

	/** B-38 ⑤ 의 남 — 그 글의 작성자가 아닌 계정. 글을 쓰지 않으므로 정리 조건이 아니다. */
	private static final long 남 = 1448L;

	/**
	 * B-38 ③ 에서 끼운 글 삭제가 훅이 돌아간 뒤 커밋을 미루는 시간. 지우기의 {@code update post} 가 그 사이에 나가 그 글
	 * 행의 락을 기다린다. H2 의 잠금 대기 한도(2000 ms)보다 넉넉히 짧아야 지우기가 시간 초과로 끝나지 않는다.
	 */
	private static final long 커밋_지연_밀리초 = 500;

	/**
	 * B-38 ④ 의 전환 문장 꼴 — {@code update attachment … set … where <outer> post_id in (select id from post … where
	 * <inner>)}. {@code outer} 는 바깥의 조건, {@code inner} 는 부분질의의 조건이다 — 그룹 이름은 라틴 문자만 받는다.
	 * 정규화된 문장(소문자, 공백 하나)에 쓴다. 별칭은 Hibernate 가 붙이는 대로 받는다.
	 */
	private static final Pattern 전환_문장의_꼴 = Pattern.compile(
			"update attachment (?:\\w+ )?set .+? where (?<outer>.+) (?:\\w+\\.)?post_id in ?"
					+ "\\(select (?:\\w+\\.)?id from post (?:\\w+ )?where (?<inner>[^()]+)\\)");

	@TempDir
	static Path storageRoot;

	@DynamicPropertySource
	static void storageRoot(DynamicPropertyRegistry registry) {
		registry.add("attachment.storage-root", () -> storageRoot.toString());
		// Hibernate 가 이 이름으로 인스턴스를 만든다 — 훅은 정적 필드라 테스트가 건다
		registry.add("spring.jpa.properties.hibernate.session_factory.statement_inspector",
				PostUpdateBarrier.class::getName);
	}

	@Autowired
	private AttachmentService attachmentService;

	@Autowired
	private PostRepository postRepository;

	@MockitoSpyBean
	private AttachmentRepository attachmentRepository;

	@MockitoSpyBean
	private AttachmentStorage attachmentStorage;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	/** B-38 의 창에 끼우는 글 삭제의 실제 경로다 (②·③·⑥). ⑤ 의 글도 이 경로로 지운다. */
	@Autowired
	private PostService postService;

	/** B-38 ③ 의 끼운 글 삭제를 감싸는 바깥 트랜잭션을 연다. */
	@Autowired
	private PlatformTransactionManager transactionManager;

	@BeforeEach
	void 저장_루트를_비운다() throws IOException {
		for (Path entry : 저장된_파일()) {
			Files.delete(entry);
		}
	}

	@AfterEach
	void 픽스처_정리() {
		PostUpdateBarrier.푼다();
		this.jdbcTemplate.update("DELETE FROM attachment WHERE post_id IN "
				+ "(SELECT id FROM post WHERE writer_id BETWEEN 1401 AND 1449)");
		this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 1401 AND 1449");
	}

	/**
	 * 검증 표 <b>「상한 하나 아래에서 동시 올리기 N건 → 성공 1, 나머지 409 {@code AT003},
	 * {@code attachment_count} 와 활성 행이 상한, 남은 파일 수 = 행 수」</b> (sp-docs/domain-model.md
	 * §6.2 — 상한은 조건부 UPDATE 하나가 판정한다).
	 *
	 * <p><b>끼워넣기를 강제한다.</b> 스레드는 출발선({@link CountDownLatch})에서 함께 출발하고, 판정을
	 * 모두 지나 파일 쓰기에 들어가는 자리({@link AttachmentStorage#store})에서 집결지를 기다린다 — 모든
	 * 요청이 판정을 지난 뒤에야 첫 파일 쓰기와 그 뒤의 UPDATE 가 시작된다. 그래서 판정 단계(글 읽기)에
	 * 상한 검사를 두는 변이는 모든 요청을 통과시켜 상한을 넘긴다.
	 *
	 * <p>상한 아래의 9개는 파일과 행을 함께 둔다 — 「남은 파일 수 = 행 수」 가 그 9개를 포함해 성립한다.
	 */
	@Test
	@DisplayName("활성 첨부 9개인 글에 동시에 올리면 하나만 성공하고 나머지는 AT003, 집계·활성 행·파일이 모두 10 이다")
	void 동시_올리기는_상한을_넘지_않는다() throws Exception {
		Post post = 게시글을_만든다(1401L);
		파일과_첨부를_둔다(post, 상한 - 1);
		CyclicBarrier 집결지 = new CyclicBarrier(동시_요청);
		willAnswer(invocation -> {
			집결지.await(대기_한도_초, TimeUnit.SECONDS);
			return invocation.callRealMethod();
		}).given(this.attachmentStorage).store(any());

		List<Object> 결과 = 동시에_올린다(post, 1401L);

		List<AttachmentResponse> 성공 = 결과.stream()
				.filter(AttachmentResponse.class::isInstance).map(AttachmentResponse.class::cast).toList();
		List<Object> 실패 = 결과.stream().filter(r -> !(r instanceof AttachmentResponse)).toList();
		assertThat(성공).as("상한 하나 아래에서는 하나만 들어간다").hasSize(1);
		assertThat(실패).hasSize(동시_요청 - 1).allSatisfy(failure -> assertThat(failure)
				.isInstanceOfSatisfying(BusinessException.class,
						ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_LIMIT_EXCEEDED)));
		assertThat(커밋된_집계(post)).isEqualTo(상한);
		assertThat(활성_첨부_수(post)).isEqualTo(상한);
		assertThat(저장된_파일()).as("상한에 걸린 요청이 쓴 파일은 지워진다 — 남은 파일 수 = 행 수")
				.hasSize(활성_첨부_수(post));
		assertThat(저장된_파일()).as("남은 파일은 모두 행의 storage_key 다")
				.extracting(path -> path.getFileName().toString())
				.containsExactlyInAnyOrderElementsOf(this.jdbcTemplate.queryForList(
						"SELECT storage_key FROM attachment WHERE post_id = ?", String.class, post.getId()));
	}

	/**
	 * 검증 표 <b>「INSERT 가 실패하는 경로 → 쓴 파일이 지워진다」</b> (sp-docs/domain-model.md §6.2 의
	 * 「실패하면 0)의 파일을 지운다」). 같은 트랜잭션의 조건부 UPDATE 도 되돌아간다 — 집계와 근거 행의
	 * 쓰기는 한 트랜잭션이다 (§6).
	 *
	 * <p><b>파일이 실제로 쓰였다가 지워졌는지 본다.</b> 쓰지 않아서 없는 것과 구별하려고 저장소가 만든
	 * 이름과 지우기에 넘어간 이름이 같은지 확인한다.
	 */
	@Test
	@DisplayName("INSERT 가 실패하면 쓴 파일을 지우고 집계 증가도 되돌아가며 원래 예외가 나간다")
	void INSERT_가_실패하면_쓴_파일을_지운다() throws Exception {
		Post post = 게시글을_만든다(1402L);
		DataIntegrityViolationException insertFailure = new DataIntegrityViolationException("INSERT 실패 대역");
		willThrow(insertFailure).given(this.attachmentRepository).saveAndFlush(any());
		AtomicReference<String> 쓴_이름 = new AtomicReference<>();
		willAnswer(invocation -> {
			String storageKey = (String) invocation.callRealMethod();
			쓴_이름.set(storageKey);
			return storageKey;
		}).given(this.attachmentStorage).store(any());

		Throwable thrown = catchThrowable(() -> this.attachmentService.upload(post.getId(), 1402L, 파일()));

		assertThat(thrown).as("지우기가 원래의 실패를 바꾸지 않는다").isSameAs(insertFailure);
		assertThat(쓴_이름.get()).as("파일은 판정을 지나 실제로 쓰였다").isNotNull();
		then(this.attachmentStorage).should().delete(쓴_이름.get());
		assertThat(저장된_파일()).as("쓴 파일이 지워졌다").isEmpty();
		assertThat(커밋된_집계(post)).as("조건부 UPDATE 도 되돌아갔다").isZero();
		assertThat(활성_첨부_수(post)).isZero();
	}

	/**
	 * 판정(글 확인)과 조건부 UPDATE 사이에 글이 지워진 경로 — sp-docs/domain-model.md §6.2 의 「1)의
	 * 404 는 그 확인과 커밋 사이에 글이 지워진 경우다」. UPDATE 가 0 행이고 글이 없으므로 409 가 아니라
	 * 404 {@code P001} 이고, 쓴 파일을 지운다. 글은 파일 쓰기 도중에 다른 커넥션으로 지운다.
	 */
	@Test
	@DisplayName("판정 뒤 UPDATE 전에 글이 지워지면 404 P001 이고 쓴 파일을 지운다")
	void 판정_뒤에_지워진_글은_P001() throws Exception {
		Post post = 게시글을_만든다(1403L);
		willAnswer(invocation -> {
			this.jdbcTemplate.update("UPDATE post SET deleted = TRUE WHERE id = ?", post.getId());
			return invocation.callRealMethod();
		}).given(this.attachmentStorage).store(any());

		Throwable thrown = catchThrowable(() -> this.attachmentService.upload(post.getId(), 1403L, 파일()));

		assertThat(thrown).isInstanceOfSatisfying(BusinessException.class,
				ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.POST_NOT_FOUND));
		then(this.attachmentStorage).should().store(any());
		assertThat(저장된_파일()).isEmpty();
		assertThat(커밋된_집계(post)).isZero();
		assertThat(활성_첨부_수(post)).isZero();
	}

	/**
	 * B-25 검증 표 <b>「첨부 올리기의 발행 순서 — {@code update post} 가 {@code insert into attachment}
	 * 보다 먼저다」</b> (sp-docs/domain-model.md §6.2 의 1)·2)). 1) 이 {@code post} 행의 배타 락을 먼저
	 * 잡아야 2) 의 FK 공유 락과 교착하지 않는다 — 2026-11-19 I-07 의 두 연결 프로브에서 순서를 뒤집으면
	 * 실 MySQL 이 5/5 교착했다(첨부 대신 {@code post_like} 의 FK 로 잰 것이다). H2 는 그 교착을 재현하지
	 * 않으므로 결과가 아니라 발행된 문장의 순서를 본다 — 순서를 뒤집은 변이가 B-23 의 테스트를 모두
	 * 통과했던 빈틈이다.
	 *
	 * <p>두 쓰기는 한 트랜잭션의 문장이고 테스트 스레드에서 나간다. 판정의 글 읽기(SELECT)는 셈하지
	 * 않는다.
	 */
	@Test
	@DisplayName("올리기는 update post(attachment_count) 를 insert into attachment 보다 먼저 발행한다")
	void 올리기는_집계_UPDATE_를_INSERT_보다_먼저_발행한다() throws Exception {
		Post post = 게시글을_만든다(1406L);
		PostUpdateBarrier.기록한다();

		this.attachmentService.upload(post.getId(), 1406L, 파일());

		assertThat(PostUpdateBarrier.기록된_문장().stream()
				.filter(sql -> sql.startsWith("update post ") || sql.startsWith("insert into attachment "))
				.map(sql -> sql.startsWith("update post ") ? "update post" : "insert into attachment")
				.toList())
				.as("sp-docs/domain-model.md §6.2 — 집계의 조건부 UPDATE 가 먼저, INSERT 가 뒤다")
				.containsExactly("update post", "insert into attachment");
		assertThat(PostUpdateBarrier.기록된_문장())
				.as("집계 UPDATE 는 attachment_count 를 올리는 문장이다")
				.anyMatch(sql -> sql.startsWith("update post ") && sql.contains("attachment_count"));
	}

	/**
	 * B-24 검증 표 <b>「같은 첨부의 동시 지우기 N건 — 판정 읽기가 어느 쓰기보다 먼저 일어나게 강제한다 →
	 * 성공 1, 나머지 404 {@code AT001}, {@code attachment_count} 가 1 만 준다」</b>
	 * (sp-docs/domain-model.md §6.2 — 첨부의 조건부 전환이 최종 판정이다).
	 *
	 * <p><b>끼워넣기를 강제한다.</b> 스레드는 출발선에서 함께 출발하고, 판정 읽기를 지나 첫 쓰기
	 * ({@code update post …}, 집계 감소)가 발행되기 직전에 집결지를 기다린다 — 모든 요청이 그 첨부를
	 * 활성으로 읽은 뒤에야 첫 쓰기가 실행된다. 그래서 전환에 {@code deleted = false} 조건이 없거나 영향 행
	 * 수를 보지 않는 변이는 모든 요청을 성공시켜 집계를 여러 번 줄인다.
	 *
	 * <p>집계를 활성 첨부 수(3)로 둔다 — 0 에 닿지 않으므로 「1 만 준다」 가 감소의 0 행 가드에 가려지지
	 * 않는다. 파일은 어느 경우에도 지우지 않는다 (sp-docs/requirements/board.md §11).
	 */
	@Test
	@DisplayName("같은 첨부를 동시에 지우면 하나만 204 이고 나머지는 AT001, 집계는 한 번만 준다")
	void 동시_지우기는_집계를_한_번만_줄인다() throws Exception {
		Post post = 게시글을_만든다(1404L);
		파일과_첨부를_둔다(post, 3);
		long 대상 = this.jdbcTemplate.queryForObject(
				"SELECT MIN(id) FROM attachment WHERE post_id = ?", Long.class, post.getId());
		CyclicBarrier 집결지 = new CyclicBarrier(동시_요청);
		PostUpdateBarrier.건다(() -> {
			try {
				집결지.await(대기_한도_초, TimeUnit.SECONDS);
			}
			catch (InterruptedException | BrokenBarrierException | TimeoutException ex) {
				throw new IllegalStateException("첫 쓰기 직전에 모든 스레드가 모이지 않았다 — 끼워넣기가 "
						+ "강제되지 않았으므로 이 측정은 이중 감소를 볼 수 없다", ex);
			}
		});

		List<Object> 결과 = 동시에_실행한다(() -> {
			this.attachmentService.delete(대상, 1404L);
			return 성공;
		});

		assertThat(결과).filteredOn(성공::equals).as("같은 첨부는 한 번만 지워진다").hasSize(1);
		assertThat(결과).filteredOn(r -> !성공.equals(r)).hasSize(동시_요청 - 1)
				.allSatisfy(failure -> assertThat(failure).isInstanceOfSatisfying(BusinessException.class,
						ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND)));
		assertThat(PostUpdateBarrier.통과한_스레드_수())
				.as("모든 요청이 판정을 지나 첫 쓰기에 닿았다 — 강제가 일어났다").isEqualTo(동시_요청);
		assertThat(커밋된_집계(post)).as("집계가 1 만 준다").isEqualTo(2);
		assertThat(활성_첨부_수(post)).isEqualTo(2);
		assertThat(this.jdbcTemplate.queryForObject(
				"SELECT deleted FROM attachment WHERE id = ?", Boolean.class, 대상)).isTrue();
		assertThat(저장된_파일()).as("파일은 지우지 않는다").hasSize(3);
		then(this.attachmentStorage).should(never()).delete(any());
	}

	/**
	 * B-24 검증 표 「집계가 0 인데 활성 첨부를 지우기 → WARN」 의 동시 판이다. <b>WARN 은 전환이 1 행인
	 * 요청에서만 정확히 1 회</b>이고, 지는 요청은 남기지 않는다 — sp-docs/domain-model.md §6.2 의 WARN
	 * 조건(1) 이 0 행이고 2) 가 1 행, 2026-11-19 {@code D-23})을 고정한다.
	 *
	 * <p>집계가 0 이므로 모든 요청의 감소가 0 행이다. 그래서 WARN 을 감소 직후에 남기는 변이는 요청 수만큼
	 * 남긴다. 끼워넣기는 위 테스트와 같다 — 모든 요청이 첨부를 활성으로 읽은 뒤에야 첫 쓰기가 실행된다.
	 */
	@Test
	@DisplayName("집계 0 인 글의 같은 활성 첨부를 동시에 지우면 하나만 204 이고 WARN 은 정확히 1 회다")
	void 집계_0_의_동시_지우기는_WARN_이_한_번이다() throws Exception {
		Post post = 게시글을_만든다(1405L);
		파일과_첨부를_둔다(post, 1);
		this.jdbcTemplate.update("UPDATE post SET attachment_count = 0 WHERE id = ?", post.getId());
		long 대상 = this.jdbcTemplate.queryForObject(
				"SELECT id FROM attachment WHERE post_id = ?", Long.class, post.getId());
		CyclicBarrier 집결지 = new CyclicBarrier(동시_요청);
		PostUpdateBarrier.건다(() -> {
			try {
				집결지.await(대기_한도_초, TimeUnit.SECONDS);
			}
			catch (InterruptedException | BrokenBarrierException | TimeoutException ex) {
				throw new IllegalStateException("첫 쓰기 직전에 모든 스레드가 모이지 않았다", ex);
			}
		});

		Logger logger = (Logger) LoggerFactory.getLogger(AttachmentService.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		Level original = logger.getLevel();
		logger.setLevel(Level.TRACE);
		logger.addAppender(appender);
		List<Object> 결과;
		try {
			결과 = 동시에_실행한다(() -> {
				this.attachmentService.delete(대상, 1405L);
				return 성공;
			});
		}
		finally {
			logger.detachAppender(appender);
			logger.setLevel(original);
			appender.stop();
		}

		assertThat(결과).filteredOn(성공::equals).hasSize(1);
		assertThat(결과).filteredOn(r -> !성공.equals(r)).hasSize(동시_요청 - 1)
				.allSatisfy(failure -> assertThat(failure).isInstanceOfSatisfying(BusinessException.class,
						ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND)));
		assertThat(PostUpdateBarrier.통과한_스레드_수()).isEqualTo(동시_요청);
		assertThat(appender.list).extracting(ILoggingEvent::getLevel)
				.as("어긋난 상태는 전환에 성공한 요청 하나만 알린다 — 되돌아간 요청은 WARN 을 남기지 않는다")
				.containsExactly(Level.WARN);
		assertThat(커밋된_집계(post)).as("음수로 내리지 않는다").isZero();
		assertThat(활성_첨부_수(post)).isZero();
	}

	/**
	 * sp-docs/plan/phase2-board.md B-35 검증 표 <b>④「집계와 활성 첨부가 같은 글에서 하나를 지운다 →
	 * {@code attachment_count} 가 1 준다, {@code AttachmentService} 의 WARN 없음」</b> (sp-docs/domain-model.md
	 * §6 의 표의 어긋난 상태의 줄 — 감소가 1 행이면 어긋난 상태가 아니다).
	 *
	 * <p>위 테스트와 {@code AttachmentControllerTest} 는 어긋난 픽스처의 WARN 을 보고, 일관된 지우기의 「WARN
	 * 없음」 은 보지 않았다 — {@code AttachmentService.delete} 의 WARN 조건을 늘 참으로 둔 변이가 첨부 테스트를
	 * 모두 지났다 (2026-12-08 {@code D-47}). 그 변이는 여기서 빨개진다.
	 *
	 * <p><b>집계가 0 에 닿는 지우기(1 → 0)에서 본다</b> — 감소 뒤의 집계가 0 인지로 WARN 을 가르는 구현은
	 * 일관된 글의 마지막 첨부를 지울 때마다 거짓 경보를 내는데, 집계가 0 에 닿지 않는 지우기로는 드러나지
	 * 않는다 (B-35 리뷰가 쟀다 — 2 → 1 의 지우기에만 이 단언을 두었을 때 그 구현이 전체 스위트를 지났다).
	 */
	@Test
	@DisplayName("집계와 활성 첨부가 하나씩인 글에서 그 첨부를 지우면 집계가 0 이 되고 WARN 을 남기지 않는다")
	void 일관된_지우기는_WARN_을_남기지_않는다() throws Exception {
		Post post = 게시글을_만든다(1407L);
		파일과_첨부를_둔다(post, 1);
		long 대상 = this.jdbcTemplate.queryForObject(
				"SELECT id FROM attachment WHERE post_id = ?", Long.class, post.getId());

		List<Level> 로그 = 서비스_로그_수준(() -> this.attachmentService.delete(대상, 1407L));

		assertThat(커밋된_집계(post)).as("감소가 1 행이다 — 집계가 1 에서 0 으로 준다").isZero();
		assertThat(활성_첨부_수(post)).isZero();
		assertThat(로그).as("근거 행과 어긋난 상태가 아니다 — 집계가 0 에 닿아도 (sp-docs/domain-model.md §6 의 표)")
				.isEmpty();
	}

	// --- B-38: 판정 뒤에 지워진 글과 지우기의 문장 (sp-docs/domain-model.md §6.2 의 첨부 삭제 흐름) ---

	/**
	 * sp-docs/plan/phase2-board.md B-38 검증표 <b>②「지우기의 판정 읽기 뒤 첫 {@code update post} 직전에, 다른
	 * 스레드가 실제 글 삭제 경로로 그 글을 지우고 커밋한다」 → 404 {@code AT001}. 그 첨부는 활성이고
	 * {@code attachment_count} 가 그대로다 — 1) 의 감소가 되돌아갔다. 파일이 그대로다</b>
	 * (sp-docs/requirements/board.md §11, 2026-12-08 {@code D-50}). 판정은 잠그지 않는 읽기라 그 뒤에 글이 지워질 수
	 * 있다 — 전환의 글 조건이 0 행을 낸다.
	 *
	 * <p>끼우는 삭제는 실제 경로({@code PostService.delete})다 — 글 삭제는 첨부 행과 집계를 건드리지 않는다. 집계를 활성
	 * 첨부 수(2)로 둔다 — 감소가 1 행이어야 「되돌아갔다」 가 감소의 0 행 가드에 가려지지 않는다. 고치기 전 코드에서
	 * 여기는 지우기가 예외 없이 끝나(HTTP 로는 204) 빨갰다 (B-38 실측).
	 *
	 * <p><b>이 테스트는 잠그지 않는 재읽기를 가르지 못한다</b> — H2 의 READ COMMITTED 에서는 전환에 글 조건을 두지 않고
	 * 감소 뒤에 글을 다시 읽는 변이도 커밋된 삭제를 본다. 그것은
	 * {@link #정상_지우기의_전환은_그_글의_조건을_IN_부분질의로_싣는다()} 가 문장으로 본다.
	 */
	@Test
	@DisplayName("지우기의 판정 뒤 update post 직전에 그 글이 지워지면 404 AT001 이고 첨부는 활성, 집계와 파일이 그대로다")
	void 판정_뒤에_지워진_글의_첨부는_지우지_않는다() throws Exception {
		Post post = 게시글을_만든다(1408L);
		파일과_첨부를_둔다(post, 2);
		long 대상 = 첫_첨부(post);
		AtomicBoolean 끼운_삭제가_끝났다 = 지우기의_문장_직전에_끼운다("update post",
				() -> this.postService.delete(post.getId(), 작성자(1408L)));

		Throwable 거부 = catchThrowable(() -> this.attachmentService.delete(대상, 1408L));

		assertThat(끼운_삭제가_끝났다)
				.as("글 삭제가 지우기의 판정 뒤, update post 전에 커밋돼야 이 측정이 창을 본다. 지우기가 던진 것: %s", 거부)
				.isTrue();
		글이_지워진_뒤의_거부다(post, 대상, 거부);
	}

	/**
	 * B-38 검증표 <b>③「② 의 글 삭제가 쓰고 커밋하기 전에 지우기의 {@code update post} 가 나간다」 → 지우기가 그 커밋을
	 * 기다린 뒤 404 {@code AT001}. 끝 상태가 ② 와 같다</b>. 끼운 삭제를 다른 스레드의 바깥 트랜잭션에 두고 H2 의 잠금
	 * 대기 한도 안에서 커밋한다 — 지우기의 {@code update post} 가 글 삭제가 쥔 그 글 행의 락을 기다린다.
	 *
	 * <p><b>끝 상태만 보면 ② 와 가릴 수 없다</b> — 끼운 삭제의 커밋이 지우기의 {@code update post} 보다 먼저 된 실행도
	 * 녹색이라 ③ 이 조용히 ② 가 된다. 그래서 끼운 삭제의 커밋이 훅이 돌아간 뒤에 시작했고 지우기가 그 커밋이 시작된
	 * 뒤에 끝났다는 것을 함께 본다 ({@link #끼운_삭제를_기다린_뒤다}) — B-37 의 ③ 과 같다.
	 */
	@Test
	@DisplayName("끼운 글 삭제가 쓰고 커밋하기 전에 지우기의 update post 가 나가면 그 커밋을 기다린 뒤 404 AT001 이고 끝 상태가 같다")
	void 커밋_전의_글_삭제를_기다린_지우기도_첨부를_지우지_않는다() throws Exception {
		Post post = 게시글을_만든다(1409L);
		파일과_첨부를_둔다(post, 2);
		long 대상 = 첫_첨부(post);
		미룬_커밋 끼운_삭제 = 지우기의_update_post_직전에_쓰고_커밋을_미룬다(
				() -> this.postService.delete(post.getId(), 작성자(1409L)));

		Throwable 거부 = catchThrowable(() -> this.attachmentService.delete(대상, 1409L));
		long 지우기가_끝난_시각 = System.nanoTime();

		끼운_삭제를_기다린_뒤다(끼운_삭제, 지우기가_끝난_시각, 거부);
		글이_지워진_뒤의_거부다(post, 대상, 거부);
	}

	/**
	 * B-38 검증표 <b>④「정상 지우기가 낸 쓰기」 → {@code update post} → {@code update attachment} 의 둘이다.
	 * {@code update attachment} 는 {@code id}·{@code deleted} 조건에 더해 그 글의 {@code deleted = false} 를
	 * {@code post_id in (select … from post …)} 로 싣고, 그 부분질의의 {@code where} 는 그 글의 {@code id}
	 * ({@code id = ?})와 {@code deleted = false} 다</b> (sp-docs/domain-model.md §6.2 의 첨부 삭제 2)).
	 *
	 * <p><b>이 테스트가 필요한 까닭</b> — ②·③·⑥ 은 H2 의 READ COMMITTED 에서 행위를 본다. 전환에 글 조건을 두지 않고
	 * 전환 뒤에 잠그지 않는 읽기로 글을 다시 보는 변이도 그 셋을 지난다 — 그 재읽기가 MySQL 의 반복 읽기에서 무엇을
	 * 볼지는 감소에 달렸다 (sp-docs/domain-model.md §6.2 — 문서 근거이고 재지 않았다). 그래서 문장의 모양을 본다.
	 * <ul>
	 * <li>{@code IN} 꼴 — MySQL 문서가 {@code UPDATE t … WHERE col IN (SELECT … FROM s …)} 에서 s 의 행에 공유
	 * next-key 락을 건다고 적은 꼴이다. {@code EXISTS} 상관 부분질의는 H2 에서 같은 응답이지만 그 꼴이 아니다
	 * <li>부분질의의 글 {@code id} 조건 — 없어도 H2 의 행위는 같지만 정본 문장과 다르고, 부분질의가 읽는 글 행마다
	 * 공유 락이 걸릴 것이다 (추론 — sp-docs/domain-model.md §6.2)
	 * </ul>
	 *
	 * <p>쓰기 문장의 목록을 통째로 대조하므로 다른 쓰기가 끼어도 빨개진다. 수집기가 꽂히지 않았으면 빈 목록에서
	 * 빨개진다. 전환 문장은 바깥의 조건과 부분질의의 조건을 나눠 본다 — 한 패턴으로 문장 전체를 훑으면 부분질의의
	 * {@code id = ?} 가 바깥의 첨부 {@code id} 조건으로도 읽힌다.
	 */
	@Test
	@DisplayName("정상 지우기의 쓰기는 update post 와 update attachment 둘이고 전환은 그 글의 id·deleted 를 post_id in (select … from post …) 로 싣는다")
	void 정상_지우기의_전환은_그_글의_조건을_IN_부분질의로_싣는다() throws Exception {
		Post post = 게시글을_만든다(1410L);
		파일과_첨부를_둔다(post, 2);
		long 대상 = 첫_첨부(post);
		PostUpdateBarrier.기록한다();

		this.attachmentService.delete(대상, 1410L);

		List<String> 쓰기 = PostUpdateBarrier.기록된_쓰기();
		assertThat(쓰기)
				.as("감소가 먼저, 전환이 뒤이고 쓰기는 그 둘이다 (sp-docs/domain-model.md §6.2). 수집기가 꽂히지 않았으면 빈 목록이다")
				.extracting(PostUpdateBarrier::쓰기의_머리)
				.containsExactly("update post", "update attachment");
		String 전환 = 쓰기.get(1);
		Matcher 꼴 = 전환_문장의_꼴.matcher(전환);
		assertThat(꼴.matches())
				.as("글 조건은 post_id in (select id from post … where …) 꼴의 IN 부분질의다 (sp-docs/domain-model.md §6.2). "
						+ "문장: %s", 전환)
				.isTrue();
		assertThat(꼴.group("outer"))
				.as("첨부의 id 와 deleted 가 조건이다 — 활성인 그 첨부만 바꾼다. 문장: %s", 전환)
				.containsPattern("\\bid ?= ?\\?")
				.containsPattern("\\bdeleted ?= ?false\\b");
		assertThat(꼴.group("inner"))
				.as("부분질의는 그 글 하나를 id 로 고르고 그 글의 deleted = false 를 본다. 문장: %s", 전환)
				.containsPattern("\\bid ?= ?\\?")
				.containsPattern("\\bdeleted ?= ?false\\b");
	}

	/**
	 * B-38 검증표 <b>⑤「지워진 글의 첨부를 지우는 거부(작성자·남)가 낸 문장」 → 쓰기가 없다 — 거부는 0) 에서
	 * 난다</b> (sp-docs/domain-model.md §6.2 의 첨부 삭제 0)). 글은 실제 삭제 경로로 지운다. 역할별 응답은
	 * {@code AttachmentControllerTest} 의 ① 이 본다.
	 *
	 * <p><b>①~④ 가 가르지 못하는 모양을 가른다.</b> 판정 조회에 글 조건을 두지 않고 전환에만 두면 작성자의 응답은 그대로
	 * {@code AT001} 이지만 그 거부가 {@code update post}·{@code update attachment} 를 냈다가 되돌린다 — 그 변이에서 남은
	 * 403 {@code P002} 라 ① 도 잡는다 (sp-docs/plan/phase2-board.md B-38 의 변이표 「2) 에만 둔다」).
	 *
	 * <p>쓰기가 하나도 없는지를 본다. 수집기가 꽂히지 않았으면 쓰기도 빈 목록이므로 먼저 문장이 모였는지 본다 — 판정의
	 * SELECT 가 있다.
	 */
	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"작성자", "남"})
	@DisplayName("지워진 글의 첨부를 지우는 거부(작성자·남)는 판정 조회에서 나서 쓰기를 내지 않는다")
	void 지워진_글의_첨부를_지우는_거부는_쓰기를_내지_않는다(String 요청자) throws Exception {
		Post post = 게시글을_만든다(1411L);
		파일과_첨부를_둔다(post, 2);
		long 대상 = 첫_첨부(post);
		this.postService.delete(post.getId(), 작성자(1411L));
		long 요청_계정 = "작성자".equals(요청자) ? 1411L : 남;
		PostUpdateBarrier.기록한다();

		Throwable 거부 = catchThrowable(() -> this.attachmentService.delete(대상, 요청_계정));

		List<String> 쓰기 = PostUpdateBarrier.기록된_쓰기();
		assertThat(거부)
				.as("지워진 글의 첨부는 작성자에게도 남에게도 404 AT001 이다 (sp-docs/requirements/board.md §11). 낸 쓰기: %s",
						쓰기)
				.isInstanceOfSatisfying(BusinessException.class,
						ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND));
		assertThat(PostUpdateBarrier.기록된_문장())
				.as("판정의 SELECT 가 모였다 — 수집기가 꽂히지 않았으면 비어 있고 아래 단언은 아무것도 보지 못한다")
				.isNotEmpty();
		assertThat(쓰기)
				.as("거부는 0) 에서 난다 — update post·update attachment 를 냈다가 되돌리지 않는다 "
						+ "(sp-docs/domain-model.md §6.2)")
				.isEmpty();
	}

	/**
	 * B-38 검증표 <b>⑥「집계를 0 으로 둔 글(활성 첨부 하나)에서 지우기의 {@code update attachment} 직전에, 다른
	 * 스레드가 실제 글 삭제 경로로 그 글을 지우고 커밋한다」 → 404 {@code AT001}. 그 첨부는 활성이고
	 * {@code attachment_count} 가 0 이며 {@code AttachmentService} 의 WARN 이 없다 — 2) 의 0 행이 되돌아가 남기지
	 * 않는다. 끼운 글 삭제가 커밋된 것도 단언한다</b>. H2 의 0 행 감소는 {@code post} 행의 락을 쥐지 않아 글 삭제가 그
	 * 자리에 낀다 (sp-docs/domain-model.md §6.2 의 H2 줄).
	 *
	 * <p><b>②·③ 이 가르지 못하는 두 모양을 가른다</b> (sp-docs/plan/phase2-board.md B-38 의 변이표). 전환에 글 조건을
	 * 두지 않고 감소 뒤·전환 앞에서 잠그지 않는 읽기로 글을 다시 보는 변이는 여기서 지워진 글의 첨부를 204·WARN 으로
	 * 지운다 — 글 삭제가 그 읽기 뒤에 낀다. 글 조건을 감소에 두고 그 0 행을 {@code AT001} 로 던지는 변이는 감소가
	 * 0 행이라 바로 {@code AT001} 이고 끼운 글 삭제가 일어나지 않는다 — 첫 단언이 잡는다.
	 */
	@Test
	@DisplayName("집계 0 인 글에서 지우기의 update attachment 직전에 그 글이 지워지면 404 AT001 이고 첨부는 활성, 집계 0, WARN 이 없다")
	void 집계_0_인_글의_전환_직전에_지워진_글도_AT001_이고_WARN_이_없다() throws Exception {
		Post post = 게시글을_만든다(1412L);
		파일과_첨부를_둔다(post, 1);
		this.jdbcTemplate.update("UPDATE post SET attachment_count = 0 WHERE id = ?", post.getId());
		long 대상 = 첫_첨부(post);
		AtomicBoolean 끼운_삭제가_끝났다 = 지우기의_문장_직전에_끼운다("update attachment",
				() -> this.postService.delete(post.getId(), 작성자(1412L)));

		AtomicReference<Throwable> 거부 = new AtomicReference<>();
		List<Level> 로그 = 서비스_로그_수준(
				() -> 거부.set(catchThrowable(() -> this.attachmentService.delete(대상, 1412L))));

		assertThat(끼운_삭제가_끝났다)
				.as("글 삭제가 지우기의 update attachment 직전에 커밋돼야 이 측정이 창을 본다. 지우기가 던진 것: %s", 거부.get())
				.isTrue();
		assertThat(글이_지워졌다(post)).as("끼운 글 삭제가 커밋됐다").isTrue();
		assertThat(거부.get())
				.as("판정 뒤에 지워진 글의 첨부는 404 AT001 이다 (sp-docs/requirements/board.md §11). 남긴 로그: %s", 로그)
				.isInstanceOfSatisfying(BusinessException.class,
						ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND));
		assertThat(첨부가_지워졌다(대상)).as("그 첨부는 활성이다").isFalse();
		assertThat(커밋된_집계(post)).as("집계는 0 그대로다").isZero();
		assertThat(로그)
				.as("2) 가 0 행이면 1) 까지 되돌아가 어긋난 상태의 WARN 을 남기지 않는다 (sp-docs/domain-model.md §6 의 표)")
				.isEmpty();
	}

	/**
	 * ②·③ 의 끝 상태 — 끼운 글 삭제가 커밋됐고 404 {@code AT001} 이며, 그 첨부는 활성이고 집계·활성 첨부·파일이
	 * 픽스처(활성 첨부 둘) 그대로다.
	 */
	private void 글이_지워진_뒤의_거부다(Post post, long 대상, Throwable 거부) throws IOException {
		assertThat(글이_지워졌다(post)).as("끼운 글 삭제가 커밋됐다").isTrue();
		assertThat(거부)
				.as("판정 뒤에 지워진 글의 첨부도 없는 첨부다 — 404 AT001 (sp-docs/requirements/board.md §11)")
				.isInstanceOfSatisfying(BusinessException.class,
						ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND));
		assertThat(첨부가_지워졌다(대상)).as("그 첨부는 활성이다").isFalse();
		assertThat(커밋된_집계(post)).as("1) 의 감소가 되돌아갔다 — attachment_count 가 그대로다").isEqualTo(2);
		assertThat(활성_첨부_수(post)).isEqualTo(2);
		assertThat(저장된_파일()).as("파일이 그대로다").hasSize(2);
	}

	/**
	 * ③ 의 가드. 끼운 삭제가 쓰고 커밋까지 끝났고, 그 커밋을 훅이 돌아간 뒤 — 지우기가 {@code update post} 를 보낸 뒤
	 * — 에 시작했으며, 지우기는 그 커밋이 시작된 뒤에 끝났다. 마지막 단언은 지우기의 {@code update post} 가 글 삭제가
	 * 쥔 그 글 행의 락을 기다렸다는 것이다 — 락이 없으면 지우기는 커밋이 시작되기 {@link #커밋_지연_밀리초} 전에 끝난다.
	 */
	private static void 끼운_삭제를_기다린_뒤다(미룬_커밋 끼운_삭제, long 지우기가_끝난_시각, Throwable 거부) {
		assertThat(끼운_삭제.끝날_때까지_기다린다())
				.as("끼운 삭제가 쓰고 커밋까지 끝나야 이 측정이 창을 본다. 지우기가 던진 것: %s", 거부)
				.isNull();
		assertThat(끼운_삭제.커밋을_시작한_시각() - 끼운_삭제.훅이_돌아간_시각())
				.as("끼운 삭제의 커밋은 훅이 돌아간 뒤 — 지우기가 update post 를 보낸 뒤 — 에 시작했다")
				.isPositive();
		assertThat(지우기가_끝난_시각 - 끼운_삭제.커밋을_시작한_시각())
				.as("지우기는 끼운 삭제가 커밋을 시작한 뒤에 끝났다 — 그 커밋을 기다렸다")
				.isPositive();
	}

	// --- 도구 ---

	/** 동시 지우기의 성공 표지. 지우기는 돌려주는 값이 없다. */
	private static final String 성공 = "204";

	/**
	 * {@code 동시_요청} 개의 스레드가 출발선에서 함께 출발해 같은 작업을 돌린다. 결과는 성공이면 작업이
	 * 돌려준 값, 실패면 그 예외다. 한도 안에 끝나지 않은 요청은 {@link TimeoutException} 으로 담긴다.
	 * 스레드 이름은 {@link PostUpdateBarrier#스레드_접두어} 로 시작한다 — 훅은 그 스레드에서만 돈다.
	 */
	private List<Object> 동시에_실행한다(Callable<Object> 작업) throws InterruptedException {
		AtomicInteger 번호 = new AtomicInteger();
		ExecutorService 풀 = Executors.newFixedThreadPool(동시_요청,
				runnable -> new Thread(runnable, PostUpdateBarrier.스레드_접두어 + 번호.incrementAndGet()));
		CountDownLatch 출발선 = new CountDownLatch(1);
		try {
			List<Future<Object>> futures = new ArrayList<>();
			for (int i = 0; i < 동시_요청; i++) {
				futures.add(풀.submit(() -> {
					if (!출발선.await(대기_한도_초, TimeUnit.SECONDS)) {
						throw new IllegalStateException("출발 신호가 오지 않았다");
					}
					return 작업.call();
				}));
			}
			출발선.countDown();

			List<Object> 결과 = new ArrayList<>();
			for (Future<Object> future : futures) {
				try {
					결과.add(future.get(대기_한도_초 * 3L, TimeUnit.SECONDS));
				}
				catch (ExecutionException ex) {
					결과.add(ex.getCause());
				}
				catch (TimeoutException ex) {
					결과.add(ex);
				}
			}
			return 결과;
		}
		finally {
			풀.shutdownNow();
		}
	}

	/**
	 * {@code update post …} 가 발행되기 직전에 훅을 돌리는 Hibernate {@link StatementInspector}. 한
	 * 스레드의 문장을 순서대로 모으기도 하고({@link #기록한다}, B-25 의 발행 순서 테스트와 B-38 의 ④·⑤), 한
	 * 스레드가 고른 머리의 문장을 내기 직전에 훅을 한 번 돌리기도 한다({@link #끼운다}, B-38 의 끼워넣기).
	 * {@code @DynamicPropertySource} 가 클래스 이름으로 꽂고 Hibernate 가 인스턴스를 만들므로 훅은 정적
	 * 필드다.
	 *
	 * <p><b>{@link #건다} 의 훅은 {@link #스레드_접두어} 로 시작하는 스레드에서만, 스레드마다 한 번만 돈다.</b>
	 * 다른 스레드(예: 판정 행 정리의 스케줄러, B-21)의 문장에 훅이 걸리지 않게 하고, 한 스레드가 두 번 모여
	 * 집결지를 다시 닫지 않게 한다. 훅이 걸려 있지 않으면 문장을 그대로 돌려줄 뿐이다.
	 *
	 * <p><b>{@link #끼운다} 의 훅은 그것을 부른 스레드에서만, 한 번만 돈다.</b> 끼운 글 삭제도
	 * {@code update post} 를 내므로 다른 스레드의 문장에 걸리면 안 된다 — B-37 의 끼워넣기
	 * ({@code CommentServiceTest} 의 수정 중첩 클래스)와 같은 까닭이다.
	 */
	public static class PostUpdateBarrier implements StatementInspector {

		static final String 스레드_접두어 = "b24-동시-지우기-";

		private static volatile Runnable 훅;

		private static final Set<String> 통과한_스레드 = ConcurrentHashMap.newKeySet();

		/** {@link #기록한다} 를 부른 스레드. 훅과 별개로 그 스레드의 문장만 모은다. */
		private static volatile Thread 기록할_스레드;

		private static final List<String> 기록 = new CopyOnWriteArrayList<>();

		/** {@link #끼운다} 를 부른 스레드. 그 스레드가 {@link #끼울_문장_머리} 의 문장을 내기 직전에 한 번 돈다. */
		private static volatile Thread 끼울_스레드;

		private static volatile String 끼울_문장_머리;

		private static volatile Runnable 끼울_훅;

		/**
		 * 부르는 스레드가 {@code 문장_머리} 로 시작하는 문장(소문자·공백 하나로 정규화)을 처음 내기 직전에
		 * {@code 걸_훅} 을 한 번 돌린다 (B-38). 다른 스레드의 문장에는 걸리지 않는다.
		 */
		static void 끼운다(String 문장_머리, Runnable 걸_훅) {
			끼울_훅 = 걸_훅;
			끼울_문장_머리 = 문장_머리;
			끼울_스레드 = Thread.currentThread();
		}

		/** {@link #기록한다} 로 모은 문장 가운데 쓰기(UPDATE·INSERT·DELETE)만. 모은 순서 그대로다. */
		static List<String> 기록된_쓰기() {
			return 기록.stream()
					.filter(sql -> sql.startsWith("update ") || sql.startsWith("insert ") || sql.startsWith("delete "))
					.toList();
		}

		/**
		 * 정규화된 쓰기 문장의 머리 — {@code update <테이블>}, {@code insert into <테이블>},
		 * {@code delete from <테이블>}. {@code CommentServiceTest} 의 같은 이름의 도구와 같다.
		 */
		static String 쓰기의_머리(String 정규화된_쓰기) {
			String[] 낱말 = 정규화된_쓰기.split(" ");
			return "update".equals(낱말[0])
					? 낱말[0] + " " + 낱말[1]
					: 낱말[0] + " " + 낱말[1] + " " + 낱말[2];
		}

		/**
		 * 부르는 스레드가 내는 문장을 모으기 시작한다 — 훅을 걸지 않는다. Hibernate 에는 inspector 를
		 * 하나만 꽂을 수 있어 이 클래스가 두 역할을 한다 (B-25).
		 */
		static void 기록한다() {
			기록.clear();
			기록할_스레드 = Thread.currentThread();
		}

		static List<String> 기록된_문장() {
			return List.copyOf(기록);
		}

		static void 건다(Runnable 걸_훅) {
			통과한_스레드.clear();
			훅 = 걸_훅;
		}

		static void 푼다() {
			훅 = null;
			통과한_스레드.clear();
			기록할_스레드 = null;
			기록.clear();
			끼울_스레드 = null;
			끼울_문장_머리 = null;
			끼울_훅 = null;
		}

		static int 통과한_스레드_수() {
			return 통과한_스레드.size();
		}

		@Override
		public String inspect(String sql) {
			String 정규화된_문장 = sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
			if (Thread.currentThread() == 기록할_스레드) {
				기록.add(정규화된_문장);
			}
			Runnable 끼울 = 끼울_훅;
			if (끼울 != null && Thread.currentThread() == 끼울_스레드 && 정규화된_문장.startsWith(끼울_문장_머리)) {
				끼울_훅 = null;
				끼울.run();
			}
			Runnable 지금_훅 = 훅;
			String 스레드 = Thread.currentThread().getName();
			if (지금_훅 != null && 스레드.startsWith(스레드_접두어)
					&& sql.toLowerCase(Locale.ROOT).trim().startsWith("update post")
					&& 통과한_스레드.add(스레드)) {
				지금_훅.run();
			}
			return sql;
		}

	}

	/**
	 * B-38 ②·⑥ 의 끼워넣기. 이 스레드의 지우기가 {@code 문장_머리} 로 시작하는 문장을 내기 직전에 {@code 삭제} 를 다른
	 * 스레드에서 커밋까지 돌린다 — 판정 읽기는 끝났다. 지우는 스레드에서만 끼운다({@link PostUpdateBarrier#끼운다}).
	 * 돌려준 값은 끼운 삭제가 커밋까지 끝났는지다. 끝나지 않거나 실패하면 훅이 {@link IllegalStateException} 을 던지고
	 * 지우기가 그것으로 끝난다.
	 */
	private static AtomicBoolean 지우기의_문장_직전에_끼운다(String 문장_머리, Runnable 삭제) {
		AtomicBoolean 끝났다 = new AtomicBoolean();
		PostUpdateBarrier.끼운다(문장_머리, () -> {
			다른_스레드에서_커밋까지_돌린다(삭제);
			끝났다.set(true);
		});
		return 끝났다;
	}

	/**
	 * B-38 ③ 의 끼워넣기. 이 스레드의 지우기가 {@code update post} 를 내기 직전에, 다른 스레드의 바깥 트랜잭션에서
	 * {@code 삭제} 를 돌려 쓰게 하고 커밋은 미룬다. {@code PostService.delete} 는 {@code @Transactional} 이라 그 바깥
	 * 트랜잭션에 참여하고, 바깥 트랜잭션이 끝날 때 커밋된다. 훅은 그 쓰기를 기다렸다 돌아가고, 다른 스레드는 훅이
	 * 돌아간 뒤 {@link #커밋_지연_밀리초} 를 쉬고 커밋한다 — 지우기의 {@code update post} 는 그 사이에 나가 글 삭제가
	 * 쥔 그 글 행의 락을 기다린다. B-37 의 같은 도구({@code CommentServiceTest})와 같은 모양이다.
	 */
	private 미룬_커밋 지우기의_update_post_직전에_쓰고_커밋을_미룬다(Runnable 삭제) {
		TransactionTemplate 바깥_트랜잭션 = new TransactionTemplate(this.transactionManager);
		미룬_커밋 끼운_삭제 = new 미룬_커밋();
		PostUpdateBarrier.끼운다("update post", () -> {
			CountDownLatch 썼다 = new CountDownLatch(1);
			CountDownLatch 훅이_돌아간다 = new CountDownLatch(1);
			끼운_삭제.결과 = 끼운_삭제.다른_스레드.submit(() -> 바깥_트랜잭션.executeWithoutResult(status -> {
				삭제.run();
				썼다.countDown();
				기다린다(훅이_돌아간다, "훅이 돌아가지 않았다 — 끼운 삭제의 커밋을 지우기의 쓰기 뒤로 미룰 수 없다");
				쉰다(커밋_지연_밀리초);
				끼운_삭제.커밋을_시작한_시각.set(System.nanoTime());
			}));
			기다린다(썼다, "끼운 삭제가 쓰지 않았다 — 이 측정은 커밋을 기다리는 지우기를 볼 수 없다");
			끼운_삭제.훅이_돌아간_시각.set(System.nanoTime());
			훅이_돌아간다.countDown();
		});
		return 끼운_삭제;
	}

	/**
	 * 서비스의 삭제를 다른 스레드에서 돌리고 커밋까지 기다린다. <b>다른 스레드여야 한다</b> — 부르는 스레드에는 지우기의
	 * 트랜잭션이 묶여 있어 같은 스레드의 호출은 그 트랜잭션에 참여한다. 끝나지 않거나 실패하면
	 * {@link IllegalStateException} 으로 터진다.
	 */
	private static void 다른_스레드에서_커밋까지_돌린다(Runnable 삭제) {
		ExecutorService 다른_스레드 = Executors.newSingleThreadExecutor();
		try {
			다른_스레드.submit(삭제).get(대기_한도_초, TimeUnit.SECONDS);
		}
		catch (InterruptedException | ExecutionException | TimeoutException ex) {
			throw new IllegalStateException("끼운 삭제가 커밋되지 않았다 — 이 측정은 창을 볼 수 없다", ex);
		}
		finally {
			다른_스레드.shutdownNow();
		}
	}

	private static void 기다린다(CountDownLatch 신호, String 실패하면) {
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

	private static void 쉰다(long 밀리초) {
		try {
			Thread.sleep(밀리초);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("끼운 삭제의 커밋을 미루는 동안 끊겼다", ex);
		}
	}

	/**
	 * B-38 ③ 의 끼운 삭제. 시각은 {@link System#nanoTime()} 이고 0 이면 그 자리에 닿지 않았다. 다른 스레드는 훅이 돌 때
	 * 삭제를 넘겨받고, {@link #끝날_때까지_기다린다()} 가 닫는다.
	 */
	private static final class 미룬_커밋 {

		private final ExecutorService 다른_스레드 = Executors.newSingleThreadExecutor();

		private final AtomicLong 훅이_돌아간_시각 = new AtomicLong();

		private final AtomicLong 커밋을_시작한_시각 = new AtomicLong();

		private volatile Future<?> 결과;

		long 훅이_돌아간_시각() {
			return this.훅이_돌아간_시각.get();
		}

		long 커밋을_시작한_시각() {
			return this.커밋을_시작한_시각.get();
		}

		/** 끼운 삭제가 끝나기를 기다린다. 커밋까지 끝났으면 {@code null}, 아니면 그 까닭이다. */
		Throwable 끝날_때까지_기다린다() {
			try {
				if (this.결과 == null) {
					return new IllegalStateException("훅이 돌지 않았다 — 지우기가 update post 를 내지 않았다");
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

	/** sp-docs/api-contract.md §6 의 Claim 으로 만든 글 작성자 — 끼우는 글 삭제의 주체다. */
	private static LoginMember 작성자(long accountId) {
		return new LoginMember(accountId, "USER");
	}

	/** 그 글의 첨부 가운데 id 가 가장 작은 것 — 지울 대상이다. */
	private long 첫_첨부(Post post) {
		return this.jdbcTemplate.queryForObject(
				"SELECT MIN(id) FROM attachment WHERE post_id = ?", Long.class, post.getId());
	}

	private boolean 첨부가_지워졌다(long attachmentId) {
		return Boolean.TRUE.equals(this.jdbcTemplate.queryForObject(
				"SELECT deleted FROM attachment WHERE id = ?", Boolean.class, attachmentId));
	}

	private boolean 글이_지워졌다(Post post) {
		return Boolean.TRUE.equals(this.jdbcTemplate.queryForObject(
				"SELECT deleted FROM post WHERE id = ?", Boolean.class, post.getId()));
	}

	/**
	 * {@code 동시_요청} 개의 스레드가 출발선에서 함께 출발해 같은 글에 올린다. 결과는 성공이면
	 * {@link AttachmentResponse}, 실패면 그 예외다. 한도 안에 끝나지 않은 요청은 {@link TimeoutException}
	 * 으로 담긴다.
	 */
	private List<Object> 동시에_올린다(Post post, long accountId) throws InterruptedException {
		ExecutorService 풀 = Executors.newFixedThreadPool(동시_요청);
		CountDownLatch 출발선 = new CountDownLatch(1);
		try {
			List<Future<AttachmentResponse>> futures = new ArrayList<>();
			for (int i = 0; i < 동시_요청; i++) {
				futures.add(풀.submit(() -> {
					if (!출발선.await(대기_한도_초, TimeUnit.SECONDS)) {
						throw new IllegalStateException("출발 신호가 오지 않았다");
					}
					return this.attachmentService.upload(post.getId(), accountId, 파일());
				}));
			}
			출발선.countDown();

			List<Object> 결과 = new ArrayList<>();
			for (Future<AttachmentResponse> future : futures) {
				try {
					결과.add(future.get(대기_한도_초 * 3L, TimeUnit.SECONDS));
				}
				catch (ExecutionException ex) {
					결과.add(ex.getCause());
				}
				catch (TimeoutException ex) {
					결과.add(ex);
				}
			}
			return 결과;
		}
		finally {
			풀.shutdownNow();
		}
	}

	private static MockMultipartFile 파일() {
		return new MockMultipartFile("file", "a.png", "image/png", PNG);
	}

	private Post 게시글을_만든다(long writerId) {
		return this.postRepository.saveAndFlush(Post.builder()
				.writerId(writerId)
				.writerNickname("글작성자")
				.title("첨부 대상")
				.content("본문")
				.build());
	}

	/**
	 * 활성 첨부 {@code count} 개를 파일과 행으로 두고 집계를 그 수로 맞춘다 — 근거 행·집계·파일이 같은
	 * 상태다. 서비스를 거치지 않는다 — 서비스에 넣은 변이가 픽스처까지 바꾸지 않게 한다.
	 */
	private void 파일과_첨부를_둔다(Post post, int count) throws IOException {
		for (int i = 0; i < count; i++) {
			String storageKey = UUID.randomUUID().toString();
			Files.write(storageRoot.resolve(storageKey), PNG);
			this.jdbcTemplate.update("INSERT INTO attachment (post_id, storage_key, original_filename, "
							+ "content_type, size, deleted, created_at, updated_at) "
							+ "VALUES (?, ?, ?, 'image/png', ?, FALSE, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
					post.getId(), storageKey, "fixture-" + i + ".png", PNG.length);
		}
		int updated = this.jdbcTemplate.update(
				"UPDATE post SET attachment_count = ? WHERE id = ?", count, post.getId());
		if (updated != 1) {
			throw new IllegalStateException("attachment_count 픽스처가 1 행이 아니다: " + updated);
		}
	}

	private int 커밋된_집계(Post post) {
		Integer count = this.jdbcTemplate.queryForObject(
				"SELECT attachment_count FROM post WHERE id = ?", Integer.class, post.getId());
		return count == null ? 0 : count;
	}

	private int 활성_첨부_수(Post post) {
		Integer count = this.jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM attachment WHERE post_id = ? AND deleted = FALSE",
				Integer.class, post.getId());
		return count == null ? 0 : count;
	}

	private static List<Path> 저장된_파일() throws IOException {
		try (Stream<Path> entries = Files.list(storageRoot)) {
			return entries.toList();
		}
	}

	/**
	 * 작업을 돌리는 동안 {@link AttachmentService} 가 남긴 로그 수준을 모은다 — {@code LikeServiceTest} 의
	 * 같은 이름의 도구와 같다.
	 */
	private static List<Level> 서비스_로그_수준(Runnable 작업) {
		Logger logger = (Logger) LoggerFactory.getLogger(AttachmentService.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		Level original = logger.getLevel();
		// 수집 결과가 주변 설정에 좌우되지 않게 수준을 이 안에서 정한다
		logger.setLevel(Level.TRACE);
		logger.addAppender(appender);
		try {
			작업.run();
			return appender.list.stream().map(ILoggingEvent::getLevel).toList();
		}
		finally {
			logger.detachAppender(appender);
			logger.setLevel(original);
			appender.stop();
		}
	}

}
