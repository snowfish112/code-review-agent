package com.example.codereviewagent.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 文档元信息。接口能力本就由 14 个 REST 端点露全，缺的只是「别人怎么知道有什么」——
 * 有了 /v3/api-docs 与 /swagger-ui.html，接入方不必先读 README 拼参数。
 * 只读文档，不改变任何评审行为。
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI codeReviewAgentOpenApi() {
        return new OpenAPI().info(new Info()
                .title("Code Review Agent API")
                .version("0.1.0")
                .description("本地 7B 模型驱动的 Java 代码评审服务：提交 diff 或仓库路径得到"
                        + "「生成 → 确定性校验 → 分区呈现」的报告；配套埋雷评测、采纳反馈、"
                        + "人工误报标注与 token 账本。默认只监听 127.0.0.1，无鉴权，勿直接暴露公网。"));
    }
}
