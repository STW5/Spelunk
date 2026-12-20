# Spelunk 웹 배포

## 준비

실행 서버에는 Java 17 이상과 운영자가 준비한 Spelunk SQLite 파일이 필요합니다. 공개 데모는 `./gradlew demoScan`으로 만들 수 있습니다. 팀 데이터는 승인된 분석 대상에서 생성하고, 분석 저장소 파일은 서버의 영속 디렉터리에 둡니다.

```sh
./gradlew test bootJar
java -jar build/libs/spelunk.jar scan /srv/spelunk/source --db /srv/spelunk/data/spelunk.db
```

## 실행

아래 명령을 서버의 서비스 관리자에서 웹 전용 계정으로 실행합니다. 웹 프로세스에 분석 DB를 읽을 수 있는 권한을 부여하고, 스캔과 규칙 추출은 필요한 권한을 가진 운영자가 수행합니다.

```sh
java -jar /srv/spelunk/spelunk.jar web \
  --spelunk.web.database=/srv/spelunk/data/spelunk.db \
  --server.address=127.0.0.1 \
  --server.port=8080
```

| 설정 | 기본값 | 역할 |
| --- | --- | --- |
| `SPELUNK_WEB_DATABASE` | `spelunk.db` | 조회할 SQLite 파일 |
| `SERVER_ADDRESS` | `127.0.0.1` | HTTP 바인딩 주소 |
| `SERVER_PORT` | `8080` | HTTP 포트 |

첫 번째 명령으로 실행 모드를 정합니다. `web`은 HTTP를 열고 `scan`과 `mcp` 등은 기존 명령으로 실행합니다.

팀 접속은 서버의 리버스 프록시에서 TLS와 조직 인증을 적용해 전달합니다. 웹 앱의 HTTP 포트는 프록시를 통해서만 접근하도록 설정합니다. 외부 공유용 데모는 공개 JPetStore 데이터로 별도 구성합니다.

## 여러 프로젝트 등록

운영 CLI에서 프로젝트별로 소스를 스캔해 별도 DB에 저장합니다.

```sh
java -jar /srv/spelunk/spelunk.jar scan /srv/source/billing --db /srv/spelunk/data/billing.db
java -jar /srv/spelunk/spelunk.jar scan /srv/source/fulfillment --db /srv/spelunk/data/fulfillment.db
```

서버의 `/srv/spelunk/projects.yaml`에 분석 DB를 등록합니다.

```yaml
spelunk:
  web:
    default-project: billing
    projects:
      billing:
        name: 청구
        database: /srv/spelunk/data/billing.db
      fulfillment:
        name: 출고
        database: /srv/spelunk/data/fulfillment.db
```

```sh
java -jar /srv/spelunk/spelunk.jar web   --spring.config.additional-location=file:/srv/spelunk/projects.yaml
```

