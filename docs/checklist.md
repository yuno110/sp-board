# board-service 구현 체크리스트

`B-xx`·`I-xx` 항목 **상태의 단일 원본**이다. 항목의 범위·완료 기준·검증은 `sp-docs/plan/phase1.md` **§6**(B-xx)와 `sp-docs/plan/integration.md`(I-xx)의 같은 ID를 본다. 2차의 `B-14` 부터는 `sp-docs/plan/phase2-board.md`, `I-06` 부터는 `sp-docs/plan/phase2-frontend-integration.md` 의 같은 ID를 본다.

줄 형식: `- [ ] <ID> <이름> · 상태 <todo|doing|review|blocked|done>`
`blocked`는 줄 끝에 `· 사유: ...`를 붙인다. 사유는 다음 작업자가 이어받을 수 있을 만큼 구체적으로 적는다. 커밋 해시는 적지 않는다 — 작업 항목 하나가 커밋 하나이므로 `git log` 가 기록이다. 앞 항목 줄들의 `· 커밋 …` 은 2026-12-12 `D-56` 전의 기록이다.

절차는 `sp-docs/process/dev-workflow.md`를 따른다.

## 상태

| 상태 | 의미 |
| --- | --- |
| `todo` | 시작 전 |
| `doing` | 구현·테스트 중 |
| `review` | **테스트 통과, 리뷰 사이클 안** (리뷰 중이거나 수정 중) |
| `done` | 리뷰 APPROVED + 커밋·푸시 완료 |
| `blocked` | 진행 불가. 사유를 구체적으로 적는다 |

**`doing`에서 곧바로 `done`으로 가지 않는다.** 리뷰를 거치지 않은 항목은 완료가 아니다.
2라운드 이상이면 줄 끝에 `· 리뷰 2라운드`를 붙인다.

**여러 워커가 이 파일을 고칠 수 있다.** 자기 항목의 줄만 수정하고, 파일을 재정렬하거나 다른 줄을 건드리지 않는다 (`sp-docs/process/orchestration.md` §6).

## 기반 단계 (순차)

뒤의 모든 항목이 의존한다. 순서대로 진행한다.

- [x] B-01 프로젝트 스캐폴딩 · 상태 done
- [x] B-02 공통 기반 · 상태 done
- [x] B-03 도메인 기반 · 상태 done
- [x] B-04 보안 기반 · 상태 done

> **B-04에 `MemberClient`가 추가됐다.** JWT Claim에서 `nickname`이 빠져 글·댓글 생성 시 member의 내부 API를 호출해야 한다 (`sp-docs/adr/0012` §6). `M-10`을 기다리지 않고 **스텁으로 테스트**한다.
>
> **`LoginMember`는 `(accountId, role)`이다.** `nickname` 필드가 없다.

## 기능 단계

기반 산출물을 읽기만 하고 자기 파일을 만든다. 기반 경로의 파일을 고쳐야 하면 BLOCKED로 보고한다.

- [x] B-05 게시글 작성·상세 조회 · 상태 done
- [x] B-06 게시글 목록과 QueryDSL 검색 · 상태 done
- [x] B-07 게시글 수정·삭제와 권한 · 상태 done
- [x] B-08 댓글 · 상태 done
- [x] B-09 내가 쓴 글과 마무리 · 상태 done · 커밋 622a27b
- [x] B-10 comment_count 소실 갱신 · 상태 done · 커밋 01b6c77
- [x] B-11 조회수 증가가 comment_count 를 덮어쓴다 · 상태 done · 커밋 a40e8bc
- [x] B-12 열거 밖 role 을 거부한다 [1차 후] · 상태 done
- [x] B-13 board javadoc 의 인용 범위 [1차 후] · 상태 done

> **B-05·B-08은 `MemberClient`를 호출한다.** 생성 경로에서만이다. B-06(목록)·B-07(수정·삭제)은 호출하지 않는다.

## 통합 검증

**1차의 I 항목은 AU-11·M-11·B-09가 모두 done이 된 뒤에 시작한다.** 세 서비스가 기동된 상태를 전제하므로 순차로 진행한다.

- [x] I-01 실제 키 교환과 E2E · 상태 done
- [x] I-02 장애 격리 · 상태 done
- [x] I-03 시간대 정합 · 상태 done
- [x] I-04 응답 형식 계약 일치 · 상태 done
- [x] I-05 탈퇴 부분 실패 · 상태 done

> **I-02의 기대 결과가 바뀌었다.** "member 중지 중 게시글 작성 → 201"이 **"→ 503 `S001`"**이 됐다. 계획된 변경이지 결함이 아니다 (`sp-docs/adr/0012`). auth 중지 시나리오도 추가됐다.

