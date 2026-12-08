package com.example.board.comment.repository;

import com.example.board.comment.entity.Comment;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 댓글 리포지터리. */
public interface CommentRepository extends JpaRepository<Comment, Long> {

	/**
	 * 한 게시글의 목록에 오는 최상위 댓글 한 페이지 (sp-docs/requirements/board.md §12,
	 * sp-docs/api-contract.md §4.5). <b>등록순이다</b> — {@code created_at ASC, id ASC} (§4.5, §7.1).
	 *
	 * <p><b>목록에 오는 최상위는 활성 최상위 댓글과 활성 답글이 있는 삭제된 최상위 댓글이다</b>
	 * (§4.5, sp-docs/requirements/board.md §5 규칙 1 의 예외). 뒤의 것은 응답에서 내용·작성자를
	 * 가린 자리가 된다 ({@code CommentResponse.from}). 활성 답글이 없어지면 이 조건에서 빠지므로
	 * 자리도 사라진다.
	 *
	 * <p><b>건수 쿼리를 따로 적고 목록 쿼리와 같은 {@code where} 를 둔다.</b> 건수가
	 * {@code totalElements} 이고 그 값은 최상위 항목의 수다 (§4.5) — {@code comment_count}(답글을
	 * 포함한 활성 댓글 수)와 다르다. 두 쿼리의 조건이 갈리면 페이지가 꽉 찰 때 그 값이 어긋난다 —
	 * 꽉 차지 않은 페이지의 {@code totalElements} 는 건수 쿼리가 아니라 콘텐츠 크기에서 나온다
	 * (sp-docs/process/review-policy.md §4.1 의 {@code PageImpl} 블록인용).
	 *
	 * <p><b>정렬을 쿼리에 박는다.</b> 호출 측이 {@code Sort} 를 넘기지 않는다 — 넘기지 않으면 순서가
	 * 정해지지 않는 쪽이 아니라 이 쿼리의 순서가 된다. {@code OFFSET} 페이징에서 순서가 정해지지
	 * 않으면 같은 행이 두 페이지에 나오거나 어느 페이지에도 나오지 않는다 (§7.1). <b>{@code id} 가
	 * 마지막 정렬 키인 것이 정렬을 전순서로 만든다</b> — MySQL {@code DATETIME} 은 초 단위라 같은
	 * 초에 등록된 댓글의 {@code created_at} 이 같다 (sp-docs/tech-stack.md §6).
	 */
	@Query(value = """
			select c from Comment c
			where c.post.id = :postId and c.parent is null
			  and (c.deleted = false
			       or exists (select r.id from Comment r where r.parent = c and r.deleted = false))
			order by c.createdAt asc, c.id asc""",
			countQuery = """
			select count(c) from Comment c
			where c.post.id = :postId and c.parent is null
			  and (c.deleted = false
			       or exists (select r.id from Comment r where r.parent = c and r.deleted = false))""")
	Page<Comment> findListedTopLevels(@Param("postId") Long postId, Pageable pageable);

	/**
	 * 주어진 최상위 댓글들의 활성 답글. <b>등록순이다</b> — {@code created_at ASC, id ASC}
	 * (sp-docs/api-contract.md §4.5). 부르는 쪽이 부모별로 나눠도 각 부모 안의 순서가 이 순서다.
	 *
	 * <p><b>한 페이지의 답글을 한 번에 읽는다</b> — 최상위마다 읽지 않는다. 그래서 목록의 쿼리 수가
	 * 최상위 항목 수·답글 수와 무관하다 (sp-docs/plan/phase2-board.md B-22).
	 * {@code idx_comment_parent_id} 가 이 조회를 위한 인덱스다 (sp-docs/domain-model.md §4.3).
	 *
	 * <p><b>지운 답글은 싣지 않는다</b> ({@code deleted = false}, §4.5).
	 */
	@Query("""
			select r from Comment r
			where r.parent.id in :parentIds and r.deleted = false
			order by r.createdAt asc, r.id asc""")
	List<Comment> findActiveRepliesOf(@Param("parentIds") Collection<Long> parentIds);

