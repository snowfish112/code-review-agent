package com.example.codereviewagent;

import com.example.codereviewagent.model.ReviewReport;
import com.example.codereviewagent.service.CodeReviewService;
import com.example.codereviewagent.service.GitDiffParser;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class CodeReviewAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(CodeReviewAgentApplication.class, args);
    }

    /**
     * 极简 CLI：传入 .diff / .patch 文件即可在控制台查看评审结果。
     * Web 服务依旧会启动（方便同时用 REST）。
     */
    @Bean
    CommandLineRunner cliRunner(GitDiffParser diffParser, CodeReviewService reviewService) {
        return args -> {
            if (args.length > 0 && (args[0].endsWith(".diff") || args[0].endsWith(".patch"))) {
                String diff = diffParser.readDiffFile(args[0]);
                ReviewReport result = reviewService.review(diff);
                System.out.println("===== 评审意见 =====");
                System.out.println(result.reviewComments());
            }
        };
    }
}
