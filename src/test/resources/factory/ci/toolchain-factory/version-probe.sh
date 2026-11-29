#!/bin/sh
# 조합 이미지 안에서 실제 도구 버전 출력을 모아 JSON 한 줄로 낸다(spec 7.2 "실제 도구 버전 증적").
# 사용(build-toolchain.sh): docker run --rm -i --network none --read-only --cap-drop ALL --security-opt no-new-privileges
#   --user 65534:65534 --tmpfs /tmp -e HOME=/tmp --entrypoint sh <image> -s <FAMILY> [npm|yarn] < version-probe.sh
# 출력: {"family":"...","java":"<base64>","tool":"<base64>"} — 출력 원문은 이미지가 만든 값이라 해석·escape 하지 않고
# base64(각 16KB 이내)로만 전달한다. 판정은 factory 스크립트(1차)와 배포시스템 검증(정본)이 한다. 네트워크·비밀값 없음.
set -eu
family="${1:-}"
encode() { head -c 16384 | base64 | tr -d '\n'; }
if [ "$family" = NODE ]; then java_out="$(node --version 2>&1 | encode)"; else java_out="$(java -version 2>&1 | encode)"; fi
case "$family" in
  MAVEN) tool_out="$(mvn -version 2>&1 | encode)" ;;
  GRADLE)
    probe_home="$(mktemp -d)"
    tool_out="$(GRADLE_USER_HOME="$probe_home" gradle --version --no-daemon 2>&1 | encode)"
    rm -rf "$probe_home" ;;
  TOMCAT_RUNTIME) tool_out="$(catalina.sh version 2>&1 | encode)" ;;
  JDK) tool_out="$(javac -version 2>&1 | encode)" ;;
  JAVA_RUNTIME) tool_out="$(java -version 2>&1 | encode)" ;;
  NODE)
    case "${2:-}" in npm|yarn) manager="$2" ;; *) exit 2 ;; esac
    tool_out="$("$manager" --version 2>&1 | encode)" ;;
  *) echo "지원하지 않는 family: $family" >&2; exit 2 ;;
esac
printf '{"family":"%s","java":"%s","tool":"%s"}\n' "$family" "$java_out" "$tool_out"
