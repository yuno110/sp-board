package com.example.board.post.repository;

import com.example.board.post.entity.Post;
import com.example.board.post.entity.PostCategory;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 게시글 리포지터리.
 *
 * <p>동적 검색(QueryDSL)은 {@code PostQueryRepository} 가 맡는다 — B-06 의 산출물이다
 * (sp-docs/plan/phase1.md §2.2).
 *
 * <p><b>{@code comment_count} 갱신이 여기 있다</b> (sp-docs/domain-model.md §5). 갱신하는 쪽은
 * 댓글 작성·삭제이지만 문장이 바꾸는 테이블은 {@code post} 다 — "{@code comment_count} 는
 * 어디서 바뀌는가" 를 이 인터페이스에서 찾을 수 있어야 한다.
 *
 * <p><b>{@code view_count} 증가도 여기 있다</b> (sp-docs/plan/phase1.md §6 B-11). 집계와 같은
 * 이유다 — 관리 엔티티를 메모리에서 올리면 그 트랜잭션이 읽은 값에 더한 값을 쓰므로 동시
 * 커밋에서 증가가 소실된다. B-11 이 잰 그 UPDATE 는 변경되지 않은 컬럼까지 실어 다른 컬럼도
 * 덮어썼다 — 그쪽은 B-18 뒤로 {@code Post} 의 {@code @DynamicUpdate} 가 막는다.
 *
 * <p><b>{@code like_count}·{@code attachment_count} 의 좁은 UPDATE 도 여기 있다</b>
 * (sp-docs/domain-model.md §6, sp-docs/conventions.md §1.3). 근거 행은 {@code post_like}·
 * {@code attachment} 지만 문장이 바꾸는 테이블은 {@code post} 다 — {@code comment_count} 와 같은
 * 이유다.
 */
public interface PostRepository extends JpaRepository<Post, Long> {

	/**
	 * 삭제되지 않은 게시글 한 건.
	 *
	 * <p>삭제된 게시글은 목록·상세에서 제외한다 (sp-docs/requirements/board.md §5 규칙 1).
	 * 그 판정을 {@link com.example.board.post.support.PostReader} 한 곳에 모으기 위해
	 * {@code deleted = false} 를 쿼리에 둔다.
	 *
	 * <p><b>글 수정·삭제에서는 사전 확인이다 — 잠그지 않는 읽기다.</b> 404·403 판정과 순차의 거부는 이 확인에서 쓰기
	 * 전에 난다. 확인 뒤 쓰기 전에 그 글이 지워지는 경합은 쓰는 문장이 다시 본다 — 수정은 {@link #updateIfActive},
	 * 삭제는 {@link #softDeleteIfActive} 의 {@code deleted = false} 조건이고, 둘 다 0 행이면 부르는 쪽이 404
	 * {@code P001} 을 던진다 (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름, sp-docs/plan/phase2-board.md B-40).
	 */
	Optional<Post> findByIdAndDeletedFalse(Long id);

	/**
	 * 삭제되지 않은 게시글이 있는가. 엔티티를 읽지 않는 404 판정이다 — 부르는 쪽은
	 * {@link com.example.board.post.support.PostReader#requireActive} 다.
	 *
	 * <p>조건은 {@link #findByIdAndDeletedFalse} 와 같다 (sp-docs/requirements/board.md §5 규칙 1).
	 */
	boolean existsByIdAndDeletedFalse(Long id);