## 2차 기능 확장

`B-xx` 의 범위·의존·완료 기준·검증은 `sp-docs/plan/phase2-board.md`, `I-xx` 는 `sp-docs/plan/phase2-frontend-integration.md` 다. 단계와 순서는 각 문서의 §1 이다. 2차의 `I-xx` 는 2차 B·AU·M 항목이 모두 `done` 인 뒤에 순차로 한다.

- [x] B-14 2차 스키마와 엔티티 · 상태 done · 커밋 4fb7e63
- [x] B-15 에러 코드와 multipart 예외 매핑 · 상태 done · 커밋 141bc47
- [x] B-16 인가 규칙·선택적 리졸버·환경값 가드 · 상태 done · 커밋 709e8c5
- [x] B-17 댓글 삭제를 post 먼저·조건부 전환으로 고친다 · 상태 done · 커밋 a0f0ee6
- [x] B-18 글 수정·삭제가 집계 컬럼을 싣지 않게 한다 · 상태 done · 커밋 9b11584
- [x] B-19 카테고리 — P-11 · 상태 done · 커밋 81bdb97 · 리뷰 2라운드
- [x] B-20 좋아요 — P-09 · 상태 done · 커밋 a4874ae · 리뷰 3라운드
- [x] B-21 상세 조회의 선택적 인증과 조회수 판정 — P-05 · 상태 done · 커밋 ee62aae · 리뷰 2라운드
- [x] B-22 답글 — C-05 · 상태 done · 커밋 5907b20
- [x] B-23 첨부 올리기와 저장소 — P-10 · 상태 done · 커밋 89eb27b
- [x] B-24 첨부 내려받기·지우기와 상세의 첨부 목록 — P-10 · 상태 done · 커밋 dcbd40e · 리뷰 3라운드
- [x] B-25 조회수 판정 트랜잭션을 READ COMMITTED 로 · 상태 done · 커밋 cadc7a9 · 리뷰 1라운드
- [x] B-26 정상 경합의 UNIQUE 충돌이 남기는 Hibernate ERROR 를 버린다 · 상태 done · 커밋 112983c
- [x] B-27 운영 프로파일의 INFO 문턱과 기동 가드 · 상태 done · 커밋 0321787 · 리뷰 1라운드
- [x] B-28 `logback-spring.xml` 의 내용 단언을 강화한다 · 상태 done · 커밋 2d0bfd8 · 리뷰 1라운드
- [x] B-29 기동 가드가 막는 설정을 넓힌다 · 상태 done · 커밋 de97bbd · 리뷰 1라운드
- [x] B-30 로그 설정 파일의 단언, 테스트에서만 쓰는 H2, 낡은 주석 · 상태 done · 커밋 afb1495 · 리뷰 1라운드
- [x] B-31 jar 에서 로컬 설정을 빼고 낡은 주석을 고친다 · 상태 done · 커밋 c075c6d · 리뷰 1라운드
- [x] B-32 표의 콜레이션을 마이그레이션에 적는다 · 상태 done · 커밋 9726a36 · 리뷰 1라운드
- [x] B-33 CORS 처리가 거부한 요청의 응답을 테스트로 고정한다 · 상태 done · 커밋 602a5a3 · 리뷰 1라운드
- [x] B-34 목록 쿼리의 열거 값이 대소문자만 달라도 400 C002 임을 테스트로 고정한다 · 상태 done · 커밋 8995120 · 리뷰 1라운드
- [x] B-35 세 집계 경로의 어긋남 WARN 을 맞춘다 — 댓글 삭제의 WARN 과 첨부의 빈 단언 · 상태 done · 커밋 de63666 · 리뷰 1라운드
- [x] B-36 댓글·답글 작성의 확인과 커밋 사이의 창을 닫는다 — 지워진 부모와 지워진 글 · 상태 done · 커밋 659bfe9 · 리뷰 1라운드
- [x] B-37 댓글 수정의 확인과 쓰기 사이의 창을 닫는다 — 지워진 댓글과 지워진 글 · 상태 done · 커밋 5da76ab · 리뷰 1라운드
- [x] B-38 지워진 글의 활성 첨부는 지울 수 없다 — 404 AT001, 판정 뒤에 지워진 글도 같다 · 상태 done · 커밋 e068309 · 리뷰 1라운드
- [x] B-39 파트 머리·파트 수 한도를 정본 값으로 — 브라우저 꼴로 255자 이하로 보낸 다바이트 파일명이 413 이 되지 않는다 · 상태 done · 커밋 90af6a6 · 리뷰 1라운드
- [x] B-40 글 수정·삭제의 확인과 쓰기 사이의 창을 닫는다 — 지워진 글에 쓰지 않는다 · 상태 done · 커밋 e5c0748 · 리뷰 1라운드
- [x] B-41 토큰 인증이 거부한 401 에 `WWW-Authenticate` 를 싣고 테스트 이름을 고친다 · 상태 done · 리뷰 1라운드
- [x] B-42 인자 해석이 `iss` 가 계약값이 아닌 토큰을 401 `A002` 로 거부한다 · 상태 done · 리뷰 1라운드
- [x] B-43 조회수 판정이 판정 중에 지워진 글에 쓰지 않는다 — +1 의 글 조건과 0행의 되돌림 · 상태 done · 리뷰 1라운드·짧은 재리뷰 1회
- [x] I-06 2차 세 서비스와 Mailpit 의 기동 통합 · 상태 done · 커밋 41b7676 · 리뷰 1라운드
- [x] I-07 board 의 실 MySQL 동시성과 격리 수준 · 상태 done · 커밋 7dab3bd · 리뷰 1라운드 · 결함 1(조회수 첫 조회 교착)
- [x] I-08 auth·member 의 실 MySQL 동시성과 콜레이션 · 상태 done · 커밋 0d5ac03 · 리뷰 2라운드
- [x] I-09 실서버에서만 보이는 동작 — multipart 한도·주소 처리·응답 시간 · 상태 done · 커밋 9fdb8b1 · 리뷰 2라운드
- [x] I-10 2차 응답의 서비스 간 비교와 I-04 문장의 시점 · 상태 done · 커밋 9300000 · 리뷰 2라운드
- [x] I-11 B-25 뒤 조회수 판정의 실 MySQL 재측정 · 상태 done · 커밋 7105f09 · 리뷰 1라운드 · 후속 1(UNIQUE 충돌의 Hibernate ERROR 로그)
- [x] I-12 B-26 뒤 UNIQUE 충돌 로그의 실 MySQL 재측정 · 상태 done · 커밋 2bc10d9 · 리뷰 1라운드
- [x] I-13 AU-23 뒤 로그인 실패 카운터의 실 MySQL 재측정 · 상태 done · 커밋 df3c72e · 리뷰 2라운드
- [x] I-14 AU-24 뒤 메일 신뢰성의 SMTP 소켓 경로 재측정 · 상태 done · 커밋 87b953a · 리뷰 1라운드 · 후속 2(교착의 Hibernate 로그 줄을 적는 정본 문구, AccountService javadoc 의 실행기 이름)
- [x] I-15 AU-25·M-17 뒤 auth·member 의 UNIQUE 충돌 로그 — 필터 전의 기준선과 실 MySQL 재측정 · 상태 done · 커밋 ea21555 · 리뷰 1라운드 · 후속 2(§8.1 의 추정 자리와 I-15 정의 문구, 필터·MemberService 주석의 「MySQL 은 재지 않았다」)
- [x] I-16 AU-26·M-18·B-27 뒤 운영 프로파일의 실서버 로그 — INFO 문턱과 기동 가드 · 상태 done · 커밋 458e794 · 리뷰 1라운드 · 후속 1(§8.2 의 「가드가 기동을 멈춘 뒤의 출력」·JVM 로그 선택·jakarta.mail CONFIG 문구와 I-16 정의의 G11 문구)

## 선행 조건

B-02를 시작하기 전에 아래가 준비되어야 한다. 준비되지 않았으면 `blocked`로 두고 보고한다.

- [x] **`D-01`(정본 개정)이 `done`이다** (`sp-docs/docs/checklist.md`)
- [x] MySQL 8.0 로컬 설치, `sp_board` 스키마 생성, `SET PERSIST time_zone='+09:00'` (`sp-docs/tech-stack.md` §4.1)
- [x] `application-local.yml` 생성하고 MySQL 비밀번호 기입 (`sp-docs/tech-stack.md` §4.3.1)
- [x] `application-local.yml`에 `INTERNAL_API_KEY` 추가 (member와 같은 값)
- [x] **공개키** `jwt-public.pem`을 `src/main/resources/`에 배치 — **실제 키다.** 개인키는 두지 않는다

> **B-04는 테스트용 키 페어를 만들 필요가 없다.** 실제 공개키가 이미 배치되어 있다. `MemberClient`는 여전히 스텁으로 테스트한다 — M-10을 기다리지 않는다.
- [x] 문서 저장소 클론 (`../sp-docs`)
