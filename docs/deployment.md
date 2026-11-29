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

## 확인

```sh
curl --fail --silent http://127.0.0.1:8080/api/routes
```

`ready: true`가 나오면 브라우저에서 API 흐름을 조회할 수 있습니다. `ready: false`이면 DB 경로와 파일 권한을 확인하고 운영 CLI로 스캔을 실행합니다. 규칙을 갱신할 때는 승인된 소스로 `extract-rules`를 실행합니다. 재스캔하면 새 그래프로 교체되며 이전 규칙은 초기화됩니다. [운영 CLI 안내](../README.md#운영-cli)
