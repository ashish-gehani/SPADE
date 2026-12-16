/*
 --------------------------------------------------------------------------------
 SPADE - Support for Provenance Auditing in Distributed Environments.
 Copyright (C) 2026 SRI International

 This program is free software: you can redistribute it and/or modify it under
 the terms of the GNU General Public License as published by the Free Software
 Foundation, either version 3 of the License, or (at your option) any later
 version.
 --------------------------------------------------------------------------------
 */
package spade.reporter.agentic.compat;

import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;

/**
 * Interprets Claude Agent SDK and Claude Code tracing for the shared semantic
 * view.
 *
 * <p>Recognizes the Claude Code tracing scope and uses {@code span.type} to
 * identify agent interactions, model requests, and tool executions. Other span
 * types receive no inferred operation, including child spans that measure
 * latency within a tool execution.
 *
 * <p>Reads content from span attributes, tool-output events, and log records
 * matched by {@link ClaudeLogCorrelator}. Derived values fill missing semantic
 * fields and retain their source information. The original telemetry remains
 * unchanged, and these interpretations are distinguished from directly
 * reported GenAI values.
 */
final class ClaudeAgentSdkNormalizer implements Normalizer {

    private static final String SCOPE = "com.anthropic.claude_code.tracing";

    /** Matches API bodies and tool payloads reported in logs to their spans. */
    private final ClaudeLogCorrelator logs;

    ClaudeAgentSdkNormalizer(ClaudeLogCorrelator logs) {
        this.logs = logs;
    }

    @Override
    public String name() {
        return "claude_agent_sdk";
    }

    @Override
    public boolean supports(OtlpSpan span) {
        return SCOPE.equals(span.scopeName);
    }

    @Override
    public void normalize(OtlpSpan span, SemanticView.Builder view) {
        // Infer operations only for these three known span types. Model and
        // tool spans also register for content that may arrive later in logs.
        String type = string(view.get("span.type"));
        if ("interaction".equals(type)) {
            Normalizer.fill(view, Conventions.OPERATION_NAME,
                    "invoke_agent", "span.type");
            inputMessage(view, view.get("user_prompt"), "user_prompt");
        } else if ("llm_request".equals(type)) {
            Normalizer.fill(view, Conventions.OPERATION_NAME,
                    "chat", "span.type");
            logs.register(span, type);
            modelContent(view, logs.bodiesFor(span));
        } else if ("tool".equals(type)) {
            Normalizer.fill(view, Conventions.OPERATION_NAME,
                    "execute_tool", "span.type");
            tool(view, span);
            logs.register(span, type);
            toolContent(view, logs.toolFor(span));
        }

        // Fill provider and identity fields from their reported aliases,
        // preserving the original attributes and recording each source.
        Normalizer.fill(view, Conventions.PROVIDER_NAME,
                view.get("gen_ai.system"),
                "gen_ai.system");
        Normalizer.fill(view, Conventions.CONVERSATION_ID,
                view.get("session.id"),
                "session.id");
        Normalizer.fill(view, Conventions.AGENT_ID,
                view.get("agent_id"), "agent_id");

        // Map token-count aliases without replacing existing GenAI usage values.
        Normalizer.fill(view, "gen_ai.usage.input_tokens",
                view.get("input_tokens"),
                "input_tokens");
        Normalizer.fill(view, "gen_ai.usage.output_tokens",
                view.get("output_tokens"),
                "output_tokens");
        Normalizer.fill(view,
                "gen_ai.usage.cache_read.input_tokens",
                view.get("cache_read_tokens"), "cache_read_tokens");
        Normalizer.fill(view,
                "gen_ai.usage.cache_write.input_tokens",
                view.get("cache_creation_tokens"), "cache_creation_tokens");

        Object error = view.get("error");
        if (!Normalizer.placeholder(error)) {
            Normalizer.fill(view, "error.message", error, "error");
        }
    }

    /** Fills tool identity, command arguments, and results from span data and events. */
    private void tool(SemanticView.Builder view, OtlpSpan span) {
        Normalizer.fill(view, Conventions.TOOL_NAME,
                view.get("tool_name"), "tool_name");
        Normalizer.fill(view, Conventions.TOOL_CALL_ID,
                view.get("tool_use_id"),
                "tool_use_id");

        Object command = view.get("full_command");
        String commandEvidence = "full_command";
        Object output = null;
        String outputEvidence = null;
        // Prefer full_command over event commands. For output, use the last
        // tool.output event that contains an output field, even if it is empty.
        for (Map<String, Object> event : span.eventAttributes("tool.output")) {
            if (Normalizer.placeholder(command)
                    && !Normalizer.placeholder(
                            event.get("bash_command"))) {
                command = event.get("bash_command");
                commandEvidence = "tool.output:bash_command";
            }
            if (event.containsKey("output")) {
                output = event.get("output");
                outputEvidence = "tool.output:output";
            }
        }
        if (!Normalizer.placeholder(command)) {
            // Represent a shell command using the tool's command argument field.
            JSONObject arguments = new JSONObject();
            Values.putJson(arguments, "command", command);
            Normalizer.fill(view,
                    Conventions.TOOL_CALL_ARGUMENTS, arguments,
                    commandEvidence);
        }
        if (outputEvidence != null) {
            Normalizer.fillReported(view,
                    Conventions.TOOL_CALL_RESULT, output,
                    outputEvidence);
        }
    }

