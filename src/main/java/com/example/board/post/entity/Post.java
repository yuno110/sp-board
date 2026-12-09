package com.example.board.post.entity;

import com.example.board.global.common.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;

/**
 * 게시글. 정본: sp-docs/domain-model.md §4.1.
 *
 * <p><b>{@code writerId} 는 논리 참조다.</b> {@code sp_auth.account.id} 를 가리키지만 스키마
 * 경계를 넘으므로 FK 를 두지 않는다 (sp-docs/requirements/board.md §3 규칙 4,
 * sp-docs/architecture.md §5).
 *
 * <p><b>{@code writerNickname} 은 작성 시점 스냅샷이다.</b> 닉네임은 member-service 소유
 * 데이터라 조인할 수 없다. {@code writerId} 는 검증된 JWT 의 {@code sub} 에서,
 * {@code writerNickname} 은 member 의 내부 API 응답에서 온다 (§3). <b>수정 시 스냅샷을
 * 갱신하지 않는다</b> — {@link #update(String, String)} 가 둘을 건드리지 않는 이유다 (§3 규칙 7).
 *
 * <p>컬럼 폭에 여유가 없다. {@code title} 은 입력 규칙이 1~200자인데 컬럼이 200 이다
 * (sp-docs/requirements/board.md §4). {@code ddl-auto: validate} 는 폭을 보지 않으므로
 * {@code PostRepositoryTest} 가 {@code information_schema} 의 실제 폭과 대조한다
 * (sp-docs/tech-stack.md §5.2).
 *
 * <p>{@code @Setter}·{@code @Data} 를 두지 않는다. 상태 변경은 아래 도메인 메서드로만 한다
 * (sp-docs/conventions.md §2).
 *
 * <p><b>{@code likeCount}·{@code attachmentCount} 를 바꾸는 엔티티 메서드를 두지 않는다</b>
 * (sp-docs/domain-model.md §6). 두 집계는 {@code PostRepository} 의 좁은 UPDATE 로만 바뀐다.
 * 1차 집계의 엔티티 메서드가 남아 있는 이유는 B-03 의 요구이고 각 메서드의 주석에 있다 — 그
 * 이유가 새 집계에는 없다 (sp-docs/plan/phase2-board.md B-14).
 *
 * <p><b>{@code @DynamicUpdate} — 더티 체킹의 UPDATE 는 바뀐 컬럼만 싣는다</b>
 * (sp-docs/domain-model.md §6 의 규칙 「엔티티 갱신이 집계 컬럼을 싣지 않는다」,
 * sp-docs/plan/phase2-board.md B-18). B-18 때 글 수정·삭제는 이 엔티티를 바꿔 더티 체킹으로 저장했고,
 * 이 설정이 없으면 그 UPDATE 가 모든 컬럼을 실었다 — B-18 이 고치기 전에 잰 수정·삭제의 문장이
 * {@code update post set attachment_count=?,category=?,comment_count=?,content=?,deleted=?,
 * like_count=?,title=?,updated_at=?,view_count=?,writer_id=?,writer_nickname=? where id=?} 였다.
 * 그 문장이 트랜잭션이 읽은 집계를 다시 써서, 읽기와 쓰기 사이에 다른 트랜잭션이 커밋한 좁은
 * UPDATE 의 증감을 지웠다 — {@code PostServiceTest} 의 B-18 끼워넣기에서 수정과 삭제 모두, 증가를
 * 끼우면 집계 넷 모두 1 이어야 할 값이 0 으로, 감소를 끼우면 감소 문장이 있는 셋 모두 0 이어야 할
 * 값이 1 로 남았다 (B-18 실측).
 *
 * <p><b>2026-12-09 B-40 부터 글 수정·삭제는 이 엔티티를 더티 체킹으로 저장하지 않는다</b> — 쓰기는
 * {@code PostRepository} 의 조건부 UPDATE({@code updateIfActive}·{@code softDeleteIfActive})이고 그 문장들도
 * 집계를 싣지 않는다 (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름). 바뀐 컬럼만 싣는 더티 체킹의 UPDATE 도
 * {@code where} 에 {@code id} 만 걸어 판정 뒤에 지워진 글에 썼다 ({@link #update(String, String)}·
 * {@link #softDelete()} 의 주석). 이 설정은 위 규칙의 수단으로 남는다 — 관리 상태의 이 엔티티를 바꿔 저장하는
 * 경로가 다시 생겨도 그 UPDATE 가 집계를 싣지 않는다.
 *
 * <p><b>집계 컬럼을 갱신 대상에서 빼는 매핑({@code @Column(updatable = false)})은 택하지
 * 않았다.</b> 엔티티 메서드({@link #increaseViewCount()}·{@link #increaseCommentCount()}·
 * {@link #decreaseCommentCount()})의 변경도 저장되지 않게 되어, B-03 의 검증표가 요구하는
 * {@code increaseViewCount()} 2회·{@code increaseCommentCount()} 3회 후 {@code decrease} 1회의
 * 결과가 컬럼에 남지 않는다. 이 설정 없이 네 집계 필드에 그 매핑을 걸고 전체 테스트(그때
 * 378 개)를 돌려 다섯이 빨개졌다 — 그 두 행의 {@code PostRepositoryTest} 와, 엔티티 메서드로
 * 집계를 준비하는 픽스처를 쓰는 셋이다 (B-18 실측). B-18 계획이 「B-03 의 완료 기준을 깨는
 * 수단이면 멈춘다」 의 예로 든 수단이다 (sp-docs/plan/phase1.md §2.6 의 2번). 바뀐 컬럼만 싣는
 * 설정은 그 메서드의 변경을 그대로 싣는다.
 */
