#!/bin/sh
# 배포시스템 Tomcat runtime 기본 실행 환경 (config revision 에 포함).
# 앱 이미지는 DEPLOY_HTTP_PORT·CATALINA_OPTS·LD_LIBRARY_PATH 만 ENV 로 지정한다(프로젝트 실행 profile).
CATALINA_OPTS="-Ddeploy.http.port=${DEPLOY_HTTP_PORT:-8080} ${CATALINA_OPTS:-}"
JAVA_OPTS="-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8 -Duser.timezone=${TZ:-Asia/Seoul} -Djava.security.egd=file:/dev/./urandom ${JAVA_OPTS:-}"
UMASK=0027
export CATALINA_OPTS JAVA_OPTS UMASK
