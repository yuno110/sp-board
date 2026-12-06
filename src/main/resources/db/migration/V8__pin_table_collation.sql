-- 정본: sp-docs/domain-model.md §7 (문장), sp-docs/tech-stack.md §4.1 (까닭과 이미 깔린 DB 에서 하는 일)
-- 버전 번호는 계획이 배정했다 (sp-docs/plan/phase2-board.md §2.2, D-41)
--
-- board 가 utf8mb4 로 만든 표마다 콜레이션을 적는다. 그런 표는 post·comment·post_like·post_view·attachment
-- 다섯이다 — V1·V2·V5·V6·V7 이 만들었고 V3·V4 는 표를 만들지 않는다. 그 표 선언들은 문자셋만 적었다
-- (DEFAULT CHARSET = utf8mb4). 그래서 표는 스키마(CREATE DATABASE)의 콜레이션이 아니라 서버의
-- default_collation_for_utf8mb4 를 받았다. 게시글 목록의 keyword 검색(LIKE '%키워드%')이 대소문자를
-- 구분하지 않는 것은 post 표의 그 콜레이션이 정하므로(sp-docs/api-contract.md §4.1) 서버의 기본이
-- 다른 곳에 깔면 그 비교가 달라질 수 있었다. 아래 문장은 COLLATE 를 적어 값을 정한다 — COLLATE 를
-- 빼면 다시 서버의 기본을 받는다 (sp-docs/domain-model.md §7).
--
-- post_like 는 문자열 컬럼이 없지만 넣는다 — 뒤에 더하는 컬럼이 표의 콜레이션을 받는다
-- (sp-docs/plan/phase2-board.md B-32).
--
-- 앞 파일들의 표 선언에 COLLATE 를 더하지 않고 이 파일을 더한다. 이미 적용된 파일들이라 고치면
-- Flyway 가 보관한 체크섬과 어긋나 다음 기동이 실패한다 (sp-docs/plan/phase1.md §2.4).
-- flyway_schema_history 는 넣지 않는다. board 의 마이그레이션이 아니라 Flyway 가 만든 표다.
--
-- 다섯 문장을 한 파일에 둔다 (sp-docs/plan/phase2-board.md §2.2). 중간에 실패해 앞 문장이 남아도
-- 처음부터 다시 돌리면 결과가 같다. 이미 깔린 DB 에서 하는 일과 실패한 뒤 Flyway 의 repair 로 다시
-- 돌리는 법은 sp-docs/tech-stack.md §4.1 에 있다.
--
-- H2(테스트, MySQL 모드)에서는 아무것도 하지 않는다. H2 는 이 문장을 읽고 버린다 — 표가 있는지도
-- 보지 않고 콜레이션도 바꾸지 않는다. 그래서 테스트는 이 버전이 flyway_schema_history 에 성공으로
-- 남았는지만 본다. CHARACTER SET 을 CHARSET 으로 줄이면 H2 가 구문 오류를 낸다 (sp-docs/domain-model.md §7).
ALTER TABLE post CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE comment CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE post_like CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE post_view CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE attachment CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
