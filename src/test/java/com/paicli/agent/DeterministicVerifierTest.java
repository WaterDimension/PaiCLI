package com.paicli.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeterministicVerifierTest {
    @Test
    void acceptsSuccessfulVerificationCommandWithoutReviewer() {
        DeterministicVerifier.Result result = DeterministicVerifier.verify(
                "运行测试并验证", "命令执行完成 (exit code: 0)\n全部通过");
        assertTrue(result.applicable());
        assertTrue(result.passed());
    }

    @Test
    void rejectsExplicitToolFailure() {
        DeterministicVerifier.Result result = DeterministicVerifier.verify(
                "构建项目", "命令执行完成 (exit code: 2)");
        assertTrue(result.applicable());
        assertFalse(result.passed());
    }

    @Test
    void leavesSemanticAnalysisForReviewer() {
        DeterministicVerifier.Result result = DeterministicVerifier.verify(
                "分析架构", "系统由三个执行路径组成");
        assertFalse(result.applicable());
    }
}