	/**
	 * 지워지지 않은 글 한 건의 제목·내용·카테고리를 고친다. 영향받은 행 수를 돌려준다 — 글이 지워졌으면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/domain-model.md §6 의 글 수정·삭제 흐름의 {@code PUT} 1) 그대로다
	 * (sp-docs/plan/phase2-board.md B-40). <b>지워지지 않았는지의 판정과 쓰기가 한 문장이다</b>
	 * ({@code deleted = false} 조건) — 댓글 수정의 {@code CommentRepository.updateContentIfActive} 와 같은 꼴이다.
	 * 확인하는 행과 쓰는 행이 같아서 그렇게 둘 수 있다. 수정의 404·403 판정({@link #findByIdAndDeletedFalse})은
	 * 잠그지 않는 읽기라 판정 뒤 쓰기 전에 그 글이 지워질 수 있다. 그래서 이 문장의 영향 행 수가 최종 판정이고,
	 * 0 행이면 부르는 쪽이 404 {@code P001} 을 던진다 — 쓴 것이 없다 (sp-docs/requirements/board.md §5 규칙 11).
	 *
	 * <p><b>엔티티의 {@code update}·{@code changeCategory} 를 더티 체킹에 맡기지 않는다.</b> {@code Post} 의
	 * {@code @DynamicUpdate} 로 그 UPDATE 는 바뀐 컬럼만 싣지만 {@code where} 에 {@code id} 만 걸어, 판정 뒤에 지워진
	 * 글에 쓴다 — B-40 이 고치기 전의 코드에서 판정 뒤 쓰기 전에 그 글을 지우자 수정이 200 이었다
	 * ({@code PostServiceTest} 의 B-40 중첩 클래스. 지운 글의 제목·내용이 바뀐 것은 2026-12-09 {@code D-54} 가 쟀다).
	 *
	 * <p><b>생략한 카테고리({@code null})는 {@code coalesce} 가 지킨다</b> — 생략하면 이 문장이 쓰는 때의 그 행의 값을
	 * 다시 쓴다. 판정이 읽은 값으로 채우지 않는다 — 채우면 판정과 이 문장 사이에 커밋된 다른 수정의 카테고리를
	 * 되돌린다 (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름). 그 수정이 쓰고 커밋하기 전에 이 문장이 나가면 H2
	 * 에서는 그 커밋을 기다린 뒤의 값을 지켰다 ({@code PostServiceTest} 의 B-40 중첩 클래스의 ⑦ — 실 MySQL 은 재지
	 * 않았다). 생략 여부로 가른 두 문장 대신 이 꼴을 고른 까닭은 문장이 하나라 부르는 쪽에 가지가 없어서다. 부르는
	 * 쪽은 응답을 만들 때 같은 규칙을 {@code Post.changeCategory} 로 떼어 낸 사본에 집행한다 — 두 곳의 규칙은 같아야
	 * 한다.
	 *
	 * <p><b>{@code updated_at} 을 이 문장이 싣는다</b> — 벌크 UPDATE 는 감사 리스너를 지나지 않는다. 값은 부르는 쪽이
	 * 감사가 쓰는 시각 제공자에서 받아 넘긴다 (sp-docs/domain-model.md §1.1). 같은 내용으로 고쳐도 이 문장이 나가
	 * {@code updated_at} 이 바뀐다 — B-40 전의 더티 체킹은 바뀐 것이 없으면 UPDATE 를 내지 않았다.
	 *
	 * <p><b>{@code clearAutomatically} 를 켠다.</b> 부르는 쪽은 판정에서 읽은 그 글에 새 제목·내용·카테고리를 얹어
	 * 응답을 만든다. 그 엔티티가 이 문장 뒤에 관리 상태로 남아 있으면 얹은 값이 커밋 때 더티 체킹의 조건 없는
	 * UPDATE({@code update post set content=?,title=?,updated_at=? where id=?})로 하나 더 나간다 (D-54 가 쟀다). 비우면
	 * 그 엔티티는 떼어 낸 사본이 되어 저장되지 않는다.
	 *
	 * <p>{@code flushAutomatically} 는 켜지 않는다. 부르는 쪽이 이 문장 앞에 쓰기 대기 중인 엔티티 변경을 두지 않는다는
	 * 전제다 — 판정은 읽기뿐이다. 그 전제가 깨지면 이 설정으로는 막지 못한다 — {@code post} 의 대기 변경은 이 문장
	 * 앞에 Hibernate 의 자동 flush 로 조건 없는 UPDATE 가 되어 먼저 나간다 (D-54 가 쟀다 — 경합에서는 이 문장이 0 행이라
	 * 그 UPDATE 가 되돌아가 응답과 끝 상태로는 보이지 않는다). 그래서 이 문장 앞에서 관리 상태의 글을 건드리지 않는다.
	 */
	@Modifying(clearAutomatically = true)
	@Query("update Post p set p.title = :title, p.content = :content, "
			+ "p.category = coalesce(:category, p.category), p.updatedAt = :updatedAt "
			+ "where p.id = :id and p.deleted = false")
	int updateIfActive(@Param("id") Long id, @Param("title") String title, @Param("content") String content,
			@Param("category") PostCategory category, @Param("updatedAt") LocalDateTime updatedAt);