    /**
     * Fills input messages and system instructions from a matched API request,
     * and output messages from its response. Either body may be unavailable.
     * Existing semantic values take precedence.
     */
    private void modelContent(SemanticView.Builder view, JSONObject[] bodies) {
        JSONObject request = bodies[0];
        JSONObject response = bodies[1];
        if (request != null) {
            JSONArray input = new JSONArray();
            JSONArray messages = request.optJSONArray("messages");
            for (int i = 0; messages != null && i < messages.length(); i++) {
                JSONObject source = messages.optJSONObject(i);
                if (source == null) {
                    continue;
                }
                JSONObject message = CanonicalMessages.message(source.optString("role", "user"));
                addBlocks(message, source.opt("content"));
                CanonicalMessages.addMessage(input, message);
            }
            Normalizer.fill(view, Conventions.INPUT_MESSAGES, input, "log:api_request_body");
            // System content is separate from the request's conversation messages.
            Object system = request.opt("system");
            Object text = system == null ? null : ClaudeLogCorrelator.text(system);
            if (!Normalizer.placeholder(text)) {
                JSONArray instructions = new JSONArray();
                instructions.put(CanonicalMessages.textPart(text));
                Normalizer.fill(view, Conventions.SYSTEM_INSTRUCTIONS, instructions, "log:api_request_body");
            }
        }
        if (response != null) {
            // Use the API stop reason as the output message's finish reason.
            JSONObject message = CanonicalMessages.outputMessage(
                    response.optString("role", "assistant"), response.optString("stop_reason", null));
            addBlocks(message, response.opt("content"));
            JSONArray output = new JSONArray();
            CanonicalMessages.addMessage(output, message);
            Normalizer.fill(view, Conventions.OUTPUT_MESSAGES, output, "log:api_response_body");
        }
    }

    /**
     * Converts strings and supported Messages API blocks to typed message parts.
     * Handles text, thinking, tool use, and tool results. Omits thinking whose
     * value is exactly {@code <REDACTED>}, along with unsupported block types.
     */
    private static void addBlocks(JSONObject message, Object content) {
        if (content instanceof String) {
            CanonicalMessages.addPart(message, CanonicalMessages.textPart(content));
            return;
        }
        if (!(content instanceof JSONArray)) {
            return;
        }
        JSONArray blocks = (JSONArray) content;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null) {
                continue;
            }
            String kind = block.optString("type");
            if ("text".equals(kind)) {
                CanonicalMessages.addPart(message, CanonicalMessages.textPart(block.opt("text")));
            } else if ("thinking".equals(kind)) {
                Object thinking = block.opt("thinking");
                if (!"<REDACTED>".equals(thinking)) {
                    CanonicalMessages.addPart(message, CanonicalMessages.reasoningPart(thinking));
                }
            } else if ("tool_use".equals(kind)) {
                CanonicalMessages.addPart(message, CanonicalMessages.toolCallPart(
                        block.optString("id", null), block.optString("name", null), block.opt("input")));
            } else if ("tool_result".equals(kind)) {
                // Use the same text extraction as the correlator's tool output
                // so the response in the conversation can match that output.
                CanonicalMessages.addPart(message, CanonicalMessages.toolCallResponsePart(
                        block.optString("tool_use_id", null), ClaudeLogCorrelator.text(block.opt("content"))));
            }
        }
    }

    /**
     * Fills missing tool payloads from correlated logs after span and event data
     * have been considered. Explicitly reported empty output is retained.
     */
    private void toolContent(SemanticView.Builder view, ClaudeLogCorrelator.ToolOutcome outcome) {
        if (outcome == null) {
            return;
        }
        if (!Normalizer.placeholder(outcome.input)) {
            Normalizer.fill(view, Conventions.TOOL_CALL_ARGUMENTS,
                    Content.structured(outcome.input), "log:tool_result:tool_input");
        }
        if (outcome.outputReported) {
            Normalizer.fillReported(view, Conventions.TOOL_CALL_RESULT,
                    outcome.output, "log:api_request_body:tool_result");
        }
        // Log enrichment supplies payload content, including reported error text.
        // Log-only failure flags do not change the Activity's annotations, which
        // may already have been emitted before the log arrived.
    }

    /** Uses a non-placeholder prompt to fill missing input messages with one user turn. */
    private void inputMessage(SemanticView.Builder view, Object prompt,
            String evidence) {
        if (Normalizer.placeholder(prompt)) {
            return;
        }
        JSONArray messages = new JSONArray();
        JSONObject message = CanonicalMessages.message("user");
        CanonicalMessages.addPart(message,
                CanonicalMessages.textPart(prompt));
        CanonicalMessages.addMessage(messages, message);
        Normalizer.fill(view, Conventions.INPUT_MESSAGES,
                messages, evidence);
    }

    /** Converts a present value to a string, returning null for absent content. */
    private static String string(Object value) {
        return Content.absent(value) ? null : Values.valueToString(value);
    }

    @Override
    public String[] internalActivityEvidenceAttributes() {
        // Select reported diagnostic fields without retaining large content payloads.
        return new String[]{
                "span.type", "session.id", "model", "llm_request.context",
                "query_source", "agent_id", "parent_agent_id", "success",
                "input_tokens", "output_tokens", "cache_read_tokens",
                "cache_creation_tokens", "request_id", "stop_reason",
                "tool_name", "tool_use_id", "decision", "source"
        };
    }
}
