package com.portfolio.deployops.controller;

import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.ServerStatusBoardService;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 인프라 관리 > 서버 상태 보드. 화면이 5초마다 읽는다. 상태를 바꾸지 않는다. */
@RestController
@RequestMapping("/api/v1/server-status")
@RequiredArgsConstructor
public class ServerStatusBoardApiController {
    /**
     * 카드의 시각과 같은 시계·형식으로 "마지막 조회"를 보이게 한다(r17 U01: 브라우저 시각과 서버 시각 혼재).
     * r18 V06: 카드 시각과 이 값 모두 한국 시각(KST) — 로그 조회 화면과 같은 규칙.
     */
    static final String SERVER_TIME_HEADER = "X-Deploy-Server-Time";
    private final ServerStatusBoardService board;

    @GetMapping
    @PreAuthorize("hasAnyRole('OPERATOR','SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<?>> board() {
        return ResponseEntity.ok()
            .header(SERVER_TIME_HEADER, LocalDateTime.now(ServerStatusBoardService.KST).withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
            .body(ApiResponse.ok(board.board()));
    }
}