	/**
	 * 지워지지 않은 글 한 건을 논리 삭제한다. 영향받은 행 수를 돌려준다 — 이미 지워졌으면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/domain-model.md §6 의 글 수정·삭제 흐름의 {@code DELETE} 1) 그대로다
	 * (sp-docs/plan/phase2-board.md B-40). <b>지워지지 않았는지의 판정과 전환이 한 문장이다</b> — 댓글 삭제의
	 * {@code CommentRepository.softDeleteIfActive} 와 같은 꼴이다. 삭제의 판정({@link #findByIdAndDeletedFalse})은
	 * 잠그지 않는 읽기라 같은 글을 지우는 두 요청이 모두 지워지지 않은 글로 읽을 수 있다. 그래서 이 문장의 영향 행
	 * 수가 최종 판정이고, 0 행이면 부르는 쪽이 404 {@code P001} 을 던지고 하위 댓글의 연쇄
	 * ({@code CommentRepository.softDeleteByPostId})를 내지 않는다 — 연쇄는 그 글을 지운 요청에서 한 번만 돈다
	 * (sp-docs/requirements/board.md §5 규칙 11).
	 *
	 * <p><b>엔티티의 {@code softDelete()} 로 바꿔 더티 체킹에 맡기지 않는다.</b> 그 UPDATE 는 {@code where} 에
	 * {@code id} 만 건다 — B-40 이 고치기 전의 코드에서 판정 뒤 쓰기 전에 다른 요청이 같은 글을 지우자 나중 쪽도
	 * 204 였다 ({@code PostServiceTest} 의 B-40 중첩 클래스. 나중 쪽도 연쇄의 문장을 다시 낸 것은 2026-12-09
	 * {@code D-54} 가 쟀다).
	 *
	 * <p><b>{@code updated_at} 을 이 문장이 싣는다</b> — 벌크 UPDATE 는 감사 리스너를 지나지 않는다. B-40 전의 삭제가
	 * 더티 체킹으로 {@code updated_at} 을 바꾸던 것을 지킨다 (sp-docs/domain-model.md §6 의 글 수정·삭제 흐름). 값은
	 * 부르는 쪽이 감사가 쓰는 시각 제공자에서 받아 넘긴다 (§1.1). 하위 댓글의 연쇄와 댓글 삭제의 전환은
	 * {@code updated_at} 을 바꾸지 않는다 — 그 차이를 맞추는 것은 이 문장 밖이다.
	 *
	 * <p><b>{@code clearAutomatically} 를 켠다</b> — {@link #updateIfActive} 와 꼴을 맞춘다. 삭제는 판정에서 읽은 글을
	 * 이 문장 뒤에 바꾸지도 다시 읽지도 않으므로 켜든 끄든 쓰기가 같다 — D-54 의 시험판은 끈 꼴이었고 그 리뷰가 켠
	 * 꼴로 쟀다(문장·연쇄·경합 결과가 같았다). {@code flushAutomatically} 를 켜지 않는 까닭은 {@link #updateIfActive}
	 * 와 같다.
	 */
	@Modifying(clearAutomatically = true)
	@Query("update Post p set p.deleted = true, p.updatedAt = :updatedAt where p.id = :id and p.deleted = false")
	int softDeleteIfActive(@Param("id") Long id, @Param("updatedAt") LocalDateTime updatedAt);