	/**
	 * 답글의 부모가 될 수 있는 댓글 — <b>같은 글의 활성 댓글</b> 한 건
	 * (sp-docs/requirements/board.md §12 의 「부모가 될 수 없는 것」). 없으면 404 {@code CM001} 이다.
	 *
	 * <p><b>없는 댓글, 다른 글의 댓글, 삭제된 댓글이 이 한 조회에서 함께 빠진다</b> — §12 가 그것들을
	 * 모두 {@code CM001} 로 정했다. 부모가 최상위인가(400 {@code CM003})는 이 조회 뒤에 부르는 쪽이 본다.
	 * 그래서 다른 글의 <b>답글</b>을 부모로 주면 {@code CM003} 이 아니라 {@code CM001} 이다 — §12 의
	 * 판정 순서다.
	 *
	 * <p><b>사전 확인이다 — 잠그지 않는 읽기다.</b> 순차의 거부({@code CM001}·{@code CM003})는 이 확인에서
	 * 첫 쓰기 전에 난다. 확인 뒤 커밋 전에 부모가 지워지는 경합은 {@code comment_count} 증가 뒤의 잠금
	 * 읽기({@link #findActiveByIdForShare})가 다시 본다 (sp-docs/requirements/board.md §12,
	 * sp-docs/domain-model.md §6 의 작성 흐름, {@code CommentService.create}).
	 */
	Optional<Comment> findByIdAndPostIdAndDeletedFalse(Long id, Long postId);

	/**
	 * 활성 댓글 한 건을 <b>잠금 읽기</b>로 읽는다. 답글 작성이 {@code comment_count} 증가 뒤·INSERT 앞에서
	 * 부모를 다시 보는 문장이다 (sp-docs/domain-model.md §6 의 작성 흐름 2), sp-docs/requirements/board.md
	 * §12). 비어 있으면 사전 확인({@link #findByIdAndPostIdAndDeletedFalse}) 뒤에 그 부모가 지워진 것이고,
	 * 부르는 쪽이 404 {@code CM001} 을 던져 증가까지 되돌린다.
	 *
	 * <p><b>잠금 읽기여야 한다.</b> MySQL 의 반복 읽기에서 일반 SELECT 는 그 트랜잭션의 첫 일관된 읽기가 정한
	 * 스냅숏을 읽어 사전 확인 뒤에 커밋된 삭제를 보지 못한다. 잠금 읽기는 최신 값을 읽고, 커밋되지 않은
	 * 삭제는 끝날 때까지 기다린다 — 근거는 §12 가 인용한 MySQL 8.0 Reference Manual 17.7.2.3·17.7.2.4 이고
	 * 실 MySQL 에서 재지 않았다. {@code PESSIMISTIC_READ} 는 공유 락이다 — Hibernate 6.6.53 의 Dialect 가
	 * MySQL 8.0 에 {@code for share}, H2 에 {@code for update} 를 그린다 (2026-12-08 {@code D-48} 이 쟀다).
	 *
	 * <p><b>조건을 {@code where} 에 둔다.</b> 사전 확인이 읽은 부모는 영속성 컨텍스트에 있다. 그것을 잠금
	 * 모드로 다시 찾고 엔티티의 {@code deleted} 로 판정하면 잠그는 문장만 나가고 상태를 다시 읽지 않아 창이
	 * 그대로 열린다 ({@code D-48} 이 사본의 H2 에서 쟀다). 조건이 문장에 있으면 지워진 행은 결과에서 빠진다.
	 *
	 * <p><b>조인을 싣지 않는다.</b> 같은 글인지는 다시 보지 않는다 — 사전 확인이 봤고 댓글의 글은 바뀌지
	 * 않는다 (sp-docs/domain-model.md §6). 같은 글까지 거는 파생 쿼리({@code findByIdAndPostIdAndDeletedFalse}
	 * 꼴)로 고르면 {@code left join post} 가 붙는다 ({@code D-48} 이 쟀다).
	 */
	@Lock(LockModeType.PESSIMISTIC_READ)
	@Query("select c from Comment c where c.id = :id and c.deleted = false")
	Optional<Comment> findActiveByIdForShare(@Param("id") Long id);

	/**
	 * 활성 댓글 한 건. 없으면 404 {@code CM001} 이다 (sp-docs/api-contract.md §8.3).
	 *
	 * <p><b>삭제된 댓글은 없는 것으로 본다</b> (sp-docs/requirements/board.md §5 규칙 1). 행은
	 * 남아 있지만 (§5 규칙 2) 수정·삭제의 대상이 아니다. {@code PostRepository} 의
	 * {@code findByIdAndDeletedFalse} 와 같은 모양이고, <b>조회가 권한 판정보다 먼저여야 하므로
	 * 이 조건이 쿼리에 있어야 한다</b> — 타인의 삭제된 댓글은 404 {@code CM001} 이고 403
	 * {@code CM002} 가 아니다 (sp-docs/api-contract.md §4.4).
	 *
	 * <p><b>수정·삭제의 사전 확인이다 — 잠그지 않는 읽기다.</b> 404·403 판정과 순차의 거부는 이 확인에서 쓰기
	 * 전에 난다. 확인 뒤 쓰기 전에 그 댓글이 지워지는 경합은 쓰는 문장이 다시 본다 — 수정은
	 * {@link #updateContentIfActive}, 삭제는 {@link #softDeleteIfActive} 의 {@code deleted = false} 조건이고, 둘 다
	 * 0 행이면 부르는 쪽이 404 {@code CM001} 을 던진다 (sp-docs/domain-model.md §6 의 수정 흐름과 B-17 블록인용).
	 */
	Optional<Comment> findByIdAndDeletedFalse(Long id);

