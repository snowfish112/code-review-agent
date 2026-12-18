package com.example.codereviewagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 容器启动冒烟测试。单元测试是手动 new 的，抓不住装配问题——
 * 实际发生过：DiffIgnoreFilter 有两个构造器，Spring 报
 * "No default constructor found"，mvn test 全绿但应用起不来。
 * 这条测试让 mvn test 就能覆盖"整个上下文能不能装配成功"。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ApplicationContextSmokeTest {

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("Spring 上下文可完整装配：核心 Bean 全部就位")
    void contextLoads() {
        assertNotNull(context.getBean("codeReviewService"));
        assertNotNull(context.getBean("diffIgnoreFilter"));
        assertNotNull(context.getBean("evalService"));
        // 关键依赖链：Controller 构造器要的三个 Bean 都得在
        assertTrue(context.containsBean("reviewController"));
    }
}
