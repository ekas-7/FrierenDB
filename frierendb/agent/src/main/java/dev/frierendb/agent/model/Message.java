package dev.frierendb.agent.model;

import java.util.List;

public sealed interface Message {

    record SystemMessage(String content) implements Message {}

    record UserMessage(String content) implements Message {}

    /**
     * {@code content} may be null when the model only requested tools. {@code providerState} is copied
     * from the {@link ModelResponse.ToolRequest} it records.
     */
    record AssistantMessage(String content, List<ToolCall> toolCalls, String providerState) implements Message {
        public AssistantMessage {
            toolCalls = List.copyOf(toolCalls);
        }

        public AssistantMessage(String content, List<ToolCall> toolCalls) {
            this(content, toolCalls, null);
        }
    }

    record ToolResultMessage(String toolCallId, String content) implements Message {}
}
