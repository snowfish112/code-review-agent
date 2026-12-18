package com.example.codereviewagent.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;

import java.time.Duration;

/**
 * 模型调用的 HTTP 超时边界。
 * <p>
 * 为什么需要它：Spring AI 的 Ollama 适配默认不设读超时，本地 7B 若卡死/挂起，请求会无限阻塞——
 * 前端进度条永远停在某个阶段、线程一直占着，用户只能重启服务。这里通过 Spring Boot 的
 * {@link RestClientCustomizer} 把 connect/read 超时绑到应用统一构建的 {@code RestClient.Builder}
 * （Spring AI 的 {@code OllamaApiAutoConfiguration} 用的正是它），不改 Spring AI 内部代码。
 * <p>
 * 超时后的「一次重试」由既有 best-of-2 承担：{@code generateComments} 的两次循环各自捕获失败并
 * 记 warn 日志，第一次超时后自动发起第二次，不需要再套一层重试逻辑。
 * <p>
 * 参数默认值依据：connect 5s 足够本机回环/局域网建连；read 300s 覆盖实测最慢的整仓评审单次调用
 * （c09/c10 约 1~2 分钟），同时保证真正挂死时 5 分钟内一定返回错误。要调就改配置，不改代码。
 */
@Configuration
public class ModelClientConfig {

    @Bean
    public RestClientCustomizer modelHttpTimeoutCustomizer(
            @Value("${review.model.connect-timeout:5s}") Duration connectTimeout,
            @Value("${review.model.read-timeout:300s}") Duration readTimeout) {
        return builder -> {
            ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.DEFAULTS
                    .withConnectTimeout(connectTimeout)
                    .withReadTimeout(readTimeout);
            ClientHttpRequestFactory factory = ClientHttpRequestFactories.get(settings);
            builder.requestFactory(factory);
        };
    }
}
