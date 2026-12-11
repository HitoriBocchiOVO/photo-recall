package com.ysj.photorecall.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 设备注册入参。 */
public record DeviceRegisterReq(
        @NotBlank(message = "不能为空")
        @Size(max = 64, message = "超长")
        String deviceId
) {
}
