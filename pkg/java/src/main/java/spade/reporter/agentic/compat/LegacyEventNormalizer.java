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

import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;

/**
 * Converts legacy GenAI attributes and message events into the shared semantic
 * view.
 *
 * <p>Maps legacy provider and token-count attributes to their current names,
 * collects message events into input and output lists, and translates the
 * operation aliases listed below. Tool executions are handled separately:
 * their event content supplies tool arguments and results.
 *
 * <p>Conversions update the semantic interpretation. The original span and
 * its reported attribute values remain available unchanged.
 */
final class LegacyEventNormalizer implements Normalizer {

    @Override
    public String name() {
        return "legacy_genai";
    }

    /** Operation names recognized here and their GenAI mapping equivalents. */
    static final Map<String, String> OPERATION_ALIASES = java.util.Collections.unmodifiableMap(
            new java.util.LinkedHashMap<String, String>() {
                private static final long serialVersionUID = 1L;
                {
                    // Treat an event-loop cycle as workflow execution.
                    put("execute_event_loop_cycle", "invoke_workflow");
                    // Treat structured-output generation as a chat operation.
                    put("execute_structured_output", "chat");
                    // Distinguish a model request from a chain of operations.
                    put("call_llm", "generate_content");
                    put("chain", "invoke_workflow");
                }
            });

    /** Legacy events collected as input messages, including earlier assistant turns. */
    private static final List<String> MESSAGE_EVENTS = java.util.Arrays.asList(
            "gen_ai.system.message", "gen_ai.user.message",
            "gen_ai.assistant.message", "gen_ai.tool.message");

    @Override
    public boolean supports(OtlpSpan span) {
        // Recognize legacy attribute names, operation aliases, or message events.
        if (span.typedAttributes.containsKey("gen_ai.system")
                || span.typedAttributes.containsKey("gen_ai.usage.prompt_tokens")
                || span.typedAttributes.containsKey("gen_ai.usage.completion_tokens")) {
            return true;
        }
        String operation = span.attributes.get(Conventions.OPERATION_NAME);
        if (operation != null && OPERATION_ALIASES.containsKey(operation)) {
            return true;
        }
        for (String name : MESSAGE_EVENTS) {
            if (!span.eventAttributes(name).isEmpty()) {
                return true;
            }
        }
        if (!span.eventAttributes("gen_ai.choice").isEmpty()) {
            return true;
        }
        // Also handle tool executions whose inference-details events carry
        // message parts that can supply tool-call fields.
        return "execute_tool".equals(operation)
                && !span.eventAttributes(
                        Conventions.INFERENCE_DETAILS_EVENT).isEmpty();
    }

    @Override
    public void normalize(OtlpSpan span, SemanticView.Builder values) {
        // Legacy attributes fill missing provider and token counts without
        // replacing values already present under the current names.
        Normalizer.fill(values, Conventions.PROVIDER_NAME,
                values.get("gen_ai.system"), "gen_ai.system");
        Normalizer.fill(values, "gen_ai.usage.input_tokens",
                values.get("gen_ai.usage.prompt_tokens"),
                "gen_ai.usage.prompt_tokens");
        Normalizer.fill(values, "gen_ai.usage.output_tokens",
                values.get("gen_ai.usage.completion_tokens"),
                "gen_ai.usage.completion_tokens");

        String operation = span.attributes.get(Conventions.OPERATION_NAME);
        String defined = OPERATION_ALIASES.get(operation);
        if (defined != null) {
            // Change the operation used for mapping, retaining its reported
            // name separately in the semantic view.
            values.interpret(Conventions.OPERATION_NAME, defined,
                    Conventions.OPERATION_NAME);
        }

        String effective = Values.valueToString(
                values.get(Conventions.OPERATION_NAME));
        boolean tool = "execute_tool".equals(effective);
        JSONArray inputs = new JSONArray();
        JSONArray outputs = new JSONArray();
        // Read the event array directly to preserve the recorded order of
        // system, user, assistant, and tool messages.
        if (span.events != null) {
            for (int i = 0; i < span.events.length(); i++) {
                JSONObject event = span.events.optJSONObject(i);
                String name = event == null ? "" : event.optString("name", "");
                if (MESSAGE_EVENTS.contains(name)) {
                    addMessage(inputs, roleOf(name),
                            OtlpSpan.attributesOf(event).get("content"), tool);
                }
            }
        }
        // Choice events supply outputs: tool results for tool executions and
        // assistant messages for other operations.
        for (Map<String, Object> event : span.eventAttributes("gen_ai.choice")) {
            Object message = event.containsKey("message") ? event.get("message")
                    : event.get("tool.result");
            if (tool) {
                Normalizer.fill(values,
                        Conventions.TOOL_CALL_RESULT, blockValue(message),
                        "gen_ai.choice");
            } else {
                addMessage(outputs, "assistant", message, false);
            }
        }
        if (tool) {
            // On tool executions, legacy tool-message content supplies arguments.
            // Then use inference-details parts to fill any remaining tool fields.
            for (Map<String, Object> event : span.eventAttributes("gen_ai.tool.message")) {
                Normalizer.fill(values,
                        Conventions.TOOL_CALL_ARGUMENTS,
                        blockValue(event.get("content")), "gen_ai.tool.message");
            }
            normalizeToolMessageLists(span, values);
            return;
        }
        // Event-derived messages fill gaps in the semantic view; existing
        // input and output messages take precedence.
        if (inputs.length() > 0) {
            Normalizer.fill(values, Conventions.INPUT_MESSAGES,
                    inputs, "gen_ai.*.message events");
        }
        if (outputs.length() > 0) {
            Normalizer.fill(values, Conventions.OUTPUT_MESSAGES,
                    outputs, "gen_ai.choice");
        }
    }

