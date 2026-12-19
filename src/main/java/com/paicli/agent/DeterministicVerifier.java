package com.paicli.agent;

import java.util.Locale;
import java.util.regex.Pattern;

/** Cheap, local checks that run before spending another LLM call on review. */
public final class DeterministicVerifier {
    private static final Pattern EXIT_CODE = Pattern.compile("exit code[:：]\\s*(-?\\d+)", Pattern.CASE_INSENSITIVE);

    private DeterministicVerifier() {
    }

    public static Result verify(String task, String result) {
        String description = task == null ? "" : task.trim();
        String output = result == null ? "" : result.trim();
        if (output.isBlank()) {
            return Result.failed("执行结果为空");
        }
        String lower = output.toLowerCase(Locale.ROOT);
        if (lower.startsWith("工具执行失败") || lower.startsWith("工具执行超时")
                || lower.startsWith("❌") || lower.contains("exit code: 1")) {
            return Result.failed("工具结果明确表示执行失败");
        }

        boolean verificationTask = description.contains("测试")
                || description.contains("编译")
                || description.contains("构建")
                || description.toLowerCase(Locale.ROOT).contains("test")
                || description.toLowerCase(Locale.ROOT).contains("build");
        var matcher = EXIT_CODE.matcher(output);
        if (verificationTask && matcher.find()) {
            int exitCode = Integer.parseInt(matcher.group(1));
            return exitCode == 0
                    ? Result.passed("命令退出码为 0")
                    : Result.failed("命令退出码为 " + exitCode);
        }
        if (output.startsWith("文件已写入") || output.startsWith("项目创建成功")) {
            return Result.passed("工具返回确定性成功状态");
        }
        return Result.inapplicable();
    }

    public record Result(boolean applicable, boolean passed, String reason) {
        static Result passed(String reason) {
            return new Result(true, true, reason);
        }

        static Result failed(String reason) {
            return new Result(true, false, reason);
        }

        static Result inapplicable() {
            return new Result(false, false, "");
        }
    }
}
