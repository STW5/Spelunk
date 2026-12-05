---
paths:
  - "src/main/java/spelunk/web/**/*"
  - "src/main/resources/static/**/*"
  - "src/main/resources/application.properties"
  - "src/test/java/spelunk/web/**/*"
---

# 웹 API와 브라우저

웹은 운영자가 등록한 분석 DB를 읽는 조회 화면입니다. 브라우저 요청이 서버의 파일, DB 선택, 스캔, 모델 호출에 닿지 않게 하는 것이 이 범위의 목적입니다. 결정은 [ADR 0002](../../docs/adr/0002-web-first.md), [ADR 0004](../../docs/adr/0004-project-stores.md), 운영은 [배포 문서](../../docs/deployment.md)에 있습니다.

## HTTP API

- `DashboardController`는 `GET` 조회만 제공합니다. 스캔, 모델 호출, 규칙 검증, 관찰 가져오기는 운영 CLI가 맡습니다.
- 프로젝트는 `?project=`의 정확한 등록 ID로 `ProjectRegistry.select`에서 찾습니다. 생략하면 기본 프로젝트, 빈 값과 미등록 ID는 대체 없이 404입니다. 요청 값을 응답에 되돌리지 않고, 경로나 DB를 파라미터로 받지 않습니다.
- 서비스 호출 전에 `Files.isRegularFile`로 DB를 확인해 조회가 파일을 만들지 않게 합니다.
- 쿼리 값은 `query` 도우미로 공백 제거, 512자 이하, 제어 문자 없음을 검사합니다.
- 응답 본문은 `publicBody`로 `db`, `meta`, `root`를 빼고 파서 원문이 담긴 진단을 거릅니다. 새 결과에 로컬 절대 경로나 서버 정보가 들어가면 이 필터를 함께 고칩니다.
- 오류는 `{"error": "..."}`와 고정 메시지로 400, 404, 503을 돌려주고 예외 상세는 서버 로그에만 남깁니다. 모든 응답에 `Cache-Control: no-store`를 붙입니다.
- 기존 키 이름과 `status` 값(`no_match`, `not_extracted`, `partially_extracted`, `extracted`, `not_recorded`, `ready`)을 유지합니다. 화면과 공유 링크가 이 계약을 읽습니다.

## 브라우저

- DOM은 `app.js`의 `h()` 도우미로 만들고 서버 값은 `textContent`나 텍스트 노드로 넣습니다. 서버 값을 HTML 문자열로 해석하는 API는 쓰지 않습니다.
- 데이터 요청은 `api()`로 보내 현재 프로젝트 ID를 붙입니다. 새 요청은 이전 요청의 `AbortController`를 취소하고, 응답을 그리기 전에 `loadRoutes`의 `fresh()`처럼 `state.gen`과 현재 컨트롤러를 다시 확인합니다. 프로젝트 전환 뒤 늦게 도착한 응답이 새 화면을 덮지 않게 하기 위해서입니다.
- 화면 상태는 URL 해시의 `URLSearchParams`에 프로젝트 ID와 라우트를 함께 담아 공유 링크와 새로고침을 유지합니다.
- 정적 파일은 `src/main/resources/static/`에서 같은 JAR로 제공되며 현재 별도 프런트엔드 빌드가 없습니다.

## 검증

- `./gradlew test --tests 'spelunk.web.WebHttpIntegrationTest'`가 실제 JAR로 프로젝트 격리, 오류 응답, 경로 비노출을 확인합니다.
- 화면을 바꾸면 기존 ADR 검증처럼 실제 JAR을 브라우저로 열어 프로젝트 전환, 공유 링크 새로고침, 너비 390px 화면을 확인합니다.
