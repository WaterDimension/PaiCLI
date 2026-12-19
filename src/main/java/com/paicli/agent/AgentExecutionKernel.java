package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.runtime.CancellationContext;
import com.paicli.tool.ToolRegistry;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import com.paicli.tool.TurnToolPolicy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared ReAct execution state machine used by the top-level agent, plan tasks,
 * and team workers. Mode-specific code supplies prompt/history/rendering hooks,
 * while continuation, budget checks, policy exposure, and tool execution remain
 * in one place.
 */
public final class AgentExecutionKernel {
    private AgentExecutionKernel() {
    }

    public static Result run(
            LlmClient client,
            ToolRegistry registry,
            List<LlmClient.Message> history,
            AgentBudget budget,
            TurnToolPolicy policy,
            LlmClient.StreamListener listener,
            Hooks hooks) {
        if (client == null || registry == null || history == null || budget == null || policy == null) {
            throw new IllegalArgumentException("execution kernel arguments must not be null");
        }
        Hooks effectiveHooks = hooks == null ? Hooks.NO_OP : hooks;
        LlmClient.StreamListener effectiveListener = listener == null
                ? LlmClient.StreamListener.NO_OP
                : listener;
        StructuredContextState structuredContext = new StructuredContextState();

        while (true) {
            if (CancellationContext.isCancelled()) {
                return Result.cancelled(budget);
            }

            try {
                effectiveHooks.beforeIteration(history, budget);
            } catch (Exception e) {
                return Result.failure(budget, e);
            }

            AgentBudget.ExitReason exitReason = budget.check();
            if (exitReason != AgentBudget.ExitReason.WITHIN_BUDGET) {
                effectiveHooks.onBudgetExit(exitReason, budget);
                return Result.budgetExit(exitReason, budget);
            }

            int iteration = budget.beginIteration();
            try {
                List<LlmClient.Tool> definitions = client.supportsTools() && effectiveHooks.useTools()
                        ? registry.getToolDefinitions()
                        : null;
                TurnToolPolicy.ToolExposure exposure = policy.expose(definitions);
                effectiveHooks.beforeLlm(iteration, exposure);
                LlmClient.ChatResponse response = client.chat(
                        history,
                        exposure.definitions(),
                        effectiveListener);
                budget.recordTokens(response.inputTokens(), response.outputTokens(), response.cachedInputTokens());

                if (!response.hasToolCalls()) {
                    effectiveHooks.onFinal(iteration, response);
                    return Result.completed(response, budget);
                }

                budget.recordToolCalls(response.toolCalls());
                effectiveHooks.onToolCalls(iteration, response, exposure);
                List<ToolInvocation> invocations = new ArrayList<>();
                for (LlmClient.ToolCall call : response.toolCalls()) {
                    invocations.add(new ToolInvocation(
                            call.id(), call.function().name(), call.function().arguments()));
                }
                List<ToolExecutionResult> results = policy.execute(registry, invocations, exposure);
                effectiveHooks.onToolResults(iteration, response, results);
                boolean structuredChanged = false;
                for (ToolExecutionResult result : results) {
                    structuredChanged |= structuredContext.observe(result);
                }
                if (structuredChanged) {
                    String block = structuredContext.render();
                    history.add(LlmClient.Message.user(block));
                    effectiveHooks.onStructuredContext(block, structuredContext.version());
                }
            } catch (IOException e) {
                effectiveHooks.onError(iteration, e);
                return Result.failure(budget, e);
            } catch (RuntimeException e) {
                effectiveHooks.onError(iteration, e);
                return Result.failure(budget, e);
            }
        }
    }

    public interface Hooks {
        Hooks NO_OP = new Hooks() {
        };

        default void beforeIteration(List<LlmClient.Message> history, AgentBudget budget) {
        }

        default boolean useTools() {
            return true;
        }

        default void beforeLlm(int iteration, TurnToolPolicy.ToolExposure exposure) {
        }

        default void onToolCalls(int iteration, LlmClient.ChatResponse response,
                                 TurnToolPolicy.ToolExposure exposure) {
        }

        default void onToolResults(int iteration, LlmClient.ChatResponse response,
                                   List<ToolExecutionResult> results) {
        }

        default void onStructuredContext(String block, long version) {
        }

        default void onFinal(int iteration, LlmClient.ChatResponse response) {
        }

        default void onBudgetExit(AgentBudget.ExitReason reason, AgentBudget budget) {
        }

        default void onError(int iteration, Exception error) {
        }
    }

    public record Result(
            ChatState state,
            LlmClient.ChatResponse response,
            AgentBudget.ExitReason exitReason,
            Exception error,
            AgentBudget budget
    ) {
        static Result completed(LlmClient.ChatResponse response, AgentBudget budget) {
            return new Result(ChatState.COMPLETED, response, AgentBudget.ExitReason.WITHIN_BUDGET, null, budget);
        }

        static Result budgetExit(AgentBudget.ExitReason reason, AgentBudget budget) {
            return new Result(ChatState.BUDGET_EXIT, null, reason, null, budget);
        }

        static Result cancelled(AgentBudget budget) {
            return new Result(ChatState.CANCELLED, null, AgentBudget.ExitReason.WITHIN_BUDGET, null, budget);
        }

        static Result failure(AgentBudget budget, Exception error) {
            return new Result(ChatState.FAILED, null, AgentBudget.ExitReason.WITHIN_BUDGET, error, budget);
        }
    }

    public enum ChatState {
        COMPLETED,
        BUDGET_EXIT,
        CANCELLED,
        FAILED
    }
}