	/**
	 * {@code comment_count} 를 1 올린다. 영향받은 행 수를 돌려준다 — 글이 없거나 지워졌으면 0 행이다.
	 *
	 * <p><b>글의 {@code deleted = false} 가 조건이다</b> — sp-docs/domain-model.md §6 의 작성 흐름 1) 이고,
	 * §6.1·§6.2 의 증가 문장({@link #increaseLikeCount}·{@link #increaseAttachmentCount})과 같은 모양이다.
	 * 부르는 쪽(댓글·답글 작성)은 이 문장 앞에서 글을 잠그지 않고 확인하므로 그 확인 뒤 커밋 전에 글이
	 * 지워질 수 있다. <b>0 행이면 그 경우이고 부르는 쪽이 404 {@code P001} 을 던진다</b> — 쓴 것이 없다
	 * (sp-docs/requirements/board.md §12). 이 조건이 없던 문장은 그 삭제를 알아챌 자리가 없어 지워진 글
	 * 아래에 활성 댓글이 생겼다 (2026-11-17 B-22 와 2026-12-08 {@code D-48} 이 사본의 H2 에서 쟀다). 1 행이면
	 * {@code post} 행의 배타 락을 쥔다 (sp-docs/domain-model.md §6).
	 *
	 * <p><b>좁은 UPDATE 다 — {@code comment_count} 한 컬럼만 싣는다</b>
	 * (sp-docs/plan/phase1.md §6 B-10). 엔티티를 읽어 메모리에서 올리면 그 트랜잭션이 읽은 값에
	 * 1 을 더한 값을 쓰므로 <b>동시 커밋에서 증가가 소실된다</b> — 아무 오류 없이 틀린 수가
	 * 남는다 (sp-docs/nfr.md §1 의 I-03 실측,
	 * sp-docs/AGENTS.md 불변식 9). 소실은 DB 가 아니라 애플리케이션에서 일어나므로 이 문장이
	 * 고치는 지점이다: 더할 대상을 트랜잭션이 읽은 값이 아니라 <b>DB 의 현재 값</b>으로 둔다.
	 *
	 * <p>{@code clearAutomatically} 를 켜지 않는다. 부르는 쪽이 이 문장 다음에 {@code post}
	 * 엔티티의 필드를 다시 읽지 않으므로 <b>켜든 끄든 무해하고</b>, 그래서 <b>이 설정을
	 * 관측하는 단언이 없다.</b> 끄는 쪽을 택한 이유는 그쪽이 엔티티를 영속성 컨텍스트에
	 * <b>깨끗한 상태로 남기는 것</b>뿐이다 — 끄고 남는 것은 그 트랜잭션의 {@code post} 가
	 * 낡은 {@code commentCount} 를 들고 있는 것이고, 그 값을 다시 읽지 않으므로 틀린 수가
	 * 밖으로 나가지 않는다.
	 *
	 * <p><b>발행된 {@code update post} 가 정확히 하나인지를 보는 단언이 막는 것은 이 설정이
	 * 아니라 더티 엔티티다</b> (sp-docs/plan/phase1.md §6 B-10). 이 문장을 그대로 두고
	 * 엔티티의 집계 메서드를 함께 부르면 더티 체킹의 UPDATE 가 한 문장 더 붙어 그 트랜잭션이
	 * 읽은 값으로 계산한 {@code comment_count} 를 쓴다 — 그 단언이 보는 것은 그것이다.
	 *
	 * <p>{@code flushAutomatically} 는 켠다. 호출 시점에 쓰기 대기 중인 변경이 있으면 그것을 먼저
	 * 내보내 SQL 순서를 프로그램 순서와 맞춘다 — {@code softDeleteByPostId} 와 같은 이유다.
	 * <b>B-17 시점에 이 문장과 {@link #decreaseCommentCount} 를 부르는 쪽(댓글 작성·삭제)은 그것을
	 * 트랜잭션의 첫 쓰기로 부른다</b> — 작성은 INSERT 보다, 삭제는 댓글의 조건부 전환보다 먼저다
	 * (sp-docs/plan/phase2-board.md B-17). 그래서 그 호출들에는 내보낼 것이 없다 — B-17 이 두
	 * 문장에서 이 설정을 빼고 전체 테스트를 돌려 모두 통과했고, 그 시점의 스위트에는 이 설정을
	 * 관측하는 단언이 없다. 1차의 삭제는 엔티티의 {@code deleted} 를 바꾼 뒤 감소를 불러 이 설정이
	 * 그 변경을 먼저 내보냈다 — 발행 순서가 댓글 행 → {@code post} 였던 이유이고, B-17 이 순서를
	 * {@code post} 먼저로 뒤집으며 그 대기 중인 변경이 없어졌다. 켜 두는 것은 부르는 쪽이 이 문장
	 * 앞에 엔티티 쓰기를 두게 될 때 그 쓰기가 이 문장 뒤로 밀려 발행 순서가 프로그램 순서와
	 * 어긋나지 않게 하려는 것이다.
	 */
	@Modifying(flushAutomatically = true)
	@Query("update Post p set p.commentCount = p.commentCount + 1 where p.id = :id and p.deleted = false")
	int increaseCommentCount(@Param("id") Long id);

