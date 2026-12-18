package com.example.codereviewagent.service;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Git / diff 解析服务。
 * 负责把"代码变更"变成文本喂给 LLM，并控制上下文窗口（只喂变更及关联函数）。
 */
@Service
public class GitDiffParser {

    /**
     * 解析指定仓库「工作区 vs HEAD」的未提交变更，返回拼接的 diff 文本。
     * 注意：JGit 的 DiffCommand 默认对比 索引与工作区；如需"工作区未暂存"差异，
     */
    public String getUncommittedDiff(String repoPath) {
        try (Repository repo = new FileRepositoryBuilder()
                .setGitDir(Path.of(repoPath, ".git").toFile())
                .build();
             Git git = new Git(repo)) {

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            git.diff()
                    .setShowNameOnly(false)
                    .setOutputStream(out)   // 让 JGit 自己输出 patch，内部带工作区内容源
                    .call();
            return out.toString(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("解析 Git diff 失败: " + e.getMessage(), e);
        }
    }

    /** 列出变更文件清单（用于裁剪上下文窗口 / 只评审 Java 文件等） */
    public List<String> getChangedFiles(String repoPath) {
        try (Repository repo = new FileRepositoryBuilder()
                .setGitDir(Path.of(repoPath, ".git").toFile())
                .build();
             Git git = new Git(repo)) {
            Status status = git.status().call();
            List<String> files = new ArrayList<>();
            files.addAll(status.getModified());
            files.addAll(status.getAdded());
            files.addAll(status.getUntracked());
            return files;
        } catch (Exception e) {
            throw new RuntimeException("读取 Git 状态失败: " + e.getMessage(), e);
        }
    }

    /** 直接读取一个 .diff / .patch 文本文件（CLI 模式用） */
    public String readDiffFile(String filePath) {
        try {
            return Files.readString(Path.of(filePath), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("读取 diff 文件失败: " + e.getMessage(), e);
        }
    }
}