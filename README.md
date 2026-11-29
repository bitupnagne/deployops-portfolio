# DeployOps

배포 요청부터 승인, 실행, 상태 확인과 복구까지 연결하는 Java 서버 포트폴리오입니다. 승인 기반 배포 흐름을 권한과 감사 기록으로 묶고, GitLab·Nexus·Nginx·대상 서버 에이전트와 연동합니다.

![Java](https://img.shields.io/badge/Java-21-437291?logo=openjdk&logoColor=white) ![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0-6DB33F?logo=springboot&logoColor=white) ![MyBatis](https://img.shields.io/badge/MyBatis-SQL%20mapper-2b2b2b) ![MariaDB](https://img.shields.io/badge/MariaDB-Flyway-003545?logo=mariadb&logoColor=white) ![GitLab CI](https://img.shields.io/badge/GitLab%20CI-Nexus-FC6D26?logo=gitlab&logoColor=white) ![Docker](https://img.shields.io/badge/Docker-Nginx-2496ED?logo=docker&logoColor=white)

[포트폴리오](https://beom.it/ko#projects) · [Portfolio in English](https://beom.it/en#projects) · [공개 데모](https://deploy.beom.it)

## 주요 기능

- 환경별(TEST·PROD) 배포 요청, 단계별 승인 정책, 실행 이력과 감사 기록
- GitLab 프로젝트·파이프라인·병합 요청(MR) 검토·승인, CI 설정 생성과 점검
- Nexus 저장소, 아티팩트·이미지 이력, 의존성 반입, 백업·격리 복원 요청 관리
- 빌드 환경(JDK·Maven·Gradle·Node 도구 이미지) 목록과 Runner 준비 상태 관리
- WAS 컨테이너와 WEB(Nginx 컨테이너·정적 번들) 배포 단위, 롤링 배포, 실패 복구와 재시도
- Nginx 정책 검토·적용·되돌리기, 인증서 만료 확인
- 대상 서버 에이전트(아웃바운드 폴링) 등록·작업 큐·실행 로그
- 중앙 로그 저장소: 서버·컨테이너 로그 수집, 검색·실시간 보기, 보관 주기, 민감 정보 가림
- AI 도우미(Assistant): 배포 요청 분석, 실패 진단, 로그 감시와 장애 브리핑(외부 모델 연결은 설정에서 선택)
- 역할·프로젝트별 권한, OTP 2차 인증, 선택적 WorkHub SSO·알림 연동
- 공개 데모 모드: 샘플 데이터 조회만 허용하고 실행·외부 연동·예약 작업을 막는 읽기 전용 모드

```mermaid
flowchart LR
  Browser[Browser / Thymeleaf] --> App[Spring Boot / Security]
  App --> DB[(MariaDB / MyBatis / Flyway)]
  App --> Logs[(Central log store)]
  App --> GitLab[GitLab API]
  App --> Nexus[Nexus API]
  App --> AI[AI model endpoint - optional]
  Agents[Target server agents] -->|poll| App
  Agents --> Targets[WAS / WEB containers / Nginx]
```

## 빌드와 테스트

JDK 21과 올바른 `JAVA_HOME`이 필요합니다. Maven Wrapper가 빌드 도구를 준비합니다. 일부 Java 테스트는 JavaScript 검증에 Node.js(22 이상)를, 셸 검증에 Bash를 사용합니다. Windows에서는 Git for Windows의 Bash를 쓸 수 있습니다.

```powershell
.\mvnw.cmd -B -ntp test
node --test src/test/js/*.test.cjs
```

Linux에서는 `sh ./mvnw -B -ntp test`로 실행합니다. 테스트는 H2·가짜 저장소·로컬 HTTP 서버를 사용하며 운영 서버가 필요하지 않습니다. 이 저장소에는 YAML 파일이 없어, CI 파이프라인 템플릿이나 YAML 설정이 필요한 일부 테스트는 건너뜁니다.

## 외부 설정

환경 파일, YAML, 연결 설정과 비밀번호 예제는 제공하지 않습니다. `src/main/resources/application.properties`에는 동작 기본값만 있습니다. DB 접속 정보와 비밀값은 실행 환경의 비밀 저장소나 외부 Spring 설정으로 넣습니다. 아래는 설정 이름입니다.

| 목적 | 설정 이름 |
| --- | --- |
| 전용 DB | `spring.datasource.url`, `spring.datasource.username`, `spring.datasource.password` |
| 최초 관리자 | `app.bootstrap.admin-password`, `BOOTSTRAP_ADMIN_PASSWORD` (기본값 없음) |
| 예제 서버·프로젝트 생성 | `app.bootstrap.sample-data-enabled`, `BOOTSTRAP_SAMPLE_DATA_ENABLED` |
| 비밀값 암호화 | `app.crypto.secret-key`, `app.crypto.key-id`, `app.crypto.previous-keys` (`SECRET_ENCRYPTION_KEY` 등) |
| 선택적 SSO | `app.sso.shared-secret`, `SSO_SHARED_SECRET`, `app.sso.base-url` |
| 중앙 로그 저장 위치 | `deployops.logs.root`, `DEPLOYOPS_LOGS_ROOT` |
| 공개 데모 | `app.public-demo.enabled`, `PORTFOLIO_DEMO_USERNAME`, `PORTFOLIO_DEMO_PASSWORD` |

공개 데모 모드는 마이그레이션 전에 전용 DB 이름(`deployops_demo`)과 데모 계정(12자 이상 비밀번호)을 확인합니다. 데모 계정 정보는 로그인 화면에 공개되므로 일반 관리자 계정과 분리해야 합니다. 고정 비밀번호는 소스에 없습니다.

Flyway 마이그레이션(V1~V70)은 새로 만든 개발 DB를 대상으로 합니다. 기존 설치에 적용하는 업그레이드 묶음이 아닙니다.

## 이 저장소에 없는 것

애플리케이션 소스만 공개합니다. YAML·Docker Compose 파일, 설계 문서, 오프라인 설치기, 대상 서버 에이전트 스크립트, 패치·패키징 도구, 운영 설명서는 포함하지 않습니다. 화면에 나오는 설치·에이전트 안내 문구는 그 구성요소를 전제로 합니다.

## 출처와 라이선스

프로젝트 소스에 대한 새로운 포괄적 사용 허락은 이 저장소에서 부여하지 않습니다. 포함한 서드파티 리소스의 고지와 라이선스는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)에 보존합니다.