@Getter
@Entity
@Table(name = "post")
@DynamicUpdate
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Post extends BaseTimeEntity {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(nullable = false)
	private Long writerId;

	@Column(length = 30, nullable = false)
	private String writerNickname;

	@Column(length = 200, nullable = false)
	private String title;

	/**
	 * 본문. 입력 규칙은 1~10,000자다 (sp-docs/requirements/board.md §4).
	 *
	 * <p>{@code TEXT} 는 65,535 <b>바이트</b>이고 10,000자는 utf8mb4 최악 4바이트로도
	 * 40,000바이트이므로 들어간다. 그래서 폭 비교의 대상이 아니다
	 * (sp-docs/domain-model.md §4.2).
	 */
	@Column(nullable = false, columnDefinition = "TEXT")
	private String content;

	/**
	 * 카테고리 (sp-docs/requirements/board.md §8). 컬럼은 {@code VARCHAR(20)} 이다
	 * (sp-docs/domain-model.md §4.1). {@code ddl-auto: validate} 는 폭을 보지 않으므로
	 * {@code PostRepositoryTest} 가 {@code information_schema} 의 실제 폭과 대조한다.
	 */
	@Enumerated(EnumType.STRING)
	@Column(length = 20, nullable = false)
	private PostCategory category;

	/**
	 * 조회수. <b>상세 조회의 증가는 {@code PostRepository.increaseViewCount} 의 좁은 UPDATE 가
	 * 한다</b> ({@code view_count = view_count + 1}, sp-docs/plan/phase1.md §6 B-11).
	 */
	@Column(nullable = false)
	private long viewCount;

	/**
	 * 목록 N+1 방지용 비정규화. <b>음수가 되지 않는다</b> (sp-docs/domain-model.md §5,
	 * sp-docs/requirements/board.md §5 규칙 4).
	 *
	 * <p><b>댓글 작성·삭제의 갱신은 {@code PostRepository} 의 좁은 UPDATE 가 한다</b>
	 * ({@code comment_count = comment_count ± 1}, sp-docs/plan/phase1.md §6 B-10). 음수
	 * 방지도 그 문장의 {@code where} 절에 있다.
	 */
	@Column(nullable = false)
	private int commentCount;

	/**
	 * {@code post_like} 행 수의 비정규화 (sp-docs/domain-model.md §4.1·§4.4).
	 *
	 * <p><b>{@code PostRepository} 의 좁은 UPDATE 로만 바뀐다</b>
	 * ({@code like_count = like_count ± 1}, sp-docs/domain-model.md §6.1). 이 필드를 바꾸는 엔티티
	 * 메서드가 없는 것이 그 규칙이다.
	 */
	@Column(nullable = false)
	private int likeCount;

	/**
	 * 활성 {@code attachment} 수의 비정규화. 개수 상한의 원자적 판정에 쓴다
	 * (sp-docs/domain-model.md §4.1·§6.2).
	 *
	 * <p><b>{@code PostRepository} 의 좁은 UPDATE 로만 바뀐다</b> — {@link #likeCount} 와 같다.
	 */
	@Column(nullable = false)
	private int attachmentCount;

	@Column(nullable = false)
	private boolean deleted;

	/**
	 * {@code category} 를 생략하면({@code null}) {@link PostCategory#FREE} 다
	 * (sp-docs/requirements/board.md §8 의 작성 규칙).
	 */
	@Builder
	private Post(Long writerId, String writerNickname, String title, String content,
			PostCategory category) {
		this.writerId = writerId;
		this.writerNickname = writerNickname;
		this.title = title;
		this.content = content;
		this.category = category == null ? PostCategory.FREE : category;
		this.viewCount = 0L;
		this.commentCount = 0;
		this.likeCount = 0;
		this.attachmentCount = 0;
		this.deleted = false;
	}

	/**
	 * 메모리 안의 제목·내용 변경. <b>{@code writerId}·{@code writerNickname} 은 건드리지 않는다.</b>
	 *
	 * <p>수정 시 작성자 스냅샷을 갱신하면 작성 당시 표시가 사라진다. 그래서 수정 경로는
	 * member-service 를 호출하지 않는다 (sp-docs/requirements/board.md §3 규칙 7).
	 *
	 * <p><b>글 수정 경로는 이 메서드의 변경을 더티 체킹으로 저장하지 않는다</b> — 저장은
	 * {@code PostRepository.updateIfActive} 의 조건부 UPDATE 가 한다 (sp-docs/plan/phase2-board.md B-40). 수정 경로는
	 * 그 문장이 영속성 컨텍스트를 비운 뒤, 떼어 낸 사본에 이 메서드와 {@link #changeCategory} 로 새 값을 얹어 응답만
	 * 만든다. 관리 상태의 엔티티에 부르면 더티 체킹이 {@code where id = ?} 로만 거는 UPDATE 가 하나 더 나간다 — 그
	 * 조건부 UPDATE 뒤에 부르면 커밋 때 나가고(그 문장이 1 행이었으면 그 행의 락을 쥔 채라 지운 글에 쓰지는 않을
	 * 것이다 — 추론), 앞에서 부르면 그 문장 직전의 자동 flush 때 먼저 나가 경합에서는 그 문장이 0 행이라 404 와 함께
	 * 되돌아간다 (2026-12-09 {@code D-54} 가 쟀다). 어느 쪽이든 응답과 끝 상태로는 보이지 않고 {@code PostServiceTest}
	 * 의 B-40 중첩 클래스의 ⑥ 이 그 문장을 본다. 조건부 UPDATE 없이 이 메서드의 더티 체킹으로 저장하면 판정 뒤 쓰기
	 * 전에 지워진 글에 쓴다 — B-40 이 고치기 전의 코드에서
	 * 판정 뒤 쓰기 전에 그 글을 지우자 수정이 200 이었다 ({@code PostServiceTest} 의 B-40 중첩 클래스. 지운 글의
	 * 제목·내용이 바뀐 것은 2026-12-09 {@code D-54} 가 쟀다). <b>수정 경로를 이 메서드의 더티 체킹으로 되돌리면 그
	 * 결함이 돌아온다.</b>
	 *
	 * <p>메서드는 B-03 의 도메인 메서드 표에 있다 (sp-docs/plan/phase1.md §6 B-03) — {@link #softDelete()} 가 남아
	 * 있는 이유와 같다.
	 */
	public void update(String title, String content) {
		this.title = title;
		this.content = content;
	}

	/**
	 * 메모리 안의 카테고리 변경. <b>생략하면({@code null}) 지금 값을 유지한다</b>
	 * (sp-docs/requirements/board.md §8 의 수정 규칙).
	 *
	 * <p>{@link #update(String, String)} 와 따로 둔다 — 그 메서드의 모양은 B-03 의 도메인 메서드
	 * 표가 요구한다 (sp-docs/plan/phase2-board.md B-14). 공지 권한(403 {@code P003})의 판정은
	 * 서비스가 하고, 이 메서드는 판정하지 않는다.
	 *
	 * <p><b>글 수정 경로는 이 메서드의 변경을 저장하지 않는다</b> — {@link #update(String, String)} 와 같이 떼어 낸
	 * 사본에 불러 응답만 만든다 (sp-docs/plan/phase2-board.md B-40). <b>생략의 규칙은 두 곳에 있다</b> — 저장 값은
	 * {@code PostRepository.updateIfActive} 의 {@code coalesce} 가 쓰는 때의 값으로 지키고, 이 메서드는 같은 규칙을
	 * 응답의 사본에 집행한다. 두 곳의 규칙은 같아야 한다. 저장 값을 판정이 읽은 이 사본의 값으로 채우면 그 사이에
	 * 커밋된 다른 수정의 카테고리를 되돌린다 (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름) — 그래서 생략한 수정의
	 * 응답은 판정이 읽은 카테고리를 싣는다.
	 *
	 * <p>메서드는 B-14 의 표(「{@code Post} 의 카테고리 바꾸기」)에 있다 (sp-docs/plan/phase2-board.md B-14).
	 */
	public void changeCategory(PostCategory category) {
		if (category != null) {
			this.category = category;
		}
	}

	/**
	 * 메모리 안의 논리 삭제. 행을 남긴다.
	 *
	 * <p><b>글 삭제 경로는 이 메서드를 쓰지 않는다</b> — 전환은 {@code PostRepository.softDeleteIfActive} 의 조건부
	 * UPDATE 가 하고, 하위 댓글의 연쇄는 그것이 1 행일 때 서비스가 낸다 (sp-docs/plan/phase2-board.md B-40). 이
	 * 메서드는 조건 없이 {@code deleted} 를 바꾸고 더티 체킹이 {@code where id = ?} 로만 저장하므로, 같은 글을 지우는
	 * 두 요청이 모두 지워지지 않은 글로 읽으면 둘 다 성공한다 — B-40 이 고치기 전의 코드에서 판정 뒤 쓰기 전에 다른
	 * 요청이 그 글을 지우자 나중 쪽도 204 였고 연쇄의 문장을 다시 낸 결함이다 ({@code PostServiceTest} 의 B-40 중첩
	 * 클래스, 2026-12-09 {@code D-54}). <b>삭제 경로를 이 메서드로 되돌리면 그 결함이 돌아온다.</b>
	 *
	 * <p><b>그래도 메서드가 남아 있는 이유는 B-03 이다.</b> B-03 의 도메인 메서드 표가 이 메서드를 담고, 완료 기준이
	 * 그 표의 메서드가 모두 구현되어 있기를 요구한다 (sp-docs/plan/phase1.md §6 B-03) — {@link #increaseCommentCount()}
	 * 가 남아 있는 이유와 같다.
	 */
	public void softDelete() {
		this.deleted = true;
	}

	/**
	 * 메모리 안의 조회수 증가.
	 *
	 * <p><b>상세 조회 경로는 이 메서드를 쓰지 않는다</b> — 조회수 증가는
	 * {@code PostRepository.increaseViewCount} 의 좁은 UPDATE 가 한다
	 * (sp-docs/plan/phase1.md §6 B-11). 관리 엔티티를 메모리에서 올리면 그 트랜잭션이 읽은
	 * 조회수에 1 을 더한 값을 쓰므로, 동시 조회가 같은 값을 읽으면 하나가 소실된다. <b>조회수
	 * 증가를 이 메서드로 바꾸면 그 결함이 돌아온다</b> — 상세 조회를 이 메서드로 되돌리고 전체
	 * 테스트(그때 378 개)를 돌려 {@code PostServiceTest} 의 동시 조회 테스트 하나만 빨개졌다
	 * (B-18 실측).
	 *
	 * <p>B-11 이 고친 결함에는 하나가 더 있었다 — 더티 체킹의 UPDATE 가 변경되지 않은 컬럼까지
	 * 실어 그 트랜잭션이 읽은 {@code comment_count} 를 다시 썼다. 그쪽은 B-18 뒤로 클래스의
	 * {@code @DynamicUpdate} 가 막는다. 그래서 위 변이에서 B-11 의 끼워넣기 테스트는 녹색이었다.
	 *
	 * <p><b>그래도 메서드가 남아 있는 이유는 B-03 이다</b> —
	 * {@link #increaseCommentCount()} 와 같다. B-03 의 도메인 메서드 표와 완료 기준이 이
	 * 메서드를 요구하고, 리포지터리 테스트가 두 번 불러 2 가 되는 것을 본다
	 * (sp-docs/plan/phase1.md §6 B-03).
	 */
	public void increaseViewCount() {
		this.viewCount++;
	}

	/**
	 * 메모리 안의 댓글 수 증가.
	 *
	 * <p><b>댓글 작성 경로는 이 메서드를 쓰지 않는다</b> — 집계 동기화는
	 * {@code PostRepository.increaseCommentCount} 의 좁은 UPDATE 가 한다
	 * (sp-docs/plan/phase1.md §6 B-10). 관리 엔티티를 메모리에서 올리면 그 트랜잭션이 읽은 값에
	 * 1 을 더한 값을 쓰므로 <b>동시 커밋에서 증가가 소실된다</b> (sp-docs/nfr.md §1 의 I-03
	 * 실측). 집계를 이 메서드로 바꾸면 그 결함이 돌아온다 — 댓글 작성을 이 메서드로 되돌리고 전체
	 * 테스트(그때 378 개)를 돌려 {@code CommentServiceTest} 의 동시 작성 테스트 하나만
	 * 빨개졌다 (B-18 실측). I-03 이 본 UPDATE 는 변경되지 않은 컬럼까지 실었지만
	 * (sp-docs/plan/phase1.md §6 B-10), 이 소실은 그것과 무관하다 — B-18 뒤로 클래스의
	 * {@code @DynamicUpdate} 가 바뀐 컬럼만 싣게 했어도 남는다.
	 *
	 * <p><b>그래도 메서드가 남아 있는 이유는 B-03 이다.</b> B-03 의 완료 기준이 "위 표의
	 * 도메인 메서드 6개가 모두 구현되어 있다" 와 "{@code decreaseCommentCount()} 가 0 에서
	 * 호출돼도 음수가 되지 않는다" 를 요구하고 그 표가 이 둘을 담는다
	 * (sp-docs/plan/phase1.md §6 B-03). B-10 은 <b>갱신 수단</b>을 대체하라고 했고 B-03 의
	 * 완료 기준이 깨지지 않는지 확인하라고 했다 — 지우려면 B-03 의 완료 기준과 검증표를
	 * 먼저 고쳐야 한다.
	 */
	public void increaseCommentCount() {
		this.commentCount++;
	}

	/**
	 * 메모리 안의 댓글 수 감소. <b>0 에서 호출돼도 0 을 유지한다.</b>
	 *
	 * <p>{@code comment_count} 는 음수가 될 수 없다 (sp-docs/domain-model.md §5,
	 * sp-docs/requirements/board.md §5 규칙 4).
	 *
	 * <p><b>댓글 삭제 경로는 이 메서드를 쓰지 않는다</b> —
	 * {@link #increaseCommentCount()} 와 같은 이유다. 그 경로의 음수 방지는
	 * {@code PostRepository.decreaseCommentCount} 의 {@code where} 절에 있다.
	 */
	public void decreaseCommentCount() {
		if (this.commentCount > 0) {
			this.commentCount--;
		}
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof Post other)) {
			return false;
		}
		return this.id != null && this.id.equals(other.id);
	}

	@Override
	public int hashCode() {
		return Objects.hashCode(this.id);
	}

}
