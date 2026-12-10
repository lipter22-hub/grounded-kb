package com.zhiyuan.kb.common.web;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 最小健康检查接口，用于 Day 0 验证应用启动。
 */
@RestController
public class HealthController {

    /**
     * 返回服务存活状态。
     *
     * @return 固定状态信息
     */
    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP", "service", "grounded-kb");
    }
}
