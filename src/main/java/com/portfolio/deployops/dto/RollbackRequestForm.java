package com.portfolio.deployops.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class RollbackRequestForm {

    @NotNull(message = "롤백할 이미지 이력을 선택해 주세요.")
    private Long historyId;

    @NotBlank(message = "배포 환경을 선택해 주세요.")
    private String environment;

    @NotBlank(message = "롤백 사유를 입력해 주세요.")
    @Size(min = 5, max = 1000, message = "롤백 사유는 5자 이상 1000자 이하로 입력해 주세요.")
    private String reason;
}
