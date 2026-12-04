package com.example.board.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.read.ListAppender;
import com.example.board.attachment.entity.Attachment;
import com.example.board.attachment.repository.AttachmentRepository;
import com.example.board.like.dto.LikeResponse;
import com.example.board.like.entity.PostLike;
import com.example.board.like.repository.PostLikeRepository;
import com.example.board.like.service.LikeService;
import com.example.board.post.entity.Post;
import com.example.board.post.repository.PostRepository;
import com.example.board.post.repository.PostViewRepository;
import com.example.board.post.support.PostViewCleanup;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * {@code src/main/resources/logback-spring.xml} 이 정상 경합의 UNIQUE 충돌에 Hibernate 가 남기는
 * ERROR 줄만 버리는지 <b>실제 Hibernate 출력</b>으로 본다 (sp-docs/plan/phase2-board.md B-26,
 * sp-docs/conventions.md §8.1, sp-docs/tech-stack.md §4.5).
 *
 * <p><b>필터를 손으로 붙이지 않는다.</b> 받는 쪽은 {@code SqlExceptionHelper} 로거에 단
 * {@link ListAppender} 하나이고, 필터는 Boot 가 읽은 설정 파일이 컨텍스트에 건 것이다 — TurboFilter 는
 * appender 로 가기 전에 로거 컨텍스트에서 판정하므로 버린 줄은 이 appender 에도 오지 않는다. 그래서
 * 설정 파일을 지우거나 필터 줄을 뺀 변이에서 두 충돌의 「ERROR 0」 이 빨개진다.
 *
 * <p><b>WARN 과 다른 ERROR 를 함께 단언한다.</b> 로거를 끄거나 수준을 올린 변이에서는 「ERROR 0」 이
 * 녹색이다 — 실패할 수 없는 단언이 되지 않게(sp-docs/process/review-policy.md §4.1) 같은 충돌의 WARN
 * 한 줄과, 다른 제약 위반의 ERROR 한 줄이 남는 것을 본다.
 *
 * <p>로거 이름은 리터럴로 적는다 — 필터의 상수를 가져다 쓰면 그 상수를 바꾼 변이에서 받는 쪽이 함께
 * 움직인다.
 *
 * <p>픽스처의 {@code writerId}·{@code accountId} 는 2601~2619 를 쓴다. 같은 JVM 의 모든 테스트가
 * 하나의 H2 DB 를 보므로 (sp-docs/tech-stack.md §5.3) 2026-11-20 에 테스트 소스 전체에서 그 값을 쓰는
 * 곳이 없는 것을 확인하고 골랐다. {@code @AfterEach} 가 그 대역의 글과 그 글의 행만 지운다.
 *
 * <p>운영 프로파일의 INFO 문턱은 설정 파일의 내용, Boot 가 클래스패스에서 그 파일을 고르는지, 이 테스트 프로파일의 로거
 * 컨텍스트에 문턱이 남지 않았는지로 본다 (sp-docs/plan/phase2-board.md B-28·B-30, B-27 — AU-26 의 (g)). 문턱이 실제로
 * 줄을 막는지는 이 JVM 의 컨텍스트로 재지 않는다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LogbackSpringConfigTest {

	private static final String SQL_EXCEPTION_HELPER = "org.hibernate.engine.jdbc.spi.SqlExceptionHelper";

	/** H2 의 UNIQUE·FK 위반이 남기는 WARN 줄 (D-25 리뷰의 H2 2.3.232 프로브). */
	private static final String H2_UNIQUE_WARN = "SQL Error: 23505, SQLState: 23505";

	/** 운영 블록에 거는 INFO 문턱의 클래스 (sp-docs/conventions.md §8.2). */
	private static final String THRESHOLD_FILTER = "com.example.board.global.config.InfoThresholdLogFilter";

	/** 프로파일을 가리지 않는 UNIQUE 충돌의 필터 클래스 (sp-docs/conventions.md §8.1). */
	private static final String UNIQUE_CONFLICT_FILTER = "com.example.board.global.config.ExpectedUniqueConflictLogFilter";

	/** 설정 파일이 포함하는 Boot 의 리소스 (sp-docs/tech-stack.md §4.8). */
	private static final List<String> INCLUDED_RESOURCES = List.of(
			"org/springframework/boot/logging/logback/defaults.xml",
			"org/springframework/boot/logging/logback/console-appender.xml");

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private LikeService likeService;

	@Autowired
	private PostRepository postRepository;

	@Autowired
	private AttachmentRepository attachmentRepository;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	/** 판정의 존재 확인에 끼워넣기를 거는 자리다 — B-21 의 {@code PostControllerTest} 와 같다. */
	@MockitoSpyBean
	private PostViewRepository postViewRepository;

	/** 좋아요의 확인을 「없음」 으로 바꿔 INSERT 를 실제 UNIQUE 에 걸리게 한다 — B-20 의 끼워넣기다. */
	@MockitoSpyBean
	private PostLikeRepository postLikeRepository;

	/**
	 * 판정 행의 정리 작업을 대역으로 바꾼다. 정리는 스케줄러 스레드에서 판정 리포지터리 스파이를
	 * 부르므로 스텁을 거는 동안 그 호출이 끼면 스텁이 그 호출에 걸린다 ({@code PostControllerTest} 의
	 * 같은 필드 주석, 2026-11-17 B-21 실측).
	 */
	@MockitoBean
	private PostViewCleanup postViewCleanup;

	private final ListAppender<ILoggingEvent> 받은_줄 = new ListAppender<>();

	private Logger sqlExceptionHelper;

	@BeforeEach
	void 로거에_받는_쪽을_단다() {
		this.sqlExceptionHelper = (Logger) LoggerFactory.getLogger(SQL_EXCEPTION_HELPER);
		this.받은_줄.start();
		this.sqlExceptionHelper.addAppender(this.받은_줄);
	}

	@AfterEach
	void 정리() {
		this.sqlExceptionHelper.detachAppender(this.받은_줄);
		this.받은_줄.stop();
		this.jdbcTemplate.update("DELETE FROM post_view WHERE post_id IN "
				+ "(SELECT id FROM post WHERE writer_id BETWEEN 2601 AND 2619)");
		this.jdbcTemplate.update("DELETE FROM post_like WHERE post_id IN "
				+ "(SELECT id FROM post WHERE writer_id BETWEEN 2601 AND 2619)");
		this.jdbcTemplate.update("DELETE FROM attachment WHERE post_id IN "
				+ "(SELECT id FROM post WHERE writer_id BETWEEN 2601 AND 2619)");
		this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 2601 AND 2619");
	}

	/**
	 * 검증 표 <b>「판정 행의 UNIQUE 충돌(B-21 의 끼워넣기)」</b>. 존재 확인의 대역이 같은 키의 판정
	 * 행과 +1 을 다른 스레드에서 커밋한 뒤 「없음」 을 돌려준다 — 그러면 이 요청의 INSERT 가
	 * {@code uk_post_view_post_viewer} 에 실제로 걸린다. 응답·집계는 B-21 의 기대 그대로다.
	 */
	@Test
	@DisplayName("판정 행의 UNIQUE 충돌은 그 로거의 ERROR 를 남기지 않고 WARN 한 줄은 남긴다")
	void 판정_행의_UNIQUE_충돌은_ERROR_를_남기지_않는다() throws Exception {
		Post post = 게시글을_만든다(2601L);
		AtomicInteger 끼운_행 = new AtomicInteger(-1);
		willAnswer(invocation -> {
			끼운_행.set(다른_스레드에서_같은_키로_센다(invocation.getArgument(0), invocation.getArgument(1)));
			return false;
		}).given(this.postViewRepository).existsByPostIdAndViewerKey(anyLong(), anyString());

		this.mockMvc.perform(get("/api/v1/posts/{id}", post.getId()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.viewCount").value(1));

		assertThat(끼운_행.get()).as("끼운 판정 행이 먼저 커밋돼야 이 요청의 INSERT 가 충돌한다").isEqualTo(1);
		assertThat(커밋된_조회수(post)).as("충돌한 요청은 세지 않는다").isEqualTo(1L);
		assertThat(수준별(Level.ERROR)).as("정상 경합의 충돌은 ERROR 가 아니다 (§8.1)").isEmpty();
		assertThat(수준별(Level.WARN)).as("충돌의 흔적인 WARN 한 줄은 남는다 (§8.1)")
				.containsExactly(H2_UNIQUE_WARN);
	}

	/**
	 * 검증 표 <b>「좋아요의 UNIQUE 충돌(B-20 의 끼워넣기)」</b>. 행을 실제로 두고 락 뒤의 확인만
	 * 「없음」 으로 바꾼다 — INSERT 가 {@code uk_post_like_post_account} 에 실제로 걸린다. 응답·집계는
	 * B-20 의 기대 그대로다.
	 */
	@Test
	@DisplayName("좋아요의 UNIQUE 충돌은 그 로거의 ERROR 를 남기지 않고 WARN 한 줄은 남긴다")
	void 좋아요의_UNIQUE_충돌은_ERROR_를_남기지_않는다() {
		Post post = 게시글을_만든다(2602L);
		this.jdbcTemplate.update("INSERT INTO post_like (post_id, account_id, created_at) VALUES (?, ?, ?)",
				post.getId(), 2603L, LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
		this.jdbcTemplate.update("UPDATE post SET like_count = 1 WHERE id = ?", post.getId());
		willReturn(false).given(this.postLikeRepository).existsByPostIdAndAccountId(post.getId(), 2603L);

		LikeResponse response = this.likeService.like(post.getId(), 2603L);

		assertThat(response).isEqualTo(new LikeResponse(true, 1));
		assertThat(this.jdbcTemplate.queryForObject("SELECT like_count FROM post WHERE id = ?",
				Integer.class, post.getId())).as("그 요청의 증가가 남지 않는다").isEqualTo(1);
		assertThat(수준별(Level.ERROR)).as("정상 경합의 충돌은 ERROR 가 아니다 (§8.1)").isEmpty();
		assertThat(수준별(Level.WARN)).as("충돌의 흔적인 WARN 한 줄은 남는다 (§8.1)")
				.containsExactly(H2_UNIQUE_WARN);
	}

	/**
	 * 검증 표 <b>「{@code uk_attachment_storage_key} 의 중복 INSERT → 그 로거의 ERROR 1」</b>. 잡지
	 * 않는 제약의 위반은 그대로 ERROR 다 — 필터를 「중복 키 위반 문면 전부」 로 넓힌 변이를 이 줄이
	 * 잡는다. 저장 키는 지어낸 값이다.
	 */
	@Test
	@DisplayName("다른 UNIQUE 제약(uk_attachment_storage_key)의 위반은 그 로거의 ERROR 로 남는다")
	void 다른_UNIQUE_제약의_위반은_ERROR_로_남는다() {
		Post post = 게시글을_만든다(2604L);
		String 같은_키 = "00000000-0000-4000-8000-000000002604";
		this.attachmentRepository.saveAndFlush(첨부(post, 같은_키));

		assertThatThrownBy(() -> this.attachmentRepository.saveAndFlush(첨부(post, 같은_키)))
				.isInstanceOf(DataIntegrityViolationException.class);

		assertThat(수준별(Level.ERROR)).as("잡지 않는 제약의 위반은 ERROR 로 남는다 (§8.1)")
				.singleElement(STRING)
				.containsIgnoringCase("uk_attachment_storage_key");
		assertThat(수준별(Level.WARN)).containsExactly(H2_UNIQUE_WARN);
	}

	/**
	 * 검증 표 <b>「{@code fk_post_like_post_id} 의 위반 → 그 로거의 ERROR 1」</b>. Hibernate 를 거쳐
	 * 낸다 — 없는 글을 참조해 {@code saveAndFlush}. {@code JdbcTemplate} 은
	 * {@code SqlExceptionHelper} 를 지나지 않는다. 필터를 「그 로거의 ERROR 전부」 로 넓힌 변이를 이
	 * 줄이 잡는다.
	 */
	@Test
	@DisplayName("FK 위반(fk_post_like_post_id)은 그 로거의 ERROR 로 남는다")
	void FK_위반은_ERROR_로_남는다() {
		long 없는_글 = 9_000_002_605L;

		assertThatThrownBy(() -> this.postLikeRepository.saveAndFlush(PostLike.builder()
				.post(this.postRepository.getReferenceById(없는_글))
				.accountId(2605L)
				.build()))
				.isInstanceOf(DataIntegrityViolationException.class);

		assertThat(수준별(Level.ERROR)).as("다른 SQL 오류는 ERROR 로 남는다 (§8.1)")
				.singleElement(STRING)
				.containsIgnoringCase("fk_post_like_post_id");
		assertThat(수준별(Level.WARN)).as("WARN 줄도 그대로다").hasSize(1);
	}

	/**
	 * 검증 표 <b>「루트 logger 의 appender → 콘솔만」</b>. Boot 의 기본 출력을 바꾸지 않는다 —
	 * {@code base.xml} 을 포함하면 파일 appender 가 함께 달린다 (sp-docs/tech-stack.md §4.5).
	 */
	@Test
	@DisplayName("루트 logger 에는 콘솔 appender 하나만 있고 수준은 INFO 다")
	void 루트에는_콘솔만_있다() {
		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		Logger root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
		List<Appender<ILoggingEvent>> appenders = new ArrayList<>();
		for (Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders(); it.hasNext();) {
			appenders.add(it.next());
		}

		assertThat(appenders).singleElement().isInstanceOf(ConsoleAppender.class);
		assertThat(root.getLevel()).isEqualTo(Level.INFO);
	}

	/**
	 * 검증 표 <b>「{@code logback-spring.xml} 의 내용」</b> (sp-docs/plan/phase2-board.md B-28·B-30 — B-27 이 지킨 AU-26 의 (e) 를
	 * 대신한다). 파일이 sp-docs/tech-stack.md §4.8 의 요건대로인지 본다 — {@code configuration} 의 {@code scan}, 포함하는 리소스, 운영
	 * 블록({@code <springProfile name="prod">})의 자리와 내용, TurboFilter, UNIQUE 충돌의 필터(sp-docs/conventions.md §8.1)의 자리다.
	 *
	 * <p>프로파일마다 컨텍스트를 띄워 보지 않고 파일을 XML 로 읽는다 — 테스트는 한 JVM 의 로거 컨텍스트를 나눠 쓰고 Boot 는 로깅을 한
	 * 번 초기화하면 다시 하지 않아, 운영 블록이 읽히는지는 실행 순서에 달린다. 클래스 이름은 리터럴로 적고, 그 이름으로 읽은 클래스가
	 * logback 의 TurboFilter 인지도 본다 — 아니면 logback 이 그 줄을 걸지 못한다. 문턱의 판정은 {@code InfoThresholdLogFilterTest} 가
	 * 본다.
	 *
	 * <p><b>요소는 logback 이 읽는 대로 센다</b> (sp-docs/conventions.md §8.2 의 「테스트의 요건」). 이름공간 접두사를 떼고, 대소문자는
	 * 이름마다 다르다 — {@code include}·{@code springProfile} 은 logback·Boot 가 이름으로 처리 규칙을 둔 요소라 가리지 않고(logback-core 의
	 * {@code ElementSelector}), {@code turboFilter} 는 그런 규칙이 없어 로거 컨텍스트의 속성 이름으로 맞추므로 첫 글자 말고는 글자
	 * 그대로다(같은 jar 의 {@code AggregationAssessor}·{@code BeanUtil} — 2026-12-03 1.5.34 javap). 다르게 세면 문턱이 걸리지 않거나
	 * 비켜 가는 파일이 녹색으로 지나간다.
	 *
	 * <p><b>{@code scan} 은 값을 따지지 않고 없어야 한다.</b> 켜면 logback 이 바뀐 파일을 다시 읽을 때 Boot 가 아니라 자기 설정기로 읽어
	 * {@code springProfile} 을 건너뛴다 — 문턱이 빠진다 (sp-docs/tech-stack.md §4.8).
	 */
	@Test
	@DisplayName("logback-spring.xml 은 scan 없이 Boot 의 두 리소스만 포함하고, TurboFilter 는 운영 블록의 INFO 문턱과 블록 밖의 UNIQUE 충돌 필터 둘뿐이다")
	void 설정_파일은_scan_없이_두_리소스만_포함하고_두_필터만_건다() throws Exception {
		ClassPathResource file = new ClassPathResource("logback-spring.xml");
		assertThat(file.exists()).as("Boot 가 읽는 자리에 설정 파일이 있다").isTrue();
		Element configuration;
		try (InputStream in = file.getInputStream()) {
			configuration = DocumentBuilderFactory.newNSInstance().newDocumentBuilder().parse(in).getDocumentElement();
		}
		List<Element> includes = 요소(configuration, "include"::equalsIgnoreCase);
		List<Element> springProfiles = 요소(configuration, "springProfile"::equalsIgnoreCase);
		List<Element> turboFilters = 요소(configuration, name -> "turboFilter".equals(StringUtils.uncapitalize(name)));

		assertThat(configuration.hasAttribute("scan")).as("configuration 에 scan 이 없다").isFalse();

		assertThat(includes)
				.as("포함하는 리소스는 Boot 의 defaults.xml·console-appender.xml 둘뿐이고 resource 로 적는다")
				.extracting(include -> include.getAttribute("resource"))
				.containsExactlyInAnyOrderElementsOf(INCLUDED_RESOURCES);

		assertThat(springProfiles).as("springProfile 요소는 운영 블록 하나다").hasSize(1);
		Element 운영_블록 = springProfiles.get(0);
		assertThat(운영_블록.getAttribute("name")).as("그 블록은 운영 프로파일의 것이다").isEqualTo("prod");
		assertThat(운영_블록.getParentNode())
				.as("운영 블록은 설정의 바로 아래에 있다 — 다른 요소 안이면 문턱이 걸리지 않을 수 있다")
				.isSameAs(configuration);
		assertThat(자식_요소(운영_블록)).as("운영 블록의 자식 요소는 turboFilter 하나다").singleElement().isIn(turboFilters);

		assertThat(turboFilters)
				.as("TurboFilter 는 운영 블록의 INFO 문턱과, 블록 밖 — 설정의 바로 아래 — 의 UNIQUE 충돌 필터 둘뿐이다 (§8.1·§8.2)")
				.extracting(filter -> filter.getAttribute("class"), Element::getParentNode)
				.containsExactlyInAnyOrder(
						tuple(THRESHOLD_FILTER, 운영_블록),
						tuple(UNIQUE_CONFLICT_FILTER, configuration));
		ClassLoader loader = getClass().getClassLoader();
		assertThat(ClassUtils.isPresent(THRESHOLD_FILTER, loader)).as("INFO 문턱으로 적은 이름의 클래스가 있다").isTrue();
		assertThat(TurboFilter.class).as("그 이름으로 읽은 클래스는 logback 의 TurboFilter 다")
				.isAssignableFrom(ClassUtils.resolveClassName(THRESHOLD_FILTER, loader));
	}

	/**
	 * 검증 표 <b>「클래스패스의 로그 설정 파일」</b> (sp-docs/plan/phase2-board.md B-30, sp-docs/tech-stack.md §4.8). 위 단언은
	 * 클래스패스의 {@code logback-spring.xml} 하나를 읽고 포함하는 리소스는 이름만 본다 — 그것이 Boot 와 logback 이 읽는 파일인지는
	 * 클래스패스에 무엇이 더 있는지에 달렸다. Boot 는 정해진 이름을 차례로 찾아 처음 있는 파일 하나만 읽고, 같은 경로가 둘이면 클래스패스의
	 * 앞엣것이 읽힌다. main·test 의 리소스와 의존성을 함께 본다.
	 *
	 * <p>먼저 고르는 이름은 Boot 가 찾는 차례대로 적었다(spring-boot 3.5.16 의 {@code LogbackLoggingSystem}·{@code AbstractLoggingSystem}
	 * — 2026-12-04 javap). {@code .groovy} 도 Boot 는 XML 로 읽는다.
	 */
	@Test
	@DisplayName("클래스패스에서 Boot 가 고르는 로그 설정 파일은 logback-spring.xml 하나이고, 포함하는 Boot 의 두 리소스도 저마다 하나다")
	void 클래스패스에서_Boot_가_고르는_설정_파일은_하나다() {
		ClassLoader loader = getClass().getClassLoader();
		List<String> 먼저_고르는_이름 = List.of(
				"logback-test.groovy", "logback-test.xml", "logback.groovy", "logback.xml",
				"logback-test-spring.groovy", "logback-test-spring.xml", "logback-spring.groovy");

		assertThat(먼저_고르는_이름.stream().flatMap(loader::resources))
				.as("Boot 가 logback-spring.xml 보다 먼저 고르는 파일이 없다")
				.isEmpty();
		assertThat(loader.resources("logback-spring.xml")).as("logback-spring.xml 은 하나다").hasSize(1);
		for (String resource : INCLUDED_RESOURCES) {
			assertThat(loader.resources(resource)).as("포함하는 Boot 의 %s 은 하나다", resource).hasSize(1);
		}
	}

	/**
	 * 검증 표 <b>「테스트 프로파일의 「남지 않음」 단언」</b> (sp-docs/plan/phase2-board.md B-27 — AU-26 의 (g),
	 * sp-docs/conventions.md §8.2 의 「테스트의 요건」). 테스트는 한 JVM 의 로거 컨텍스트를 나눠 쓰고 Boot 는 로깅을
	 * 한 번 초기화하면 다시 하지 않는다 — 운영 프로파일의 컨텍스트가 먼저 로깅을 초기화하면 운영 블록의 문턱이 공유
	 * 컨텍스트에 남아, {@code AttachmentControllerTest}·{@code AttachmentServiceTest}·{@code GlobalExceptionHandlerTest}·
	 * {@code LikeServiceTest} 처럼 로거의 수준을 TRACE 로 낮춰 줄을 잡는 테스트의 받는 쪽에 DEBUG·TRACE 줄이 오지
	 * 않는다. 문턱이 남으면 그 테스트들은 잡으려는 줄이 비어도 녹색이다(B-27 의 완료 기준). 그래서 공유 컨텍스트에
	 * 문턱이 없고, TRACE 로 둔 로거의 지어낸 DEBUG·TRACE 줄이 실제로 잡히는 것을 본다.
	 *
	 * <p>문턱이 남지 않게 하는 것은 운영 프로파일로 띄우는 테스트({@code ProdProfileTest}·
	 * {@code LoggingStartupGuardRegistrationTest})가 끝날 때 하는 일이다 — 이 단언은 그것을 하지 않는다. 받는 쪽만 단
	 * 지어낸 로거를 쓰고 부모로 넘기지 않아, 그 줄이 콘솔에 나가지 않는다.
	 */
	@Test
	@DisplayName("테스트 프로파일의 로거 컨텍스트에는 INFO 문턱이 없고, TRACE 로 둔 로거의 DEBUG·TRACE 줄이 잡힌다")
	void 테스트_프로파일에는_INFO_문턱이_남지_않는다() {
		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		assertThat(context.getTurboFilterList())
				.as("공유 로거 컨텍스트에 운영 블록의 문턱이 없다")
				.noneMatch(InfoThresholdLogFilter.class::isInstance);

		Logger probe = context.getLogger(LogbackSpringConfigTest.class.getName() + ".threshold-probe");
		ListAppender<ILoggingEvent> 잡은_줄 = new ListAppender<>();
		잡은_줄.start();
		Level original = probe.getLevel();
		boolean additive = probe.isAdditive();
		probe.setLevel(Level.TRACE);
		probe.setAdditive(false);
		probe.addAppender(잡은_줄);
		try {
			probe.debug("b27-made-up-debug");
			probe.trace("b27-made-up-trace");
		} finally {
			probe.detachAppender(잡은_줄);
			probe.setAdditive(additive);
			probe.setLevel(original);
			잡은_줄.stop();
		}

		assertThat(잡은_줄.list)
				.as("TRACE 로 둔 로거의 DEBUG·TRACE 줄이 잡힌다")
				.extracting(ILoggingEvent::getLevel, ILoggingEvent::getFormattedMessage)
				.containsExactly(tuple(Level.DEBUG, "b27-made-up-debug"), tuple(Level.TRACE, "b27-made-up-trace"));
	}

	// --- 도우미 ---

	private List<String> 수준별(Level level) {
		return this.받은_줄.list.stream()
				.filter(event -> event.getLevel() == level)
				.map(ILoggingEvent::getFormattedMessage)
				.toList();
	}

	private Post 게시글을_만든다(long writerId) {
		return this.postRepository.saveAndFlush(Post.builder()
				.writerId(writerId)
				.writerNickname("로그작성자")
				.title("로그 대상")
				.content("본문")
				.build());
	}

	private static Attachment 첨부(Post post, String storageKey) {
		return Attachment.builder()
				.post(post)
				.storageKey(storageKey)
				.originalFilename("a.png")
				.contentType("image/png")
				.size(1L)
				.build();
	}

	private long 커밋된_조회수(Post post) {
		Long count = this.jdbcTemplate.queryForObject(
				"SELECT view_count FROM post WHERE id = ?", Long.class, post.getId());
		return count == null ? 0L : count;
	}

	/**
	 * {@code root} 아래의 요소 가운데 이름이 {@code name} 에 맞는 것. 이름은 logback 처럼 이름공간 접두사를 뗀 것으로 본다. 대소문자를
	 * 가리는지는 이름마다 달라 부르는 쪽이 정한다.
	 */
	private static List<Element> 요소(Element root, Predicate<String> name) {
		NodeList nodes = root.getElementsByTagName("*");
		List<Element> found = new ArrayList<>();
		for (int i = 0; i < nodes.getLength(); i++) {
			Element element = (Element) nodes.item(i);
			if (name.test(element.getLocalName())) {
				found.add(element);
			}
		}
		return found;
	}

	/** {@code parent} 의 바로 아래 요소. 주석과 공백은 요소가 아니다. */
	private static List<Element> 자식_요소(Element parent) {
		NodeList nodes = parent.getChildNodes();
		List<Element> found = new ArrayList<>();
		for (int i = 0; i < nodes.getLength(); i++) {
			if (nodes.item(i) instanceof Element element) {
				found.add(element);
			}
		}
		return found;
	}

	/**
	 * 같은 키의 판정 행과 +1 을 <b>다른 스레드에서</b> 커밋한다 — 부르는 스레드에는 판정 트랜잭션이
	 * 묶여 있어 같은 스레드의 {@code JdbcTemplate} 은 그 트랜잭션에 참여한다.
	 */
	private int 다른_스레드에서_같은_키로_센다(Long postId, String viewerKey) {
		ExecutorService 다른_스레드 = Executors.newSingleThreadExecutor();
		try {
			return 다른_스레드.submit(() -> {
				int inserted = this.jdbcTemplate.update(
						"INSERT INTO post_view (post_id, viewer_key, viewed_at) VALUES (?, ?, ?)",
						postId, viewerKey, LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
				this.jdbcTemplate.update("UPDATE post SET view_count = view_count + 1 WHERE id = ?", postId);
				return inserted;
			}).get(10, TimeUnit.SECONDS);
		}
		catch (Exception ex) {
			throw new IllegalStateException("끼운 쓰기가 커밋되지 않았다 — 이 측정은 충돌을 볼 수 없다", ex);
		}
		finally {
			다른_스레드.shutdownNow();
		}
	}

}
