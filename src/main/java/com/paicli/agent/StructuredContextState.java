package com.paicli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic task facts that should survive prose compaction. */
public final class StructuredContextState {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern EXIT_CODE = Pattern.compile("exit code[:：]\\s*(-?\\d+)", Pattern.CASE_INSENSITIVE);
    private final Set<String> readFiles = new LinkedHashSet<>();
    private final Set<String> changedFiles = new LinkedHashSet<>();
    private final Map<String, Integer> commands = new LinkedHashMap<>();
    private final Set<String> completedChecks = new LinkedHashSet<>();
    private long version;

    public synchronized boolean observe(ToolExecutionResult result) {
        if (result == null || result.name() == null) {
            return false;
        }
        boolean changed = false;
        String args = result.argumentsJson() == null ? "" : result.argumentsJson();
        String path = textArg(args, "path");
        switch (result.name()) {
            case "read_file" -> changed = path != null && readFiles.add(path);
            case "write_file" -> changed = path != null && changedFiles.add(path);
            case "execute_command" -> {
                Matcher matcher = EXIT_CODE.matcher(result.result() == null ? "" : result.result());
                if (matcher.find()) {
                    int exit = Integer.parseInt(matcher.group(1));
                    Integer previous = commands.put(args, exit);
                    changed = previous == null || previous != exit;
                    if (exit == 0 && completedChecks.add(commandText(args))) {
                        changed = true;
                    }
                }
            }
            default -> {
            }
        }
        if (changed) {
            version++;
        }
        return changed;
    }

    public synchronized String render() {
        if (readFiles.isEmpty() && changedFiles.isEmpty() && commands.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("<structured_context>\n");
        if (!readFiles.isEmpty()) {
            out.append("read_files: ").append(String.join(", ", readFiles)).append('\n');
        }
        if (!changedFiles.isEmpty()) {
            out.append("changed_files: ").append(String.join(", ", changedFiles)).append('\n');
        }
        if (!commands.isEmpty()) {
            out.append("commands: ");
            commands.forEach((command, exit) -> out.append(commandText(command)).append("(exit=")
                    .append(exit).append(") "));
            out.append('\n');
        }
        if (!completedChecks.isEmpty()) {
            out.append("verified: ").append(String.join(", ", completedChecks)).append('\n');
        }
        return out.append("</structured_context>").toString();
    }

    public synchronized long version() {
        return version;
    }

    private static String textArg(String json, String key) {
        try {
            String value = MAPPER.readTree(json).path(key).asText("").trim();
            return value.isBlank() ? null : value;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String commandText(String json) {
        String command = textArg(json, "command");
        if (command == null) {
            return "command";
        }
        return command.length() > 120 ? command.substring(0, 117) + "..." : command;
    }
}