	/**
	 * 활성 댓글 한 건의 내용을 고친다. 영향받은 행 수를 돌려준다 — 지워졌으면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/domain-model.md §6 의 수정 흐름 1) 그대로다 (sp-docs/plan/phase2-board.md B-37).
	 * <b>활성인지의 판정과 쓰기가 한 문장이다</b> ({@code deleted = false} 조건) — 댓글 삭제의
	 * {@link #softDeleteIfActive} 와 같은 꼴이다. 확인하는 행과 쓰는 행이 같아서 그렇게 둘 수 있다 — 답글 작성이
	 * 부모를 잠금 읽기({@link #findActiveByIdForShare})로 다시 보는 것은 확인하는 행(부모)과 쓰는 행(새 답글)이
	 * 달라서다. 수정의 404·403 판정({@link #findByIdAndDeletedFalse})은 잠그지 않는 읽기라, 판정 뒤 쓰기 전에 그
	 * 댓글이 지워지거나 글 삭제의 연쇄({@link #softDeleteByPostId})로 함께 지워질 수 있다. 그래서 이 문장의 영향
	 * 행 수가 최종 판정이고, 0 행이면 부르는 쪽이 404 {@code CM001} 을 던진다 — 쓴 것이 없다
	 * (sp-docs/requirements/board.md §5 규칙 10).
	 *
	 * <p><b>엔티티의 {@code update(String)} 를 더티 체킹에 맡기지 않는다.</b> {@code Comment} 에는 바뀐 컬럼만 싣는
	 * 설정이 없어 그 UPDATE 는 갱신할 수 있는 컬럼을 모두 싣고 {@code where} 에 {@code id} 만 건다 — 판정 뒤에
	 * 커밋된 삭제를 판정이 읽은 {@code deleted = false} 로 되돌린다. B-37 이 고치기 전의 코드에서 잰 값으로, 판정
	 * 뒤 쓰기 전에 그 댓글을 지우자 수정이 200 이었고 댓글이 고친 내용으로 활성으로 돌아왔으며(활성 1·
	 * {@code comment_count} 0), 글을 지우자 지워진 글 아래에 활성 댓글이 남았다 ({@code CommentServiceTest} 의
	 * B-37 중첩 클래스).
	 *
	 * <p><b>{@code updated_at} 을 이 문장이 싣는다</b> — 벌크 UPDATE 는 감사 리스너를 지나지 않는다. 값은 부르는
	 * 쪽이 감사가 쓰는 시각 제공자에서 받아 넘긴다 (sp-docs/domain-model.md §1.1). 수정은 갱신이므로 그 값을 바꾸지
	 * 않는 {@link #softDeleteIfActive}·{@link #softDeleteByPostId} 와 다르다.
	 *
	 * <p><b>{@code clearAutomatically} 를 켠다.</b> 부르는 쪽은 판정에서 읽은 그 댓글에 새 내용을 얹어 응답을
	 * 만든다. 그 엔티티가 이 문장 뒤에 관리 상태로 남아 있으면 얹은 내용이 커밋 때 더티 체킹의 전체 컬럼 UPDATE
	 * 로 하나 더 나간다 — 이 문장이 1 행이면 그 행의 락을 쥐고 있어 되살리지는 않지만 위의 모양이 돌아온다
	 * (2026-12-08 {@code D-49} 가 쟀다). 비우면 그 엔티티는 떼어 낸 사본이 되어 저장되지 않는다.
	 *
	 * <p>{@code flushAutomatically} 는 켜지 않는다. 부르는 쪽이 이 문장 앞에 쓰기 대기 중인 엔티티 변경을 두지
	 * 않는다는 전제다 — 판정은 읽기뿐이다. 그 전제가 깨지면 이 설정으로는 막지 못한다 — {@code comment} 의 대기
	 * 변경은 이 문장 앞에 Hibernate 의 자동 flush 로 전체 컬럼 UPDATE 가 되어 나가고, 그것이 고치기 전의 결함이다
	 * (B-37 의 리뷰가 1) 앞에서 관리 상태의 댓글을 고치는 변이로 쟀다 — 창의 테스트가 200 으로 빨갰다). 그래서 이
	 * 문장 앞에서 관리 상태의 댓글을 건드리지 않는다.
	 */
	@Modifying(clearAutomatically = true)
	@Query("update Comment c set c.content = :content, c.updatedAt = :updatedAt "
			+ "where c.id = :id and c.deleted = false")
	int updateContentIfActive(@Param("id") Long id, @Param("content") String content,
			@Param("updatedAt") LocalDateTime updatedAt);