	/**
	 * {@code comment_count} 를 1 내린다. 영향받은 행 수를 돌려준다 — 이미 0 이면 0 행이다.
	 *
	 * <p><b>음수 방지가 {@code where} 절에 있다</b> ({@code p.commentCount > 0},
	 * sp-docs/requirements/board.md §5 규칙 4, sp-docs/domain-model.md §5). 좁은 UPDATE 는
	 * 엔티티를 지나지 않으므로 가드를 엔티티 메서드에 두면 지나가지 않는다. 조건을 문장에 두면
	 * <b>판정과 차감이 한 문장이어서</b> 그 사이에 다른 트랜잭션이 끼어들 자리도 없다.
	 *
	 * <p>글의 {@code deleted} 조건은 두지 않는다 — sp-docs/plan/phase2-board.md B-17 의 1) 이 1차 문장
	 * 그대로다. 나머지 — 좁은 UPDATE 인 까닭과 {@code @Modifying} 의 설정 — 는 {@link #increaseCommentCount}
	 * 와 같다.
	 */
	@Modifying(flushAutomatically = true)
	@Query("update Post p set p.commentCount = p.commentCount - 1 "
			+ "where p.id = :id and p.commentCount > 0")
	int decreaseCommentCount(@Param("id") Long id);

	/**
	 * {@code view_count} 를 1 올린다. 영향받은 행 수를 돌려준다 — 글이 없거나 지워졌으면 0 행이다.
	 *
	 * <p><b>좁은 UPDATE 다 — {@code view_count} 한 컬럼만 싣는다</b>
	 * (sp-docs/plan/phase1.md §6 B-11). 상세 조회가 읽어 둔 엔티티의 조회수를 메모리에서
	 * 올리면 동시 조회 둘이 같은 값을 읽을 때 하나가 소실된다. 더할 대상을 트랜잭션이 읽은 값이
	 * 아니라 <b>DB 의 현재 값</b>으로 두는 것이 이 문장이 고치는 지점이다. B-11 이 잰 그
	 * UPDATE 는 변경되지 않은 컬럼까지 실어 <b>그 트랜잭션이 읽은 {@code comment_count} 도 다시
	 * 썼다</b> — 그쪽은 B-18 뒤로 {@code Post} 의 {@code @DynamicUpdate} 가 막는다.
	 *
	 * <p><b>{@code clearAutomatically} 를 켠다.</b> 이 문장은 엔티티를 지나지 않으므로, 이 문장 앞에
	 * 읽은 글의 사본이 영속성 컨텍스트에 남아 있으면 그 사본은 증가 전 조회수를 들고 있고 비우지 않으면
	 * 뒤의 읽기가 그 사본을 돌려준다. B-11 의 상세 조회는 한 트랜잭션에서 이 문장 앞뒤로 글을 읽어
	 * 응답을 만들었고, 끈 상태에서 응답의 {@code viewCount} 가 증가 전 값이었다
	 * (sp-docs/plan/phase1.md §6 B-11 의 블록인용).
	 *
	 * <p><b>2026-11-16 의 상세 조회(B-21)는 이 설정에 기대지 않는다.</b> 이 문장을 부르는 쪽은 조회수
	 * 판정({@link com.example.board.post.support.ViewCountJudge})이고, 응답은 판정 커밋 뒤의 다른
	 * 트랜잭션에서 읽는다. 요청 동안 열려 있는 영속성 컨텍스트(Open Session In View)는 그 트랜잭션들을
	 * 넘어 남지만 이 문장 앞에 글을 읽는 단계가 없다 — 404 판정은 엔티티를 읽지 않고
	 * ({@link com.example.board.post.support.PostReader#requireActive}) 판정은 글을 읽지 않는다.
	 * 비우기만 끈 변이에서 전체 스위트가 녹색이었다 (B-21 실측). 지금 응답을 지키는 것은 이 문장 앞에
	 * 글을 읽지 않는 순서이고, 이 설정은 그 순서가 깨질 때의 방어다 — <b>이 문장이 나가는 집계된
	 * 조회에서만</b>이다. 404 판정이 엔티티를 읽게 한 변이에서 집계된 조회의 응답은 맞았고, 세지 않은
	 * 재조회의 응답은 판정 사이에 커밋된 증가를 싣지 않았다. 거기에 비우기까지 끈 변이에서는 집계된
	 * 조회의 응답도 증가 전 값이었다 (B-21 실측).
	 *
	 * <p>{@code flushAutomatically} 는 켜지 않는다. 판정은 이 문장 앞에 판정 행을 쓰지만 그 쓰기는 이미
	 * 나갔다 — 조건부 UPDATE 는 벌크 문장이고 INSERT 는 {@code saveAndFlush} 다 (코드 읽기). 켤 이유가
	 * 있는 것은 호출 시점에 쓰기 대기 중인 변경을 들고 있는 경로다 (B-17 전의 댓글 삭제 경로가 그랬다).
	 *
	 * <p><b>글의 {@code deleted = false} 가 조건이다</b> (sp-docs/requirements/board.md §9.3 의 +1 행,
	 * sp-docs/domain-model.md §4.5). 상세 조회의 404 판정({@link com.example.board.post.support.PostReader#requireActive})
	 * 은 잠그지 않는 읽기라 그 뒤 조회수 판정이 세기 전에 그 글이 지워질 수 있고, 조회수 판정은 글을 다시 읽지 않는다 —
	 * 그 삭제는 이 조건이 본다. 404 판정과 조회수 판정이 한 트랜잭션이어도 같다 — 잠그지 않는 읽기는 그 뒤에 커밋되는
	 * 삭제를 막지 않는다. 조건은 404 판정과 같은 규칙(sp-docs/requirements/board.md §5 규칙 1)이고 보는 때가 다르다 —
	 * 404 판정은 조회수 판정 앞의 글을, 이 조건은 이 문장이 쓰는 때의 글을 본다.
	 *
	 * <p><b>0 행이면 404 판정 뒤에 그 글이 지워진 것이고, 부르는 쪽
	 * ({@link com.example.board.post.support.ViewCountJudge})이 조회수 판정의 트랜잭션을 되돌리고 404 {@code P001} 을
	 * 던진다</b> — 판정 행의 INSERT 와 기준 시각의 갱신도 남지 않는다. 이 조건이 없던 문장은 그 경합에서 응답은 404
	 * 였지만 지워진 글에 첫 조회는 판정 행과 +1 을, 창이 지난 조회는 옮긴 기준 시각과 +1 을 남겼다 (2026-12-14
	 * {@code D-60} 이 사본의 H2 에서 쟀다 — {@code PostServiceTest} 의 B-43 중첩 클래스가 그 창을 잰다). 그 글을 쓰고
	 * 커밋하지 않은 삭제가 있으면 이 문장은 그 행의 락을 기다린 뒤 0 행을 본다 — H2 에서 잰 것이고(같은 중첩 클래스),
	 * MySQL 에서의 뜻은 문서와 추론이며 실 MySQL 에서 재지 않았다 (sp-docs/domain-model.md §4.5).
	 *
	 * <p><b>발행된 {@code update post} 가 정확히 하나인지를 보는 단언이 막는 것은 더티
	 * 엔티티다.</b> 이 문장을 그대로 두고 엔티티의 {@code increaseViewCount()} 를 함께 부르면
	 * 더티 체킹의 UPDATE 가 한 문장 더 붙는다 — 그 문장이 그 트랜잭션이 읽은 조회수로 계산한
	 * 값을 쓰므로 조회수가 어긋난다. <b>엔티티를 올리는 자리가 이 문장 앞이어도
	 * 그렇다</b> — 이 문장은 {@code post} 를 보는 쿼리이므로 발행 전에 대기 중인
	 * {@code post} 변경이 자동으로 내보내진다 (측정값: 두 문장이 순서만 바뀌어 발행된다).
	 */
	@Modifying(clearAutomatically = true)
	@Query("update Post p set p.viewCount = p.viewCount + 1 where p.id = :id and p.deleted = false")
	int increaseViewCount(@Param("id") Long id);