    /**
     * Reads tool-call fields from inference-details message lists.
     *
     * <p>Scans both input and output lists. Tool-call parts supply the call ID,
     * tool name, and arguments; response parts supply the call ID and result.
     * Existing semantic values take precedence.
     */
    private void normalizeToolMessageLists(OtlpSpan span,
            SemanticView.Builder values) {
        for (Map<String, Object> event
                : span.eventAttributes(Conventions.INFERENCE_DETAILS_EVENT)) {
            for (String key : new String[]{Conventions.INPUT_MESSAGES,
                    Conventions.OUTPUT_MESSAGES}) {
                Content.MessageList messages =
                        Content.MessageList.of(event.get(key));
                if (messages.malformed) {
                    continue;
                }
                for (Content.Message message : messages.messages) {
                    for (Content.Part part : message.parts) {
                        readToolPart(part, values,
                                Conventions.INFERENCE_DETAILS_EVENT + ":" + key);
                    }
                }
            }
        }
    }

    /** Fills missing tool fields from a call or response part and records its source. */
    private void readToolPart(Content.Part part, SemanticView.Builder values,
            String evidence) {
        if (Conventions.PART_TOOL_CALL.equals(part.type)) {
            Normalizer.fill(values, Conventions.TOOL_CALL_ID,
                    part.string("id"), evidence);
            Normalizer.fill(values, Conventions.TOOL_NAME,
                    part.string("name"), evidence);
            Normalizer.fill(values,
                    Conventions.TOOL_CALL_ARGUMENTS,
                    Content.structured(part.get("arguments")), evidence);
        } else if (Conventions.PART_TOOL_CALL_RESPONSE.equals(part.type)) {
            Normalizer.fill(values, Conventions.TOOL_CALL_ID,
                    part.string("id"), evidence);
            // Decode JSON strings but retain response wrappers. Applying
            // blockValue here could change the content used to match this
            // result to the response in a later model input.
            Normalizer.fill(values, Conventions.TOOL_CALL_RESULT,
                    Content.structured(part.get("response")), evidence);
        }
    }

    /** Maps a legacy message-event name to its role, defaulting to user. */
    private String roleOf(String eventName) {
        if ("gen_ai.system.message".equals(eventName)) {
            return "system";
        }
        if ("gen_ai.assistant.message".equals(eventName)) {
            return "assistant";
        }
        if ("gen_ai.tool.message".equals(eventName)) {
            return "tool";
        }
        return "user";
    }

    /**
     * Converts event content into a message with typed parts. Content may be
     * a block, a block list, or a scalar; messages with no parts are omitted.
     */
    private void addMessage(JSONArray messages, String role, Object content,
            boolean tool) {
        if (Content.absent(content)) {
            return;
        }
        JSONObject message = "assistant".equals(role)
                ? CanonicalMessages.outputMessage(role, null)
                : CanonicalMessages.message(role);
        Object value = Content.structured(content);
        if (value instanceof JSONObject) {
            addBlock(message, (JSONObject) value, role);
        } else if (value instanceof JSONArray) {
            JSONArray blocks = (JSONArray) value;
            for (int i = 0; i < blocks.length(); i++) {
                JSONObject block = blocks.optJSONObject(i);
                if (block != null) {
                    addBlock(message, block, role);
                } else {
                    CanonicalMessages.addPart(message,
                            CanonicalMessages.textPart(blocks.opt(i)));
                }
            }
        } else {
            CanonicalMessages.addPart(message,
                    CanonicalMessages.textPart(value));
        }
        CanonicalMessages.addMessage(messages, message);
    }

    /**
     * Converts a legacy toolUse, toolResult, or text block to a message part.
     * Text in a tool-role message becomes a tool response. Unrecognized blocks
     * are retained as text containing their canonical JSON representation.
     */
    private void addBlock(JSONObject message, JSONObject block, String role) {
        JSONObject toolUse = block.optJSONObject("toolUse");
        if (toolUse != null) {
            CanonicalMessages.addPart(message,
                    CanonicalMessages.toolCallPart(
                            Content.optString(toolUse, "toolUseId"),
                            Content.optString(toolUse, "name"),
                            toolUse.opt("input")));
            return;
        }
        JSONObject toolResult = block.optJSONObject("toolResult");
        if (toolResult != null) {
            CanonicalMessages.addPart(message,
                    CanonicalMessages.toolCallResponsePart(
                            Content.optString(toolResult, "toolUseId"),
                            blockValue(toolResult.opt("content"))));
            return;
        }
        if (block.has("text")) {
            Object text = block.opt("text");
            if ("tool".equals(role)) {
                CanonicalMessages.addPart(message,
                        CanonicalMessages.toolCallResponsePart(null, text));
            } else {
                CanonicalMessages.addPart(message,
                        CanonicalMessages.textPart(text));
            }
            return;
        }
        CanonicalMessages.addPart(message,
                CanonicalMessages.textPart(Values.canonical(block)));
    }

    /**
     * Extracts content from single-element lists and objects containing only
     * text or result. Decodes JSON strings while leaving other structures intact.
     *
     * <p>Removing these legacy wrappers lets the extracted value match the same
     * content reported without a wrapper elsewhere in the trace.
     */
    private Object blockValue(Object content) {
        Object value = Content.structured(content);
        if (value instanceof JSONArray) {
            JSONArray blocks = (JSONArray) value;
            if (blocks.length() == 1) {
                return blockValue(blocks.opt(0));
            }
            return value;
        }
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            if (object.length() == 1 && object.has("text")) {
                return Content.structured(object.opt("text"));
            }
            if (object.length() == 1 && object.has("result")) {
                return Content.structured(object.opt("result"));
            }
        }
        return value;
    }
}
