package com.example.codereviewagent.controller;

import com.example.codereviewagent.model.ReviewReport;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常处理：任何未捕获的 RuntimeException 都返回干净的 JSON，
 * 而不是把堆栈作为 500 正文暴露给调用方。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ReviewReport> handleRuntimeException(RuntimeException ex) {
        ReviewReport body = new ReviewReport(
                "服务处理异常：" + ex.getClass().getSimpleName() + " —— " + ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }
}
