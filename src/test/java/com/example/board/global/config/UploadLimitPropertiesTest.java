package com.example.board.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * 업로드 한도가 정본 값이다 — 바인딩된 {@link MultipartProperties}·{@link ServerProperties} 를
 * sp-docs/tech-stack.md §4.5 의 표의 바이트 값·수와 견준다 (sp-docs/plan/phase2-board.md B-39).
 *
 * <p><b>효과가 아니라 설정값을 단언한다.</b> 파트 머리·파트 수 한도의 효과는
 * {@code AttachmentMultipartLimitTest} 가 내장 Tomcat 으로 본다. 개당·요청 크기와 {@code max-swallow-size}
 * 의 효과는 그 테스트가 보지 않는다 — 그 셋은 이 테스트가 값을 지킨다. 키가 빠지면 Boot 기본값으로 뜬다
 * (개당 1MB·요청 10MB·{@code max-swallow-size} 2MB·파트 머리 512바이트·파트 수 50).
 *
 * <p><b>기대값은 바이트 수의 리터럴이다</b> — 설정에서 읽으면 그 값이 틀려도 녹색이다. {@code MB}·{@code KB}
 * 는 Spring 의 {@code DataSize} 가 2^20·2^10 바이트로 읽는다 (§4.5 의 {@code max-file-size}·{@code max-part-header-size} 줄).
 *
 * <p>{@code @DynamicPropertySource} 를 쓰지 않는다 — {@code BoardApplicationTest} 와 컨텍스트를 공유한다.
 */
@SpringBootTest
@ActiveProfiles("test")
class UploadLimitPropertiesTest {

	@Autowired
	private MultipartProperties multipartProperties;

	@Autowired
	private ServerProperties serverProperties;

	@Test
	@DisplayName("개당 한도(max-file-size)는 5,242,880바이트다")
	void 개당_한도는_5MB_다() {
		assertThat(this.multipartProperties.getMaxFileSize().toBytes()).isEqualTo(5_242_880L);
	}

	@Test
	@DisplayName("요청 한도(max-request-size)는 6,291,456바이트다")
	void 요청_한도는_6MB_다() {
		assertThat(this.multipartProperties.getMaxRequestSize().toBytes()).isEqualTo(6_291_456L);
	}

	@Test
	@DisplayName("max-swallow-size 는 10,485,760바이트다")
	void max_swallow_size_는_10MB_다() {
		assertThat(this.serverProperties.getTomcat().getMaxSwallowSize().toBytes()).isEqualTo(10_485_760L);
	}

	@Test
	@DisplayName("파트 머리 한도(max-part-header-size)는 2,048바이트다")
	void 파트_머리_한도는_2KB_다() {
		assertThat(this.serverProperties.getTomcat().getMaxPartHeaderSize().toBytes()).isEqualTo(2_048L);
	}

	@Test
	@DisplayName("파트 수 한도(max-part-count)는 10 이다")
	void 파트_수_한도는_10_이다() {
		assertThat(this.serverProperties.getTomcat().getMaxPartCount()).isEqualTo(10);
	}

}