	/**
	 * {@code like_count} 를 1 올린다. 영향받은 행 수를 돌려준다 — 글이 없거나 지워졌으면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/domain-model.md §6.1 의 {@code PUT} 1) 그대로다. <b>좁은 UPDATE 다
	 * — {@code like_count} 한 컬럼만 싣는다</b> (§6). 1 행이면 이 문장이 {@code post} 행의 배타
	 * 락을 쥔다. 좋아요의 락 순서가 이 문장을 {@code post_like} 쓰기보다 먼저 두게 하는 이유다
	 * (§6.1).
	 *
	 * <p><b>{@code clearAutomatically} 를 켠다.</b> 부르는 쪽이 이 문장 다음에 {@code post} 를
	 * 다시 읽는다 — 응답의 {@code likeCount} 는 쓴 뒤(되돌렸으면 되돌린 뒤) 읽은 값이다 (§6.1).
	 * 이 문장은 엔티티를 지나지 않으므로, 부르는 쪽이 이 문장 앞에 글을 읽어 두었다면 그 사본은 증가
	 * 전 값을 들고 있고 비우지 않으면 다시 읽기가 그 사본을 돌려줄 수 있다 — B-11 이
	 * {@link #increaseViewCount} 를 끈 상태로 측정한 결함과 같은 모양이다 (sp-docs/plan/phase1.md §6
	 * B-11). <b>2026-11-16 의 좋아요(B-20)는 이 문장 앞에 글을 읽지 않아 남는 사본이 없다</b> — 비우기만
	 * 끈 변이에서 좋아요 테스트가 녹색이었다(B-20 실측). 지금 응답을 지키는 것은 그 순서이고, 이 설정은
	 * 순서가 깨질 때의 방어다.
	 *
	 * <p><b>{@code flushAutomatically} 도 켠다.</b> 비우기는 내보내지 않은 변경을 버린다. 먼저
	 * 내보내야 부르는 쪽이 이 문장 앞에 남긴 쓰기가 비우기에 조용히 사라지지 않는다.
	 */
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("update Post p set p.likeCount = p.likeCount + 1 where p.id = :id and p.deleted = false")
	int increaseLikeCount(@Param("id") Long id);

