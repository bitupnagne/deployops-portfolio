Gradle Nexus init script 고정 시험 프로젝트. 외부 차단 Docker 네트워크 + 내부 Nexus group만으로 `gradle war`가 성공해야 한다.
확인 항목: settings dependencyResolutionManagement(PREFER_SETTINGS), 이름이 deployNexus인 외부 저장소 위장, buildSrc,
providedCompile/providedRuntime 전용 의존성의 WAR 포함(DEPLOY_WAR_INCLUDE_PROVIDED=ALL_EXCEPT_CONTAINER), 서블릿 컨테이너 계열(tomcat-embed-el) 제외.
