package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** npm은 별도 binding을 사용한다. CI는 이 읽기 URL과 보호된 DEPLOYOPS_NPM_TOKEN만 소비한다. */
@Service
@RequiredArgsConstructor
public class NexusNpmBuildService {
    private final NexusMetadataService nexus;
    private final SystemSettingService settings;
    private final ProjectPermissionService permissions;
    private final AuditLogService audit;
    public record Binding(String hosted,String readRepository,String registryUrl,String credentialVariable,String message) {}
    private String key(Long projectId){return "nexus.dependency."+projectId+".";}
    public Map<String,Object> catalog(Long projectId,String query,String cursor,SecurityUserDetails actor)throws Exception {
        permissions.assertPermission(actor,projectId,ProjectPermissionType.PROJECT_VIEW);
        String hosted=settings.get(key(projectId)+"npm-hosted","");nexus.assertNpmRepository(hosted);
        String q=query==null?"":query.trim();if(!q.matches("[A-Za-z0-9@/._:+-]{0,200}"))throw new IllegalArgumentException("npm 검색어를 확인하세요.");
        String token=null;
        if(cursor!=null&&!cursor.isBlank()) {
            try {
                if(cursor.length()>12000)throw new IllegalArgumentException();
                var value=new tools.jackson.databind.ObjectMapper().readValue(Base64.getUrlDecoder().decode(cursor),Map.class);
                if(!String.valueOf(projectId).equals(value.get("project"))||!hosted.equals(value.get("repository"))||!q.equals(value.get("q")))throw new IllegalArgumentException();
                token=(String)value.get("token");
            }catch(Exception invalid){throw new IllegalArgumentException("다른 프로젝트·저장소·검색어의 npm 다음 목록을 사용할 수 없습니다.");}
        }
        var page=nexus.dependencyComponentPage(hosted,token,q.isBlank()?Map.of():Map.of("q",q),"npm");
        List<?> items=page.get("items")instanceof List<?> rows?rows.stream().filter(row->row instanceof Map<?,?> m&&hosted.equals(m.get("repository"))&&"npm".equals(m.get("format"))).toList():List.of();
        String next=page.get("continuationToken")instanceof String t&&!t.isBlank()?Base64.getUrlEncoder().withoutPadding().encodeToString(new tools.jackson.databind.ObjectMapper()
            .writeValueAsBytes(Map.of("project",String.valueOf(projectId),"repository",hosted,"q",q,"token",t))):"";
        return Map.of("items",items,"nextCursor",next,"repository",hosted,"source","NEXUS","observedAt",java.time.Instant.now().toString(),"deleteSupported",true,
            "notice","현재 Nexus 내용입니다. 반입 이력이나 미사용 판정이 아닙니다. npm 삭제는 다른 사용자의 명시적 승인 후 특정 hosted의 버전 전체에만 적용합니다.");
    }
    public Map<String,Object> configuration(Long projectId,SecurityUserDetails actor)throws Exception {
        permissions.assertPermission(actor,projectId,ProjectPermissionType.CI_VARIABLE_MANAGE);
        return Map.of("binding",new Binding(settings.get(key(projectId)+"npm-hosted",""),settings.get(key(projectId)+"npm-read-repository",""),
            settings.get(key(projectId)+"npm-registry",""),"DEPLOYOPS_NPM_TOKEN","빈 캐시 CI로 실제 설치와 빌드를 확인하세요."),
            "canManage",actor!=null&&"SUPER_ADMIN".equals(actor.getRole()),
            "repositories",nexus.listRepositories("npm").stream().filter(r->Set.of("hosted","group").contains(String.valueOf(r.get("type")))).toList());
    }
    @Transactional
    public Binding apply(Long projectId,String hosted,String readRepository,String reason,SecurityUserDetails actor)throws Exception {
        if(actor==null||!"SUPER_ADMIN".equals(actor.getRole()))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"최고 관리자만 npm 저장소 연결을 변경할 수 있습니다.");
        permissions.assertPermission(actor,projectId,ProjectPermissionType.CI_VARIABLE_MANAGE);
        if(reason==null||reason.isBlank()||reason.length()>200)throw new IllegalArgumentException("변경 사유는 1~200자로 입력하세요.");
        NexusDependencyPolicy.repository(hosted);NexusDependencyPolicy.repository(readRepository);
        nexus.assertNpmReadRepository(hosted,readRepository);
        String url=nexus.runnerMavenBaseUrl()+"/repository/"+readRepository+"/";
        // URL에 자격 증명이 섞이거나 잘못된 Runner route가 들어가지 않게 기존 endpoint 검증을 재사용한다.
        NexusMavenEndpoint.resolve(nexus.runnerMavenBaseUrl(),nexus.dependencyBaseUrl());
        audit.recordCurrentRequired("프로젝트 npm 빌드 연결","Project",projectId.toString(),hosted+" -> "+readRepository+" reason="+reason.trim(),AuditResult.SUCCESS);
        settings.saveAll("nexus-project-repositories",Map.of(key(projectId)+"npm-hosted",hosted,key(projectId)+"npm-read-repository",readRepository,key(projectId)+"npm-registry",url));
        return new Binding(hosted,readRepository,url,"DEPLOYOPS_NPM_TOKEN","승인된 Node CI가 이 저장소를 사용합니다. 토큰은 보호 CI 변수로 별도 등록하고 빈 캐시 설치로 검증하세요.");
    }
}