	/**
	 * {@code like_count} 를 1 내린다. 영향받은 행 수를 돌려준다 — 글이 없거나 지워졌거나 집계가
	 * 이미 0 이면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/domain-model.md §6.1 의 {@code DELETE} 1) 그대로다. <b>음수 방지가
	 * {@code where} 절에 있다</b> ({@code p.likeCount > 0}, §6). 0 행의 두 경우를 가르는 것은
	 * 부르는 쪽이다 (§6.1).
	 *
	 * <p>{@code @Modifying} 설정과 이유는 {@link #increaseLikeCount} 와 같다. 0 행일 때 글이
	 * 있는지 다시 읽어 가르는 것도 이 문장 다음의 {@code post} 읽기다.
	 */
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("update Post p set p.likeCount = p.likeCount - 1 "
			+ "where p.id = :id and p.deleted = false and p.likeCount > 0")
	int decreaseLikeCount(@Param("id") Long id);

	/**
	 * {@code attachment_count} 를 1 올린다. 영향받은 행 수를 돌려준다 — 글이 없거나 지워졌거나 활성
	 * 첨부가 이미 {@code limit} 개면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/domain-model.md §6.2 의 1) 그대로다. <b>개수 상한의 판정은 이 문장
	 * 하나다</b> — 세어 보고 넣는 두 단계({@code SELECT count} → INSERT)는 동시 업로드에서 상한을
	 * 넘는다 (§6.2). 1 행이면 이 문장이 {@code post} 행의 배타 락을 먼저 쥐므로 이어지는
	 * {@code attachment} INSERT 의 FK 공유 락이 문제가 되지 않는다 (§6.2).
	 *
	 * <p><b>상한은 인자다.</b> 값(10)은 sp-docs/requirements/board.md §11 의 규칙이고, 이 문장은
	 * 판정의 모양({@code attachment_count < 상한})만 갖는다.
	 *
	 * <p><b>{@code clearAutomatically} 를 켠다.</b> 0 행이면 부르는 쪽이 글을 다시 읽어 404
	 * {@code P001} 과 409 {@code AT003} 을 가른다 (§6.2). 그 글의 사본이 영속성 컨텍스트에 남아
	 * 있으면 다시 읽기가 그 사본을 돌려줄 수 있다 — 비우면 다음 읽기가 새 SELECT 다.
	 * {@code flushAutomatically} 를 함께 켜는 이유는 {@link #increaseLikeCount} 와 같다.
	 */
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("update Post p set p.attachmentCount = p.attachmentCount + 1 "
			+ "where p.id = :id and p.deleted = false and p.attachmentCount < :limit")
	int increaseAttachmentCount(@Param("id") Long id, @Param("limit") int limit);