브라우저의 프로젝트 선택에서 조회 대상을 바꿀 수 있습니다. ID는 영문 소문자, 숫자와 단일 하이픈으로 구성합니다. `default-project`를 생략하면 ID 오름차순의 첫 프로젝트를 사용합니다. 프로젝트 등록이 비어 있으면 `SPELUNK_WEB_DATABASE` 또는 `spelunk.db`를 사용하는 기존 단일 프로젝트 모드로 실행합니다. [Spring Boot 외부 설정 문서](https://docs.spring.io/spring-boot/reference/features/external-config.html)

웹 연결이 승인된 사용자는 등록된 프로젝트를 조회할 수 있습니다. 팀 내에서 공유가 허용된 프로젝트를 같은 서버 설정에 등록합니다. 프로젝트를 수정하거나 추가하면 서버를 재시작합니다.

## 모델 API 설정

모델 설정은 `analyze`를 실행하는 운영 CLI에 주입합니다. 웹에는 분석 결과를 저장한 SQLite 파일을 등록합니다. 외부 API에 보내는 범위는 선택한 진입점에서 도달한 Java 또는 PHP 소스, 재구성한 MyBatis SQL과 해당 흐름의 분석 진단입니다. PHP 파일 자체를 진입점으로 고르면 그 파일 전체가 소스 근거에 포함됩니다. 전송 범위를 더 좁히려면 PHP 함수나 메서드를 등록합니다. 업무 코드에는 조직에서 승인한 처리 위치와 전송 범위를 적용합니다.

PHP를 스캔하거나 해당 스캔을 기준으로 AI 분석을 갱신하는 운영 환경에는 PHP 8.1 이상과 Tokenizer 확장이 필요합니다. `SPELUNK_PHP_EXECUTABLE`로 운영 CLI에서 사용할 실행 파일을 지정할 수 있습니다. Java 전용 스캔과 저장 결과를 읽는 웹은 기존 Java 실행 환경을 사용합니다.

| CLI 환경변수 | 값 |
| --- | --- |
| `SPELUNK_LLM_PROVIDER` | 기본값 `claude-code`. HTTP 모델 호출은 `openai-compatible`, Antigravity CLI는 `antigravity` |
| `SPELUNK_LLM_ENDPOINT` | 기본값 `https://api.openai.com/v1/chat/completions`. 호환 사내 게이트웨이의 전체 HTTPS URL도 가능. 로컬 검증에서 리터럴 루프백 HTTP 허용 |
| `SPELUNK_LLM_MODEL` | `json_schema` 구조화 출력을 지원하는 모델 ID. API 방식에 필수 |
| `SPELUNK_LLM_API_KEY` | API 방식에 필수인 Bearer 토큰. 배포 환경의 시크릿으로 주입 |
| `SPELUNK_LLM_TIMEOUT` | 기본값 `PT2M` |
| `SPELUNK_LLM_MAX_RESPONSE_BYTES` | 기본값 1,048,576바이트 |
| `SPELUNK_ANTIGRAVITY_EXECUTABLE` | Antigravity CLI 실행 파일. 기본값 `agy` |
| `SPELUNK_ANTIGRAVITY_MODEL` | 기본값 `gemini-helium-high`. 사용 가능한 목록은 `agy models`로 확인 |
| `SPELUNK_ANTIGRAVITY_TIMEOUT` | 기본값 `PT5M` |
| `SPELUNK_ANTIGRAVITY_MAX_RESPONSE_BYTES` | 기본값 1,048,576바이트 |

`antigravity`는 `brew install --cask antigravity-cli`로 설치한 뒤 `agy login`으로 개인 Google 계정에 로그인해 사용합니다. Google AI 플랜 쿼터를 쓰므로 토큰당 과금이 없으며, 무료·Google AI Plus 등급은 주간 쿼터로 Gemini Helium·Hydrogen 모델을 사용할 수 있습니다. [플랜 안내](https://antigravity.google/docs/plans/) 남은 쿼터는 `agy usage`로 확인합니다. 실행할 때 프롬프트는 stdin으로만 전달해 프로세스 목록에 소스가 나타나지 않게 하고, 빈 임시 폴더에서 `--mode plan --sandbox`로 띄웁니다. `GEMINI_API_KEY`, `GOOGLE_API_KEY`, `GOOGLE_GENAI_USE_VERTEXAI`, `GOOGLE_APPLICATION_CREDENTIALS`는 자식 환경에서 제거해 과금 API로 넘어가지 않게 하며, 응답의 `structured_output`만 사용하고 오류 시 원문을 메시지에 넣지 않습니다.

모델 호출은 `response_format.type=json_schema`와 `strict=true`를 사용합니다. 거부, 미완료 응답, 근거 범위를 벗어난 인용은 실패 처리하고 저장 결과를 유지합니다. [Chat Completions API](https://developers.openai.com/api/reference/resources/chat) · [구조화 출력 가이드](https://developers.openai.com/api/docs/guides/structured-outputs)

## 확인

```sh
curl --fail --silent http://127.0.0.1:8080/api/projects
curl --fail --silent http://127.0.0.1:8080/api/routes
```

`ready: true`가 나오면 브라우저에서 진입점의 흐름을 조회할 수 있습니다. `ready: false`이면 DB 경로와 파일 권한을 확인하고 운영 CLI로 스캔을 실행합니다. 규칙을 갱신할 때는 승인된 소스로 `analyze`를 실행합니다. 재스캔하면 새 그래프로 교체되며 이전 규칙은 초기화됩니다. [운영 CLI 안내](../README.md#운영-cli)

여러 프로젝트를 등록했다면 `/api/routes?project=billing`처럼 명시할 수 있습니다. 목록에 없는 ID는 404를 반환합니다.