	/**
	 * 활성 댓글 한 건을 논리 삭제한다. 영향받은 행 수를 돌려준다 — 이미 지워졌으면 0 행이다.
	 *
	 * <p>문장과 조건은 sp-docs/plan/phase2-board.md B-17 의 2) 그대로다 — sp-docs/domain-model.md
	 * §6.2 의 첨부 삭제 2) 와 같은 모양이다. <b>활성인지의 판정과 전환이 한 문장이다</b>
	 * ({@code deleted = false} 조건, sp-docs/domain-model.md §6 의 표). 삭제의 404 {@code CM001}
	 * 판정({@link #findByIdAndDeletedFalse})은 락 전의 읽기라 같은 댓글의 동시 삭제를 거르지
	 * 못한다 — 모두 활성으로 읽을 수 있다. 그래서 이 문장의 영향 행 수가 최종 판정이고, 0 행이면
	 * 부르는 쪽이 트랜잭션을 되돌린다.
	 *
	 * <p><b>엔티티의 {@code softDelete()} 로 바꿔 더티 체킹에 맡기지 않는다.</b> 그 UPDATE 는
	 * {@code where} 에 {@code id} 만 건다 — 1차의 삭제가 그 모양이었고, B-17 이 고치기 전의 코드에서
	 * 잰 값으로 다른 트랜잭션이 먼저 지운 댓글의 삭제가 예외 없이 끝났고, 같은 댓글의 동시 삭제
	 * 3건이 모두 성공해 {@code comment_count} 를 3 줄였다 ({@code CommentServiceTest} 의 B-17 중첩
	 * 클래스).
	 *
	 * <p>{@code updated_at} 을 바꾸지 않는다 — 벌크 UPDATE 는 감사 리스너를 지나지 않는다.
	 * {@link #softDeleteByPostId} 와 같고, 그 값을 감사 흔적으로 쓰지 않으며
	 * (sp-docs/domain-model.md §1.1) 댓글 응답에도 없다 (sp-docs/api-contract.md §4.5).
	 *
	 * <p>{@code flushAutomatically}·{@code clearAutomatically} 를 켜지 않는다. 부르는 쪽이 이
	 * 문장 앞에 쓰기 대기 중인 엔티티 변경을 두지 않고, 이 문장 뒤에 그 댓글 엔티티를 다시 읽지
	 * 않는다는 전제다 — 벌크 UPDATE 는 영속성 컨텍스트를 지나지 않아 거기 남은 사본은
	 * {@code deleted = false} 를 그대로 들고 있으므로, 다시 읽는 쪽이 생기면
	 * {@code clearAutomatically} 를 다시 본다.
	 */
	@Modifying
	@Query("update Comment c set c.deleted = true where c.id = :id and c.deleted = false")
	int softDeleteIfActive(@Param("id") Long id);

	/**
	 * 한 게시글의 댓글을 모두 논리 삭제한다. 영향받은 행 수를 돌려준다.
	 *
	 * <p>게시글 삭제 시 하위 댓글을 함께 논리 삭제한다 (sp-docs/requirements/board.md §5 규칙 3).
	 * 그때 {@code comment_count} 는 그대로 둔다 (sp-docs/domain-model.md §5). 규칙 3 의 「하위
	 * 댓글(답글 포함)」 은 이 조건이 지킨다 — 답글도 그 글의 {@code post_id} 를 가진다.
	 *
	 * <p><b>B-07(게시글 삭제)이 쓴다.</b> 여기서 미리 만들어 B-07 이 B-08 의 산출물을 기다리지
	 * 않게 한다 (sp-docs/plan/phase1.md §2.5).
	 *
	 * <p>벌크 UPDATE 다. 1차의 게시글당 댓글 수에서 엔티티를 하나씩 올려 {@code softDelete()} 를
	 * 부르는 것보다 단순하고, 감사 컬럼({@code updated_at})을 건드리지 않는다 — 그 값을 감사
	 * 흔적으로 쓰지 않으므로 무해하다 (sp-docs/domain-model.md §1.1). 1차 영속성 컨텍스트와
	 * 어긋나는 것은 {@code clearAutomatically}·{@code flushAutomatically} 가 막는다.
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update Comment c set c.deleted = true where c.post.id = :postId and c.deleted = false")
	int softDeleteByPostId(@Param("postId") Long postId);

}
