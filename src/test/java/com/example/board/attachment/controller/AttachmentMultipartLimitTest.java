package com.example.board.attachment.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.board.post.entity.Post;
import com.example.board.post.repository.PostRepository;
import com.example.board.support.TestTokenFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * multipart 해석의 파트 머리·파트 수 한도를 내장 Tomcat 으로 본다 — sp-docs/plan/phase2-board.md B-39
 * 검증표의 ①~⑤. 한도는 sp-docs/tech-stack.md §4.5 의 {@code server.tomcat.max-part-header-size}·
 * {@code server.tomcat.max-part-count} 이고, 넘으면 413 {@code C008} 이다 (sp-docs/api-contract.md §4.7
 * §8.1, sp-docs/requirements/board.md §11 의 판정 순서).
 *
 * <p><b>내장 Tomcat 을 띄운다({@code RANDOM_PORT}).</b> 한도는 서블릿 컨테이너가 요청을 해석할 때
 * 집행하고, {@code MockMvc} 의 multipart 요청은 이미 해석된 모양으로 들어가 그 길을 지나지 않는다 (§4.5 의
 * 블록인용). 프로파일은 {@code test} 이고 한도의 값은 main {@code application.yml} 의 것이 그대로 쓰인다.
 *
 * <p><b>브라우저가 싣는 머리를 원시 소켓으로 그대로 보낸다</b> — 파일 파트의 머리는
 * {@code Content-Disposition: form-data; name="file"; filename="<UTF-8 원시 바이트>"} 와
 * {@code Content-Type: image/png} 의 두 줄에 빈 줄이다 (§4.5 의 {@code max-part-header-size} 줄이 적은 꼴).
 * multipart 를 대신 만드는 클라이언트는 쓰지 않는다 — 파일명을 퍼센트 인코딩하거나 {@code filename*} 를
 * 더하면 머리의 바이트가 달라진다. 머리의 바이트 수(경계 줄 다음부터 빈 줄까지)는 테스트가 세어 전제로
 * 단언한다.
 *
 * <p><b>바이트 수와 파트 수는 리터럴이다</b>(2,048·2,049, 10·11) — 설정에서 읽으면 그 값이 틀려도 녹색이다.
 * 정본 값 자체는 {@code UploadLimitPropertiesTest} 가 견준다. ①·② 는 201 에 더해 응답과 저장된 행의 이름을
 * 본다 — ① 은 머리의 UTF-8 이 풀려 이름이 그대로 저장되는 것까지, ② 는 해석을 지나 이름의 정리까지 간 것을
 * 본다(해석을 지났다는 증거로 400 보다 세다). ④·⑤ 는 {@code file} 파트 하나에 작은
 * 비파일 파트를 더해 파트 수를 채운다 — 파트 수 한도는 파트의 종류를 가리지 않고, 여분의 {@code file}
 * 파트를 버리는 지금 동작에 기대지 않는다.
 *
 * <p><b>저장 루트는 이 클래스의 임시 디렉터리다</b>({@code @TempDir}, sp-docs/tech-stack.md §4.5 의
 * 블록인용). 테스트 프로파일의 {@code ${java.io.tmpdir}} 는 쓰지 않는다.
 *
 * <p>픽스처의 {@code writerId} 와 요청 계정은 1501~1509 를 쓴다. 같은 JVM 의 모든 테스트가 하나의 H2 DB 를
 * 보므로 (sp-docs/tech-stack.md §5.3) 2026-12-09 에 테스트 소스 전체에서 그 값을 쓰는 곳이 없는 것을
 * 확인하고 골랐다. {@code @AfterEach} 가 자기 대역의 글과 그 글의 첨부만 지운다 — {@code attachment.post_id}
 * 에 FK 가 있으므로 ({@code fk_attachment_post_id}) 첨부를 먼저 지운다.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AttachmentMultipartLimitTest {

	/** multipart 경계. 본문의 다른 바이트와 겹치지 않으면 된다. */
	private static final String BOUNDARY = "----B39PartLimitBoundary";

	private static final byte[] CRLF = {'\r', '\n'};

	private static final byte[] HEAD_END = {'\r', '\n', '\r', '\n'};

	/** sp-docs/api-contract.md §6 의 {@code role} claim 값. */
	private static final String USER = "USER";

	// sp-docs/requirements/board.md §11 의 「형식 판정의 매직 바이트」 표의 PNG. 머리 뒤는 이미지가 아닌 바이트다
	private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};

	private static final ObjectMapper JSON = new ObjectMapper();

	@TempDir
	static Path storageRoot;

	@DynamicPropertySource
	static void testEnvironment(DynamicPropertyRegistry registry) {
		TestTokenFactory.registerPublicKeyLocation(registry);
		registry.add("attachment.storage-root", () -> storageRoot.toString());
	}

	@LocalServerPort
	private int port;

	@Autowired
	private PostRepository postRepository;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@AfterEach
	void 픽스처_정리() {
		// attachment.post_id 에 FK 가 있으므로 (fk_attachment_post_id) 첨부를 먼저 지운다
		this.jdbcTemplate.update("DELETE FROM attachment WHERE post_id IN "
				+ "(SELECT id FROM post WHERE writer_id BETWEEN 1501 AND 1509)");
		this.jdbcTemplate.update("DELETE FROM post WHERE writer_id BETWEEN 1501 AND 1509");
	}

	/** 검증표 ① — 결함의 최소 재현이다. 머리의 UTF-8 이 풀려 이름이 그대로 저장되는 것까지 본다. */
	@Test
	@DisplayName("① 한글 255자 파일명(머리 850바이트)은 201 이고 응답과 저장된 행이 보낸 이름이다")
	void 한글_255자_파일명은_보낸_이름으로_저장된다() throws IOException {
		String filename = "한글파일명".repeat(51);
		byte[] header = 파일_파트_머리(filename);
		assertThat(filename).as("전제: UTF-16 255단위").hasSize(255);
		assertThat(filename.getBytes(StandardCharsets.UTF_8)).as("전제: UTF-8 765바이트").hasSize(765);
		assertThat(header).as("전제: 파트 머리가 850바이트").hasSize(850);

		Response response = 올린다(게시글을_만든다(1501L), List.of(new Part(header, PNG)));

		assertThat(response.status()).as(response.body()).isEqualTo(201);
		assertThat(response.json().path("data").path("originalFilename").asText()).isEqualTo(filename);
		assertThat(저장된_이름(response)).isEqualTo(filename);
	}

	/** 검증표 ② — 머리 한도의 아래쪽 경계. 정리하면 {@code a.png} 인 규칙 안의 이름으로 머리를 정확히 채운다. */
	@Test
	@DisplayName("② 머리가 2,048바이트인 요청(d/ 를 979번 붙인 a.png)은 201 이고 응답과 저장된 행이 a.png 다")
	void 머리가_2048바이트면_해석을_지난다() throws IOException {
		String filename = "d/".repeat(979) + "a.png";
		byte[] header = 파일_파트_머리(filename);
		assertThat(header).as("전제: 파트 머리가 2,048바이트").hasSize(2048);

		Response response = 올린다(게시글을_만든다(1502L), List.of(new Part(header, PNG)));

		assertThat(response.status()).as(response.body()).isEqualTo(201);
		assertThat(response.json().path("data").path("originalFilename").asText()).isEqualTo("a.png");
		assertThat(저장된_이름(response)).isEqualTo("a.png");
	}

	/** 검증표 ③ — 머리 한도의 위쪽 경계. */
	@Test
	@DisplayName("③ 머리가 2,049바이트인 요청(ASCII 1,964자)은 413 C008 이다")
	void 머리가_2049바이트면_413_C008_이다() throws IOException {
		String filename = "a".repeat(1964);
		byte[] header = 파일_파트_머리(filename);
		assertThat(header).as("전제: 파트 머리가 2,049바이트").hasSize(2049);

		Response response = 올린다(게시글을_만든다(1503L), List.of(new Part(header, PNG)));

		assertThat(response.status()).as(response.body()).isEqualTo(413);
		assertThat(response.json().path("error").path("code").asText()).isEqualTo("C008");
	}

	/** 검증표 ④ — 파트 수 한도의 아래쪽 경계. */
	@Test
	@DisplayName("④ file 파트 하나와 작은 비파일 파트 9개(파트 10개)는 201 이다")
	void 파트가_10개면_201_이다() throws IOException {
		List<Part> parts = 파일_파트와_비파일_파트(9);
		assertThat(parts).as("전제: 파트 10개").hasSize(10);

		Response response = 올린다(게시글을_만든다(1504L), parts);

		assertThat(response.status()).as(response.body()).isEqualTo(201);
	}

	/** 검증표 ⑤ — 파트 수 한도의 위쪽 경계. */
	@Test
	@DisplayName("⑤ file 파트 하나와 작은 비파일 파트 10개(파트 11개)는 413 C008 이다")
	void 파트가_11개면_413_C008_이다() throws IOException {
		List<Part> parts = 파일_파트와_비파일_파트(10);
		assertThat(parts).as("전제: 파트 11개").hasSize(11);

		Response response = 올린다(게시글을_만든다(1505L), parts);

		assertThat(response.status()).as(response.body()).isEqualTo(413);
		assertThat(response.json().path("error").path("code").asText()).isEqualTo("C008");
	}

	/**
	 * 브라우저가 싣는 파일 파트의 머리 — 경계 줄 다음부터 빈 줄까지다 (sp-docs/tech-stack.md §4.5 의
	 * {@code max-part-header-size} 줄). 파일명은 UTF-8 원시 바이트 그대로다 — 브라우저는 {@code "}·CR·LF 만
	 * 퍼센트로 바꾸는데 이 클래스가 보내는 이름에는 그 셋이 없다.
	 */
	private static byte[] 파일_파트_머리(String filename) {
		return ("Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
				+ "Content-Type: image/png\r\n"
				+ "\r\n").getBytes(StandardCharsets.UTF_8);
	}

	/** {@code file} 파트 하나({@code a.png})와 그 뒤의 작은 비파일 파트({@code note0}…) {@code notes} 개. */
	private static List<Part> 파일_파트와_비파일_파트(int notes) {
		List<Part> parts = new ArrayList<>();
		parts.add(new Part(파일_파트_머리("a.png"), PNG));
		for (int i = 0; i < notes; i++) {
			byte[] header = ("Content-Disposition: form-data; name=\"note" + i + "\"\r\n\r\n")
					.getBytes(StandardCharsets.US_ASCII);
			parts.add(new Part(header, new byte[] {'x'}));
		}
		return parts;
	}

	/**
	 * 원시 소켓으로 올린다 — 본문의 바이트가 그대로 간다. 본문을 다 보낸 뒤 응답을 끝까지 읽는다
	 * ({@code Connection: close} 라 서버가 응답 뒤에 연결을 닫는다).
	 */
	private Response 올린다(Post post, List<Part> parts) throws IOException {
		byte[] body = 본문(parts);
		String head = "POST /api/v1/posts/" + post.getId() + "/attachments HTTP/1.1\r\n"
				+ "Host: localhost:" + this.port + "\r\n"
				+ "Authorization: Bearer " + TestTokenFactory.accessToken(post.getWriterId(), USER) + "\r\n"
				+ "Content-Type: multipart/form-data; boundary=" + BOUNDARY + "\r\n"
				+ "Content-Length: " + body.length + "\r\n"
				+ "Connection: close\r\n"
				+ "\r\n";
		try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), this.port)) {
			socket.setSoTimeout(30_000);
			OutputStream out = socket.getOutputStream();
			out.write(head.getBytes(StandardCharsets.US_ASCII));
			out.write(body);
			out.flush();
			return Response.of(socket.getInputStream().readAllBytes());
		}
	}

	private static byte[] 본문(List<Part> parts) {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		for (Part part : parts) {
			body.writeBytes(("--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.US_ASCII));
			body.writeBytes(part.header());
			body.writeBytes(part.content());
			body.writeBytes(CRLF);
		}
		body.writeBytes(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.US_ASCII));
		return body.toByteArray();
	}

	private Post 게시글을_만든다(long writerId) {
		return this.postRepository.saveAndFlush(Post.builder()
				.writerId(writerId)
				.writerNickname("글작성자")
				.title("첨부 대상")
				.content("본문")
				.build());
	}

	private String 저장된_이름(Response response) throws IOException {
		long id = response.json().path("data").path("id").asLong();
		return this.jdbcTemplate.queryForObject(
				"SELECT original_filename FROM attachment WHERE id = ?", String.class, id);
	}

	/** {@code chunked} 본문을 푼다 (RFC 9112 §7.1). 크기 줄의 확장은 버리고 트레일러는 읽지 않는다. */
	private static byte[] 청크를_푼다(byte[] chunked) {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		int pos = 0;
		while (true) {
			int lineEnd = indexOf(chunked, CRLF, pos);
			if (lineEnd < 0) {
				throw new IllegalStateException("청크의 크기 줄이 끝나지 않았다");
			}
			String sizeLine = new String(chunked, pos, lineEnd - pos, StandardCharsets.US_ASCII);
			int size = Integer.parseInt(sizeLine.split(";")[0].trim(), 16);
			if (size == 0) {
				return body.toByteArray();
			}
			body.write(chunked, lineEnd + 2, size);
			pos = lineEnd + 2 + size + 2;
		}
	}

	private static int indexOf(byte[] data, byte[] pattern, int from) {
		outer:
		for (int i = from; i <= data.length - pattern.length; i++) {
			for (int j = 0; j < pattern.length; j++) {
				if (data[i + j] != pattern[j]) {
					continue outer;
				}
			}
			return i;
		}
		return -1;
	}

	/** multipart 파트 하나 — 머리(빈 줄까지)와 내용. */
	private record Part(byte[] header, byte[] content) {
	}

	/** 응답의 상태와 본문(sp-docs/api-contract.md §7 의 봉투). 본문이 청크로 오면 풀어 둔다. */
	private record Response(int status, String body) {

		static Response of(byte[] raw) {
			int headEnd = indexOf(raw, HEAD_END, 0);
			if (headEnd < 0) {
				throw new IllegalStateException("응답의 머리가 끝나지 않았다 — 받은 바이트 " + raw.length);
			}
			String[] lines = new String(raw, 0, headEnd, StandardCharsets.ISO_8859_1).split("\r\n");
			int status = Integer.parseInt(lines[0].split(" ")[1]);
			boolean chunked = Arrays.stream(lines)
					.skip(1)
					.map(line -> line.toLowerCase(Locale.ROOT))
					.anyMatch(line -> line.startsWith("transfer-encoding:") && line.contains("chunked"));
			byte[] body = Arrays.copyOfRange(raw, headEnd + HEAD_END.length, raw.length);
			return new Response(status, new String(chunked ? 청크를_푼다(body) : body, StandardCharsets.UTF_8));
		}

		JsonNode json() throws IOException {
			return JSON.readTree(this.body);
		}

	}

}