	/**
	 * {@code attachment_count} 를 1 내린다. 영향받은 행 수를 돌려준다 — 집계가 이미 0 이면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/domain-model.md §6.2 의 첨부 삭제 1) 그대로다. <b>음수 방지가
	 * {@code where} 절에 있다</b> ({@code p.attachmentCount > 0}). {@code deleted} 조건이 없는 것도
	 * 그 문장의 모양이다. <b>0 행만으로는 근거 행과 어긋난 상태가 아니다</b> — 같은 첨부를 동시에 지우다
	 * 진 요청도 0 행일 수 있다. 어긋난 상태는 부르는 쪽의 전환이 1 행일 때이고 (sp-docs/domain-model.md
	 * §6 의 표), 그 판정과 처리는 부르는 쪽이 한다 (§6.2).
	 *
	 * <p>{@code clearAutomatically} 를 켜지 않는다. 부르는 쪽이 이 문장 다음에 {@code post} 를 다시
	 * 읽지 않는다 — 0 행이어도 글을 읽지 않고 다음 단계로 가며 (§6.2), 첨부 삭제의 응답에는
	 * {@code attachment_count} 가 없다 (sp-docs/plan/phase2-board.md B-14). 그래서 켜든 끄든 응답이
	 * 같고, 끄는 쪽은 부르는 쪽이 쥔 엔티티를 영속성 컨텍스트에 남긴다.
	 *
	 * <p>{@code flushAutomatically} 는 켠다. 호출 시점에 쓰기 대기 중인 변경이 있으면 그것을 먼저
	 * 내보내 SQL 순서를 프로그램 순서와 맞춘다 — {@link #increaseCommentCount} 와 같은 이유다.
	 */
	@Modifying(flushAutomatically = true)
	@Query("update Post p set p.attachmentCount = p.attachmentCount - 1 "
			+ "where p.id = :id and p.attachmentCount > 0")
	int decreaseAttachmentCount(@Param("id") Long id);

}
