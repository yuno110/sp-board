package com.example.board.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.board.global.error.BusinessException;
import com.example.board.global.security.LoginMember;
import com.example.board.global.security.RoleClaimConverter;
import com.example.board.global.security.SecurityErrorResponder;
import com.example.board.support.TestTokenFactory;
import com.example.securityprobe.CurrentMemberProbeController;
import jakarta.servlet.Filter;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * sp-docs/plan/phase1.md §6 B-04 의 "검증" 표를 테스트로 옮긴 것이다. CORS 처리가 거부한 요청의
 * 응답은 sp-docs/plan/phase2-board.md 의 B-33 이, 401 의 {@code WWW-Authenticate} 와 CORS 의 노출 헤더는
 * 같은 계획의 B-41 이, {@code iss} 가 계약값이 아닌 토큰의 응답은 같은 계획의 B-42 가 더했다.
 *
 * <p>업무 경로의 정본은 sp-docs/api-contract.md §4, 인프라 경로는 sp-docs/security.md §5.1.1,
 * 인증 실패 코드의 경계는 sp-docs/api-contract.md §8.5 다.
 *
 * <p>인가를 통과하는 경로의 기대값을 "200"이 아니라 <b>"401 이 아님"</b>으로 둔다 — 이 테스트가 보는
 * 것은 그 요청이 401 로 막히지 않는지다. 인가를 지난 뒤의 상태는 핸들러가 정하고, 이 테스트가 보는 것이
 * 아니다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JwtAuthenticationTest {

	/** application-test.yml 이 주는 테스트 전용 오리진. */
	private static final String ALLOWED_ORIGIN = "http://localhost:3000";

	/**
	 * 픽스처 {@code accountId}. 다른 테스트가 쓰는 범위(201~210, 301~317)와 겹치지 않게
	 * 401 이상에서 고른다.
	 */
	private static final long ACCOUNT_ID = 401L;

	/**
	 * sp-docs/api-contract.md §8.5 의 「{@code WWW-Authenticate}」 표 — {@code A001} 의 챌린지. 리터럴로 둔다 —
	 * {@code ErrorCode} 에서 읽으면 그 표가 틀려도 녹색이다.
	 */
	private static final String A001_챌린지 = "Bearer realm=\"sp\"";

	/** 같은 표 — {@code A002}·{@code A003} 의 챌린지. */
	private static final String INVALID_TOKEN_챌린지 = "Bearer realm=\"sp\", error=\"invalid_token\"";

	@DynamicPropertySource
	static void jwtPublicKey(DynamicPropertyRegistry registry) {
		TestTokenFactory.registerPublicKeyLocation(registry);
	}

	@TestConfiguration
	static class ProbeConfiguration {

		@Bean
		CurrentMemberProbeController currentMemberProbeController() {
			return new CurrentMemberProbeController();
		}

	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private CorsConfigurationSource corsConfigurationSource;

	@Autowired
	private SecurityErrorResponder securityErrorResponder;

	@Autowired
	private FilterChainProxy filterChainProxy;

	// --- 업무 경로 (sp-docs/api-contract.md §4) ---

	@Test
	@DisplayName("유효 토큰으로 POST /api/v1/posts 는 401 이 아니다")
	void 유효_토큰으로_글_작성은_401_이_아니다() throws Exception {
		this.mockMvc.perform(post("/api/v1/posts").header(HttpHeaders.AUTHORIZATION, bearer()))
				.andExpect(notUnauthorized());
	}

	@Test
	@DisplayName("토큰 없이 POST /api/v1/posts 는 401 A001 이다")
	void 토큰_없이_글_작성은_A001() throws Exception {
		this.mockMvc.perform(post("/api/v1/posts"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.success").value(false))
				.andExpect(jsonPath("$.error.code").value("A001"))
				.andExpect(jsonPath("$.error.message").value("인증이 필요합니다."));
	}

	/** §4 의 인증 필요 경로 전부. 하나라도 선언이 빠지면 {@code anyRequest} 가 받아 401 이 된다. */
	@ParameterizedTest(name = "{0} {1}")
	@CsvSource({
			"POST,/api/v1/posts",
			// 내가 쓴 글 목록 (P-08, sp-docs/api-contract.md §4).
			//
			// 이 줄은 순서를 고정하지 않는다. B-09 가 핸들러를 만들기 전에는 규칙을
			// /posts/{id} 보다 뒤에 두면 permitAll 이 먼저 잡아 이 줄이 빨개졌다 — 그때의
			// 응답은 400 C002 다(B-09 2라운드 리뷰 측정값, sp-docs/api-contract.md §4).
			// 매핑이 없어 404 가 되는 것이 아니라 GET /posts/{id} 의 @PathVariable Long id
			// 가 "me" 를 잡아 MethodArgumentTypeMismatchException 이 된다. 지금은 핸들러의
			// @CurrentMember 가 익명 principal 을 보고 던져 응답이 똑같이 401 A001 이다 —
			// 뒤집은 변이에서 이 클래스 45개가 전부 통과했다(실측). 선언 순서를 잡는 것은
			// PostControllerTest.내_글_목록은_필터_체인이_막는다 이고, 그쪽이 거부한
			// 계층(선택된 핸들러·해석된 예외)을 본다. 이 줄은 무토큰 401 A001 만 고정한다
			"GET,/api/v1/posts/me",
			"PUT,/api/v1/posts/1",
			"DELETE,/api/v1/posts/1",
			"POST,/api/v1/posts/1/comments",
			"PUT,/api/v1/comments/1",
			"DELETE,/api/v1/comments/1",
			// 좋아요·첨부 (sp-docs/api-contract.md §4 의 2026-11-11 D-18 줄). 거부한 계층은
			// 아래 새_인증_경로는_필터_체인이_막는다 가 본다
			"PUT,/api/v1/posts/1/like",
			"DELETE,/api/v1/posts/1/like",
			"POST,/api/v1/posts/1/attachments",
			"DELETE,/api/v1/attachments/1"
	})
	@DisplayName("인증이 필요한 경로는 토큰 없이 401 A001 이다")
	void 인증이_필요한_경로(String method, String path) throws Exception {
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A001"));
	}

	/**
	 * 좋아요·첨부의 인증 경로는 <b>필터 체인이</b> 막는다 — 요청이 디스패치되지 않는다
	 * (sp-docs/plan/phase2-board.md B-16 의 검증표).
	 *
	 * <p><b>상태 코드만으로는 거부한 계층이 보이지 않는다</b> (sp-docs/api-contract.md §4 의
	 * {@code /posts/me} 블록인용). 공개 규칙이 이 경로를 먼저 잡으면 요청이 디스패치되고, 핸들러의
	 * {@code @CurrentMember} 가 익명 principal 을 보고 같은 401 {@code A001} 을 낸다. 그래서
	 * <b>선택된 핸들러와 해석된 예외가 둘 다 비어 있는지</b>를 본다 — 필터 체인이 막으면
	 * {@code DispatcherServlet} 에 닿지 않아 둘 다 없다.
	 */
	@ParameterizedTest(name = "{0} {1}")
	@CsvSource({
			"PUT,/api/v1/posts/1/like",
			"DELETE,/api/v1/posts/1/like",
			"POST,/api/v1/posts/1/attachments",
			"DELETE,/api/v1/attachments/1"
	})
	@DisplayName("좋아요·첨부의 인증 경로는 토큰 없이 필터 체인이 401 A001 로 막는다")
	void 새_인증_경로는_필터_체인이_막는다(String method, String path) throws Exception {
		MvcResult result = this.mockMvc.perform(request(HttpMethod.valueOf(method), path))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A001"))
				.andReturn();

		assertFilterChainRejected(result);
	}

	/**
	 * 비로그인 허용 경로 (sp-docs/api-contract.md §4, sp-docs/security.md §5.2).
	 *
	 * <p>같은 경로의 쓰기 메서드는 위 테스트가 401 로 단언한다 — 메서드를 가르지 않고
	 * {@code permitAll} 을 주면 그쪽이 빨개진다. 첨부 내려받기({@code GET /attachments/{id}})와
	 * 지우기({@code DELETE})가 그 짝이다.
	 */
	@ParameterizedTest(name = "GET {0}")
	@ValueSource(strings = {"/api/v1/posts", "/api/v1/posts/1", "/api/v1/posts/1/comments",
			"/api/v1/attachments/1"})
	@DisplayName("비로그인 허용 경로는 토큰 없이도 401 이 아니다")
	void 비로그인_허용_경로(String path) throws Exception {
		this.mockMvc.perform(get(path)).andExpect(notUnauthorized());
	}

	/**
	 * 상세 조회는 인증을 선택으로 받지만 <b>실린 토큰은 검증한다</b> — 잘못된 토큰을 익명으로
	 * 낮추지 않는다 (sp-docs/api-contract.md §4.8). sp-docs/requirements/board.md §9.1 이
	 * 「{@code permitAll} 경로에 잘못된 토큰을 보내는 테스트」 로 적은 줄이다. 코드는 §8.5 의
	 * 경계대로 변조가 {@code A002}, 만료가 {@code A003} 이다.
	 *
	 * <p><b>거부한 계층까지 본다.</b> 필터 체인이 막아야 핸들러가 토큰 없는 요청처럼 돌지 않는다
	 * — 같은 경로가 토큰 없이는 401 이 아닌 것({@link #비로그인_허용_경로})이 그 대조다.
	 */
	@ParameterizedTest(name = "{0}")
	@CsvSource({
			"변조,A002,유효하지 않은 토큰입니다.",
			"만료,A003,만료된 토큰입니다."
	})
	@DisplayName("상세 조회에 잘못된 토큰이 오면 필터 체인이 401 로 막는다")
	void 상세_조회의_잘못된_토큰은_401(String kind, String code, String message) throws Exception {
		String token = "변조".equals(kind)
				? TestTokenFactory.tamperedToken(ACCOUNT_ID, "USER")
				: TestTokenFactory.expiredToken(ACCOUNT_ID, "USER");

		MvcResult result = this.mockMvc.perform(get("/api/v1/posts/1")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value(code))
				.andExpect(jsonPath("$.error.message").value(message))
				.andReturn();

		assertFilterChainRejected(result);
	}

	@Test
	@DisplayName("선언되지 않은 경로는 인증을 요구한다")
	void 선언되지_않은_경로는_막힌다() throws Exception {
		this.mockMvc.perform(get("/api/v1/somewhere-new"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A001"));
	}

	// --- 인프라 경로 (sp-docs/security.md §5.1.1) ---

	@Test
	@DisplayName("토큰 없이 /swagger-ui.html 은 302 로 /swagger-ui/index.html 로 간다")
	void swagger_진입점은_인증_없이_열린다() throws Exception {
		this.mockMvc.perform(get("/swagger-ui.html"))
				.andExpect(status().is3xxRedirection())
				// /login 으로 가면 폼 로그인이 살아 있거나 permitAll 이 빠진 것이다
				.andExpect(redirectedUrl("/swagger-ui/index.html"));
	}

	@Test
	@DisplayName("토큰 없이 /swagger-ui/index.html 이 200 이다")
	void swagger_ui_는_인증_없이_열린다() throws Exception {
		this.mockMvc.perform(get("/swagger-ui/index.html"))
				.andExpect(status().isOk());
	}

	@Test
	@DisplayName("토큰 없이 /v3/api-docs 가 200 과 OpenAPI 문서를 돌려준다")
	void api_docs_는_인증_없이_열린다() throws Exception {
		this.mockMvc.perform(get("/v3/api-docs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.openapi").exists())
				.andExpect(jsonPath("$.info.title").value("board-service API"));
	}

	@Test
	@DisplayName("/actuator/health 는 인증 없이 열린다")
	void actuator_health_는_열린다() throws Exception {
		this.mockMvc.perform(get("/actuator/health"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("UP"));
	}

	/**
	 * health 외의 actuator 는 <b>무토큰 401 {@code A001}, 유효 토큰 403 {@code A004}</b> 다.
	 * <b>404 가 아니다</b> — {@code exposure.include: health} 가 엔드포인트를 등록조차 하지
	 * 않지만 Security 필터 체인이 디스패치보다 먼저 거부한다 (sp-docs/security.md §5.1.1 의
	 * 측정값).
	 */
	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"/actuator", "/actuator/env", "/actuator/beans", "/actuator/metrics",
			"/actuator/configprops", "/actuator/mappings"})
	@DisplayName("health 외의 actuator 경로는 무토큰 401 A001 이다")
	void actuator_는_무토큰_401(String path) throws Exception {
		this.mockMvc.perform(get(path))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A001"));
	}

	/**
	 * 진입점의 인가 실패다. 그 403 은 {@code WWW-Authenticate} 를 싣지 않는다 — 토큰을 거부한 것이 아니다
	 * (sp-docs/api-contract.md §8.5 의 「{@code WWW-Authenticate}」). 그 단언은 sp-docs/plan/phase2-board.md 의
	 * B-41 이 더했다.
	 */
	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"/actuator", "/actuator/env", "/actuator/beans", "/actuator/metrics",
			"/actuator/configprops", "/actuator/mappings"})
	@DisplayName("health 외의 actuator 경로는 유효 토큰으로도 403 A004 이고 WWW-Authenticate 를 싣지 않는다")
	void actuator_는_인증해도_403(String path) throws Exception {
		this.mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer()))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.error.code").value("A004"))
				.andExpect(jsonPath("$.error.message").value("권한이 없습니다."))
				.andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
	}

	// --- 토큰 검증 (sp-docs/api-contract.md §6 §8.5) ---

	/**
	 * <b>기대값을 리터럴로 적는다.</b> 구현의 상수를 기대값 자리에 쓰면 그 상수를 자기 자신과
	 * 견주는 것이 되어 어떤 값이어도 통과한다. board 가 검증하는 토큰은 auth 가 발급하므로
	 * (sp-docs/api-contract.md §6) 이 값이 어긋나면 auth 가 발급한 토큰의 권한이 사라진다.
	 */
	@Test
	@DisplayName("role claim 이름이 Claim 계약의 값이다")
	void claim_계약값() {
		assertThat(RoleClaimConverter.CLAIM_ROLE)
				.as("권한 claim 의 이름이다 (sp-docs/api-contract.md §6)")
				.isEqualTo("role");
	}

	@Test
	@DisplayName("유효한 토큰이 통과하고 LoginMember 가 sub·role 로 채워진다")
	void 유효한_토큰으로_인증된다() throws Exception {
		this.mockMvc.perform(get("/test/current-member").header(HttpHeaders.AUTHORIZATION, bearer()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.accountId").value(ACCOUNT_ID))
				.andExpect(jsonPath("$.role").value("ADMIN"))
				.andExpect(jsonPath("$.nickname").doesNotExist());
	}

	@Test
	@DisplayName("LoginMember 의 필드는 accountId·role 이고 nickname 이 없다")
	void login_member_필드_목록() {
		List<String> fields = Arrays.stream(LoginMember.class.getRecordComponents())
				.map(RecordComponent::getName)
				.toList();

		assertThat(fields)
				.as("nickname 은 JWT Claim 에 없다. 작성자 닉네임은 MemberClient 로 얻는다 "
						+ "(sp-docs/api-contract.md §6)")
				.containsExactly("accountId", "role");
	}

	@Test
	@DisplayName("role = ADMIN 토큰은 ROLE_ADMIN 권한을 갖는다")
	void role_claim_이_권한이_된다() throws Exception {
		this.mockMvc.perform(get("/test/authorities").header(HttpHeaders.AUTHORIZATION, bearer()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[0]").value("ROLE_ADMIN"));
	}

	@Test
	@DisplayName("Authorization 헤더가 없으면 401 A001 이다")
	void 헤더가_없으면_A001() throws Exception {
		assertAuthFailure(null, "A001", "인증이 필요합니다.");
	}

	/**
	 * RFC 6750 §2.1 의 {@code b64token} 문법을 위반한 값은 애초에 bearer 자격증명이 아니다
	 * (sp-docs/api-contract.md §8.5). Spring 의 {@code DefaultBearerTokenResolver} 가 디코더
	 * 앞에서 끊으므로 {@code A002} 가 아니라 {@code A001} 이다.
	 */
	@Test
	@DisplayName("b64token 문법을 위반한 값은 401 A001 이다")
	void 문법_위반은_A001() throws Exception {
		assertAuthFailure("Bearer not!a!token", "A001", "인증이 필요합니다.");
	}

	@Test
	@DisplayName("문법은 맞지만 JWT 가 아닌 값은 401 A002 다")
	void JWT_가_아니면_A002() throws Exception {
		assertAuthFailure("Bearer notajwt", "A002", "유효하지 않은 토큰입니다.");
	}

	@Test
	@DisplayName("서명과 어긋나게 변조된 토큰은 401 A002 다")
	void 변조된_토큰은_A002() throws Exception {
		assertAuthFailure("Bearer " + TestTokenFactory.tamperedToken(ACCOUNT_ID, "USER"),
				"A002", "유효하지 않은 토큰입니다.");
	}

	@Test
	@DisplayName("만료된 토큰은 401 A003 이다")
	void 만료된_토큰은_A003() throws Exception {
		assertAuthFailure("Bearer " + TestTokenFactory.expiredToken(ACCOUNT_ID, "USER"),
				"A003", "만료된 토큰입니다.");
	}

	/**
	 * 서명은 맞지만 Claim 계약(sp-docs/api-contract.md §6)을 어긴 토큰도 {@code A002} 다
	 * (§8.5 "그 밖의 claim 검증 실패").
	 *
	 * <p><b>board 의 디코더에는 Claim 계약 검증기가 없다</b> — board 의 집행 지점은 인자 해석이다
	 * (sp-docs/tech-stack.md §2.1 의 집행 지점 표). 공개키가 auth 것 하나이므로 서명이 맞으면서 계약을
	 * 어긴 토큰은 통상 존재하지 않고, 그 상황을 드러내는 지점은 {@code CurrentMemberArgumentResolver} 의
	 * claim 가드다. <b>이 두 테스트가 그 가운데 {@code sub}·{@code role} 의 가드를 받친다</b> — 가드를
	 * 지우면 비숫자 {@code sub} 는 500 이 되고 빠진 {@code role} 은 {@code LoginMember.role = null} 로
	 * 조용히 통과한다. {@code iss} 의 가드는 {@link #iss_가_계약값이_아닌_토큰은_인자_해석이_거부한다} 가 받친다.
	 */
	@Test
	@DisplayName("sub 가 account.id 가 아닌 토큰은 401 A002 다")
	void sub_가_숫자가_아니면_A002() throws Exception {
		assertAuthFailure("Bearer " + TestTokenFactory.tokenWithSubject("not-a-number", "USER"),
				"A002", "유효하지 않은 토큰입니다.");
	}

	@Test
	@DisplayName("role claim 이 없거나 공백인 토큰은 401 A002 다")
	void role_이_없으면_A002() throws Exception {
		assertAuthFailure("Bearer " + TestTokenFactory.tokenWithoutRole(ACCOUNT_ID),
				"A002", "유효하지 않은 토큰입니다.");
		assertAuthFailure("Bearer " + TestTokenFactory.tokenWithBlankRole(ACCOUNT_ID),
				"A002", "유효하지 않은 토큰입니다.");
	}

	/**
	 * 서명이 유효해도 {@code role} 이 sp-docs/api-contract.md §6 의 열거 밖이면 <b>계약 위반
	 * 토큰</b>이다 — 누락·공백과 같은 401 {@code A002} 다 (§8.5 의 "그 밖의 claim 검증 실패").
	 * 집행 지점은 {@code CurrentMemberArgumentResolver} 이고, 그래서 {@code @CurrentMember} 를
	 * 받는 핸들러를 지나야 관측된다 (sp-docs/tech-stack.md §2.1).
	 *
	 * <p><b>대소문자와 {@code ROLE_} 접두어를 관용하지 않는다.</b> 관용하면 검증 측이 발급 측
	 * 계약보다 넓은 값을 받아들이게 되고, 권한 이름({@code ROLE_ADMIN})과 claim 값
	 * ({@code ADMIN})의 구별이 흐려진다 — {@link RoleClaimConverter} 가 접두어를 붙이는 쪽이다.
	 */
	@ParameterizedTest(name = "role = \"{0}\"")
	@ValueSource(strings = {"BOGUS", "user", "ROLE_ADMIN"})
	@DisplayName("role 이 열거 밖인 토큰은 401 A002 다")
	void 열거_밖_role_은_A002(String role) throws Exception {
		assertAuthFailure("Bearer " + TestTokenFactory.accessToken(ACCOUNT_ID, role),
				"A002", "유효하지 않은 토큰입니다.");
	}

	/**
	 * <b>거부 사유를 응답으로 구별하지 않는다</b> (sp-docs/api-contract.md §6) — 누락·공백·열거
	 * 밖의 응답 본문이 바이트 동일이다.
	 *
	 * <p><b>비교 앞에 {@code isNotEmpty()} 가드를 둔다.</b> 본문이 비면 어떤 바이트 비교도
	 * 통과하므로 가드가 없으면 이 단언이 조용히 공허해진다. 셋이 모두 비는 경우를 그 하나로
	 * 막는다 — 기준이 비지 않으면서 나머지 둘과 같다면 셋 다 비지 않았다.
	 */
	@Test
	@DisplayName("열거 밖 role 의 401 응답 본문이 누락·공백과 바이트 동일하다")
	void 열거_밖_role_의_응답이_누락과_같다() throws Exception {
		byte[] missing = authFailureBody(TestTokenFactory.tokenWithoutRole(ACCOUNT_ID));
		byte[] blank = authFailureBody(TestTokenFactory.tokenWithBlankRole(ACCOUNT_ID));
		byte[] offEnum = authFailureBody(TestTokenFactory.accessToken(ACCOUNT_ID, "BOGUS"));

		assertThat(missing)
				.as("빈 본문끼리는 어떤 바이트 비교도 통과한다 — 비교의 기준이 비어 있으면 안 된다")
				.isNotEmpty();
		assertThat(offEnum)
				.as("거부 사유가 응답에 드러나면 안 된다 (sp-docs/api-contract.md §6 §8.5)")
				.isEqualTo(missing)
				.isEqualTo(blank);
	}

	/**
	 * 서명·만료·{@code sub}·{@code role} 은 맞고 {@code iss} 가 계약값이 아니거나 없는 토큰이다 —
	 * sp-docs/plan/phase2-board.md 의 B-42 가 sp-docs/plan/phase2-auth-member.md 의 AU-37 검증표를 board 의 경로로
	 * 읽은 줄이다. 디코더는 {@code iss} 를 보지 않아({@code JwtDecoderValidatorsTest}) 그 토큰이 필터를 지나고,
	 * {@code @CurrentMember} 의 인자 해석이 401 {@code A002} 로 거부한다 (sp-docs/api-contract.md §6 의 {@code iss} 줄,
	 * sp-docs/tech-stack.md §2.1 의 집행 지점 표). 그 401 은 챌린지 하나를 싣는다 (sp-docs/api-contract.md §8.5 의
	 * 「{@code WWW-Authenticate}」).
	 *
	 * <p>거부한 자리를 해석된 예외로 함께 본다 — 디코더가 거부했다면 디스패치가 없어 비어 있다. 경우마다 잡는 구현은
	 * {@link #계약_밖의_iss()} 가 적는다. 같은 토큰을 {@code @OptionalCurrentMember} 에 보낸 줄은
	 * {@code OptionalCurrentMemberArgumentResolverTest} 에 있다.
	 */
	@ParameterizedTest(name = "iss 가 {0}")
	@MethodSource("계약_밖의_iss")
	@DisplayName("iss 가 계약값이 아니거나 없는 토큰은 인자 해석이 401 A002 로 거부하고 WWW-Authenticate 하나를 싣는다")
	void iss_가_계약값이_아닌_토큰은_인자_해석이_거부한다(String variant, String path, String issuer) throws Exception {
		MvcResult result = this.mockMvc.perform(get(path)
						.header(HttpHeaders.AUTHORIZATION,
								"Bearer " + TestTokenFactory.tokenIssuedBy(issuer, ACCOUNT_ID, "USER")))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A002"))
				.andExpect(jsonPath("$.error.message").value("유효하지 않은 토큰입니다."))
				.andExpect(header().stringValues(HttpHeaders.WWW_AUTHENTICATE, INVALID_TOKEN_챌린지))
				.andReturn();

		assertThat(result.getResolvedException())
				.as("인자 해석이 거부해야 한다 — 디코더가 거부했다면 디스패치가 없어 비어 있다")
				.isInstanceOf(BusinessException.class);
	}

	/**
	 * 각 줄의 {@code iss}({@code null} 이면 싣지 않는다)와 보낼 경로, 그 줄이 잡는 판정이다. 계약값은
	 * {@code auth-service} 다 (sp-docs/api-contract.md §6) — 글자가 하나라도 다르면(대소문자·공백도) 계약 위반이다.
	 * 포함만 보는 판정(예: {@code contains})은 끝 공백 줄과 URL 꼴 줄이 함께 잡는다.
	 */
	static Stream<Arguments> 계약_밖의_iss() {
		return Stream.of(
				// iss 를 보지 않는 판정
				Arguments.of("다른 값", "/api/v1/posts/me", "other-issuer"),
				// 값이 있을 때만 보는 판정
				Arguments.of("없음", "/api/v1/posts/me", null),
				// 대소문자를 접어 견주는 판정
				Arguments.of("대소문자만 다름", "/api/v1/posts/me", "AUTH-SERVICE"),
				// 다듬어 견주는 판정(예: trim)과 앞부분만 견주는 판정(예: startsWith)
				Arguments.of("끝 공백", "/api/v1/posts/me", "auth-service "),
				// 뒷부분만 견주는 판정(예: endsWith). 업무 코드 없이 @CurrentMember 만 받는 프로브 경로로 보내
				// 판정을 인자 해석이 아닌 업무 핸들러에 둔 구현도 잡는다
				Arguments.of("URL 꼴", "/test/current-member", "https://auth-service"));
	}

	/**
	 * JWT 검증 필터를 직접 만들지 않았다 (B-04 완료 기준, sp-docs/tech-stack.md §2).
	 *
	 * <p>표준 {@code BearerTokenAuthenticationFilter} 가 체인에 있고, 체인의 어느 필터도 이
	 * 서비스의 코드가 아님을 함께 본다 — 하나만 보면 표준 필터를 두고 그 옆에 자작 필터를 더해도
	 * 통과한다.
	 */
	@Test
	@DisplayName("토큰 검증은 표준 필터가 하고 체인에 자작 필터가 없다")
	void 검증_필터를_직접_만들지_않았다() {
		List<Filter> filters = this.filterChainProxy.getFilterChains().stream()
				.flatMap(chain -> chain.getFilters().stream())
				.toList();

		assertThat(filters)
				.as("표준 검증 필터가 체인에 있어야 한다 (sp-docs/tech-stack.md §2.1)")
				.hasAtLeastOneElementOfType(BearerTokenAuthenticationFilter.class);
		assertThat(filters)
				.as("JWT 필터를 직접 만들지 않는다 (B-04 완료 기준)")
				.noneMatch(filter -> filter.getClass().getName().startsWith("com.example.board"));
	}

	// --- WWW-Authenticate (sp-docs/api-contract.md §8.5 의 「WWW-Authenticate」) ---

	/**
	 * 토큰 인증이 거부한 401 은 그 코드의 챌린지 하나를 싣는다 — sp-docs/plan/phase2-board.md 의 B-41 이다.
	 *
	 * <p>헤더의 값 목록이 그 하나와 같은지 본다 — 헤더가 둘이 되거나 다른 속성(예: {@code error_description})이
	 * 붙으면 빨개진다. {@code MockMvc} 는 본문을 쓴 뒤에 단 헤더도 받으므로, 진입점이 본문보다 먼저 싣는지는
	 * {@code SecurityErrorResponderTest} 가 내장 서버로 본다.
	 */
	@Test
	@DisplayName("토큰 없이 인증 경로는 401 A001 이고 WWW-Authenticate 가 Bearer realm=\"sp\" 하나다")
	void 토큰_없는_401_은_A001_의_챌린지_하나를_싣는다() throws Exception {
		this.mockMvc.perform(get("/api/v1/posts/me"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A001"))
				.andExpect(header().stringValues(HttpHeaders.WWW_AUTHENTICATE, A001_챌린지));
	}

	/**
	 * 필터가 거부한 토큰도 그 코드의 챌린지 하나다. 값은 예외의 종류가 아니라 코드를 따른다 — {@code b64token}
	 * 문법 위반은 {@code A001} 이라 {@code error} 가 없다(프레임워크의 Bearer 진입점은 그 요청에
	 * {@code error="invalid_token"} 을 냈다 — sp-docs/plan/phase1.md 의 D-55 가 쟀다).
	 */
	@ParameterizedTest(name = "{0}")
	@MethodSource("인증_경로에서_필터가_거부하는_토큰")
	@DisplayName("거부되는 토큰을 실은 인증 경로의 401 은 그 코드의 WWW-Authenticate 하나를 싣는다")
	void 거부되는_토큰의_401_은_그_코드의_챌린지_하나를_싣는다(String variant, String authorization, String code,
			String challenge) throws Exception {
		this.mockMvc.perform(get("/api/v1/posts/me").header(HttpHeaders.AUTHORIZATION, authorization))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value(code))
				.andExpect(header().stringValues(HttpHeaders.WWW_AUTHENTICATE, challenge));
	}

	/** 각 줄의 코드는 sp-docs/api-contract.md §8.5 의 표, 챌린지는 같은 절의 「{@code WWW-Authenticate}」 표다. */
	static Stream<Arguments> 인증_경로에서_필터가_거부하는_토큰() {
		return Stream.of(
				Arguments.of("b64token 문법 위반", "Bearer not!a!token", "A001", A001_챌린지),
				Arguments.of("JWT 가 아닌 값", "Bearer notajwt", "A002", INVALID_TOKEN_챌린지),
				Arguments.of("만료", "Bearer " + TestTokenFactory.expiredToken(ACCOUNT_ID, "USER"), "A003",
						INVALID_TOKEN_챌린지));
	}

	/**
	 * 서명은 맞고 {@code role} 이 열거 밖인 토큰은 필터를 지나 {@code @CurrentMember} 의 인자 해석이 거부한다
	 * (sp-docs/api-contract.md §8.5 의 블록인용) — 그 401 도 챌린지를 싣는다. 거부한 자리를 해석된 예외로 함께
	 * 본다 — 필터가 거부했다면 디스패치가 없어 비어 있다.
	 */
	@Test
	@DisplayName("role 이 열거 밖인 토큰을 인자 해석이 거부한 401 A002 도 WWW-Authenticate 하나를 싣는다")
	void 인자_해석이_거부한_401_도_챌린지를_싣는다() throws Exception {
		MvcResult result = this.mockMvc.perform(get("/api/v1/posts/me")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + TestTokenFactory.accessToken(ACCOUNT_ID, "BOGUS")))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A002"))
				.andExpect(header().stringValues(HttpHeaders.WWW_AUTHENTICATE, INVALID_TOKEN_챌린지))
				.andReturn();

		assertThat(result.getResolvedException())
				.as("인자 해석이 거부해야 한다 — 필터가 거부했다면 디스패치가 없어 비어 있다")
				.isInstanceOf(BusinessException.class);
	}

	/**
	 * 무인증 경로에 실린 토큰을 필터가 거부한 401 도 싣는다 — 진입점은 요청의 경로로 가르지 않는다. 그 401 은
	 * sp-docs/api-contract.md §8.5 의 「{@code WWW-Authenticate}」 가 싣는다고 정한 필터의 401 이다 — 같은 절의
	 * 「무인증 경로에 실린 토큰」 이 JWT 가 아닌 값을 인증 경로와 같은 401 로 두고 요청은 핸들러에 닿지 않는다고
	 * 적는다. 그래서 필터가 거부했는지를 선택된 핸들러와 해석된 예외로 함께 본다.
	 *
	 * <p>sp-docs/plan/phase2-board.md B-41 의 검증표 밖이다 — B-41 의 구현 중에 오케스트레이터가 더하기로
	 * 정했다(2026-12-12). 진입점이 경로로 가르는 구현이 여기서 빨개진다.
	 */
	@Test
	@DisplayName("상세 조회(무인증 경로)에 디코더가 거부하는 토큰을 실은 401 A002 도 WWW-Authenticate 하나를 싣는다")
	void 무인증_경로에_실린_토큰을_거부한_401_도_챌린지를_싣는다() throws Exception {
		MvcResult result = this.mockMvc.perform(get("/api/v1/posts/1")
						.header(HttpHeaders.AUTHORIZATION, "Bearer notajwt"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("A002"))
				.andExpect(header().stringValues(HttpHeaders.WWW_AUTHENTICATE, INVALID_TOKEN_챌린지))
				.andReturn();

		assertFilterChainRejected(result);
	}

	// --- STATELESS (sp-docs/security.md §1) ---

	@Test
	@DisplayName("세션이 생성되지 않고 세션 쿠키도 내려가지 않는다")
	void 세션이_생성되지_않는다() throws Exception {
		assertNoSession(this.mockMvc.perform(post("/api/v1/posts")).andReturn());
		assertNoSession(this.mockMvc.perform(get("/test/current-member")
				.header(HttpHeaders.AUTHORIZATION, bearer())).andReturn());
	}

	// --- CORS (sp-docs/security.md §1.1) ---

	@Test
	@DisplayName("CORS 의 메서드·헤더·allowCredentials·노출 헤더가 정본 값이고 * 가 없다")
	void cors_설정값이_정본과_일치한다() {
		assertThat(this.corsConfigurationSource).isInstanceOf(UrlBasedCorsConfigurationSource.class);
		CorsConfiguration configuration =
				((UrlBasedCorsConfigurationSource) this.corsConfigurationSource)
						.getCorsConfigurations().get("/**");

		assertThat(configuration).isNotNull();
		assertThat(configuration.getAllowedOrigins()).isNotEmpty().doesNotContain("*");
		assertThat(configuration.getAllowedOriginPatterns()).isNullOrEmpty();
		// sp-docs/security.md §1.1 이 고정한 다섯 값이다. 리터럴로 적는다 — 운영 코드의
		// 목록을 가져다 자기와 견주면 어떤 값이어도 통과한다.
		//
		// PUT 이 빠지면 board 의 수정 경로(sp-docs/api-contract.md §4 의
		// PUT /api/v1/posts/{id}·PUT /api/v1/comments/{id}) preflight 가 막힌다.
		// containsExactlyInAnyOrder 는 집합을 보므로 빠짐과 덧붙임을 모두 잡는다
		assertThat(configuration.getAllowedMethods())
				.containsExactlyInAnyOrder("GET", "POST", "PUT", "PATCH", "DELETE");
		assertThat(configuration.getAllowedHeaders())
				.containsExactlyInAnyOrder("Authorization", "Content-Type");
		assertThat(configuration.getAllowCredentials())
				.as("토큰을 Authorization 헤더로 보내므로 쿠키를 허용할 이유가 없다")
				.isFalse();
		// 노출 헤더는 비었다 — board 의 정본 값이다(sp-docs/security.md §1.1). 401 의 WWW-Authenticate 도
		// 노출하지 않는다(sp-docs/api-contract.md §8.5). 이 단언은 sp-docs/plan/phase2-board.md 의 B-41 이 더했다
		assertThat(configuration.getExposedHeaders())
				.as("board 는 노출하는 응답 헤더가 없다 (sp-docs/security.md §1.1)")
				.isNullOrEmpty();
	}

	@Test
	@DisplayName("허용 오리진이 비었거나 * 가 섞이면 기동이 실패한다")
	void cors_가드가_기동을_실패시킨다() {
		SecurityConfig securityConfig = new SecurityConfig(this.securityErrorResponder);

		assertThatThrownBy(() -> securityConfig.corsConfigurationSource(List.of(ALLOWED_ORIGIN, "*")))
				.as("값이 환경에서 오므로 * 금지를 지키는 지점은 여기뿐이다")
				.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> securityConfig.corsConfigurationSource(List.of()))
				.as("둘을 함께 본다 — 하나만 보면 다른 쪽이 열린다")
				.isInstanceOf(IllegalStateException.class);
	}

	/** CORS 가 MVC 가 아니라 Security 체인에 있어야 preflight 가 인가 필터에 막히지 않는다. */
	@Test
	@DisplayName("화이트리스트의 오리진은 preflight 를 통과하고 그 밖의 오리진은 막힌다")
	void cors_preflight() throws Exception {
		this.mockMvc.perform(options("/api/v1/posts")
						.header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
						.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
				.andExpect(status().isOk())
				.andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ALLOWED_ORIGIN));

		this.mockMvc.perform(options("/api/v1/posts")
						.header(HttpHeaders.ORIGIN, "http://not-allowed.example")
						.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
				.andExpect(status().isForbidden());
	}

	/**
	 * CORS 처리가 거부한 요청은 공통 응답 형식(sp-docs/api-contract.md §7)이 아닌 평문 403 을 받는다 —
	 * 정본이 받아들인 예외이고, 대상·응답·까닭은 sp-docs/security.md §1.1 이다. 모양은 프레임워크가
	 * 정하므로 판이 바뀌어 달라지면 그 문단이 거짓이 된다 — 상태·본문·{@code Content-Type}·
	 * {@code Access-Control-Allow-Origin} 가운데 하나가 달라지면 이 테스트가 빨개진다. 다른 CORS 헤더는
	 * 보지 않는다 — {@code Access-Control-Allow-Origin} 이 없으면 브라우저가 그 헤더들을 쓰지 않는다.
	 *
	 * <p>업무 경로로 보낸다 — 메서드를 가리지 않고 연 경로({@code /actuator/health} 등)는 CORS 를
	 * MVC 에만 둔 배치에서도 같은 403 이라, 그 경로로는 그 배치를 가려내지 못한다.
	 */
	@Test
	@DisplayName("허용하지 않은 오리진의 preflight 는 평문 403 이고 Content-Type·Access-Control-Allow-Origin 이 없다")
	void cors_가_거부한_preflight_는_평문_403_이다() throws Exception {
		this.mockMvc.perform(options("/api/v1/posts")
						.header(HttpHeaders.ORIGIN, "http://not-allowed.example")
						.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
				.andExpect(cors_거부_응답());
	}

	/**
	 * CORS 처리는 토큰 검사보다 앞이다 (sp-docs/security.md §1.1). 디코더가 거부하는 토큰을 싣고
	 * preflight 없이 보낸 실제 요청(브라우저가 아닌 클라이언트의 꼴이다 — {@code Authorization} 을 실은
	 * 교차 출처 요청이면 브라우저는 그 앞에 preflight 를 보낸다)이 위와 같은 403 이다 — 토큰 검사가
	 * 앞이면 401 {@code A002} 가 된다. 유효한 토큰은 어느 순서로든 토큰 검사를 지나므로 이 순서를 가리지
	 * 못한다.
	 *
	 * <p>핸들러에 닿지 않는다는 것은 여기서 단언하지 않는다 — 까닭은 sp-docs/plan/phase2-auth-member.md
	 * 의 AU-33 이 적고, sp-docs/plan/phase2-board.md 의 B-33 이 그 기준을 따른다. board 에는 요청 수
	 * 제한기가 없다.
	 */
	@Test
	@DisplayName("허용하지 않은 오리진의 요청은 틀린 토큰을 실어도 401 이 아니라 같은 403 이다")
	void cors_처리는_토큰_검사보다_앞이다() throws Exception {
		this.mockMvc.perform(get("/api/v1/posts/me")
						.header(HttpHeaders.ORIGIN, "http://not-allowed.example")
						.header(HttpHeaders.AUTHORIZATION, "Bearer notajwt"))
				.andExpect(cors_거부_응답());
	}

	private String bearer() {
		return "Bearer " + TestTokenFactory.accessToken(ACCOUNT_ID, "ADMIN");
	}

	private void assertAuthFailure(String authorization, String code, String message) throws Exception {
		var requestBuilder = get("/test/current-member");
		if (authorization != null) {
			requestBuilder = requestBuilder.header(HttpHeaders.AUTHORIZATION, authorization);
		}
		this.mockMvc.perform(requestBuilder)
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.success").value(false))
				.andExpect(jsonPath("$.error.code").value(code))
				.andExpect(jsonPath("$.error.message").value(message));
	}

	/** 401 응답 본문의 바이트. 401 이 아니면 그 자리에서 깨지므로 빈 배열이 비교에 들어오지 않는다. */
	private byte[] authFailureBody(String token) throws Exception {
		return this.mockMvc.perform(get("/test/current-member")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isUnauthorized())
				.andReturn()
				.getResponse()
				.getContentAsByteArray();
	}

	/** 필터 체인이 막았으면 디스패치가 없으므로 선택된 핸들러도 해석된 예외도 없다. */
	private static void assertFilterChainRejected(MvcResult result) {
		assertThat(result.getHandler())
				.as("핸들러가 선택됐다면 요청이 필터 체인을 지나 디스패치된 것이다 — 공개 규칙이 이 경로를 "
						+ "먼저 잡았는지 SecurityConfig 의 선언을 본다 (sp-docs/api-contract.md §4)")
				.isNull();
		assertThat(result.getResolvedException())
				.as("필터 체인이 막으면 해석된 예외가 없다. 리졸버가 낸 401 이면 BusinessException 이 담긴다")
				.isNull();
	}

	private void assertNoSession(MvcResult result) {
		assertThat(result.getRequest().getSession(false))
				.as("SessionCreationPolicy.STATELESS 인데 세션이 생겼다")
				.isNull();
		assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
				.noneSatisfy(value -> assertThat(value).contains("JSESSIONID"));
	}

	/**
	 * 응답이 401 이 아닌지만 본다 — 인가를 지난 뒤의 상태는 핸들러가 정하므로 고정하지 않는다. 토큰 없는
	 * 요청이면 인가 규칙이 막지 않았다는 뜻이지만(익명의 거부는 401 이다), 유효 토큰을 실은 요청은 규칙이
	 * 닫혀도 403 이라 녹색이다. 그 닫힘은 {@code PostControllerTest} 의 작성 테스트들이 잡는다
	 * (sp-docs/plan/phase1.md 의 D-43 이 잰 변이).
	 */
	private static ResultMatcher notUnauthorized() {
		return result -> assertThat(result.getResponse().getStatus())
				.as("인가를 통과하지 못했다. 응답 본문: %s", result.getResponse().getContentAsString())
				.isNotEqualTo(401);
	}

	/**
	 * CORS 처리가 거부한 요청의 응답 (sp-docs/security.md §1.1) — 403, 본문은 평문
	 * {@code Invalid CORS request} 그대로, {@code Content-Type} 과 {@code Access-Control-Allow-Origin}
	 * 이 없다. 적은 차례대로 보고 처음 어긋난 것에서 멈춘다.
	 */
	private static ResultMatcher cors_거부_응답() {
		return ResultMatcher.matchAll(
				status().isForbidden(),
				content().string("Invalid CORS request"),
				header().doesNotExist(HttpHeaders.CONTENT_TYPE),
				header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
	}

}
