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

import org.json.JSONArray;
import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;

/**
 * Interprets AG2 message content for the shared semantic view.
 *
 * <p>Converts OpenAI-compatible {@code content} and {@code tool_calls} fields
 * to the GenAI message structure. Message lists that already contain
 * {@code parts} are left unchanged.
 *
 * <p>For human-input spans, AG2's prompt and response attributes can supply
 * missing input and output messages. The reported operation name is preserved;
 * this normalizer does not classify a human exchange as a model invocation.
 */
final class Ag2Normalizer implements Normalizer {

    @Override
    public String name() {
        return "ag2";
    }

    @Override
    public boolean supports(OtlpSpan span) {
        // A nonempty AG2 span-type attribute identifies spans handled here.
        String type = span.attributes.get("ag2.span.type");
        return type != null && !type.isEmpty();
    }

    @Override
    public String[] internalActivityEvidenceAttributes() {
        // Retain the reported span type for diagnostic Activity annotations.
        return new String[]{"ag2.span.type"};
    }

    @Override
    public void normalize(OtlpSpan span, SemanticView.Builder values) {
        // Convert input and output messages before checking for human input.
        convertMessages(values, Conventions.INPUT_MESSAGES, false);
        convertMessages(values, Conventions.OUTPUT_MESSAGES, true);
        if (!"human_input".equals(span.attributes.get("ag2.span.type"))) {
            return;
        }
        // Use the agent's prompt as an assistant message and the human's reply
        // as a user message. Fill only missing message content, leaving any
        // existing messages and the operation name unchanged.
        Object prompt = values.get("ag2.human_input.prompt");
        if (!Normalizer.placeholder(prompt)) {
            JSONArray messages = new JSONArray();
            JSONObject message = CanonicalMessages.message("assistant");
            CanonicalMessages.addPart(message,
                    CanonicalMessages.textPart(prompt));
            CanonicalMessages.addMessage(messages, message);
            Normalizer.fill(values, Conventions.INPUT_MESSAGES,
                    messages, "ag2.human_input.prompt");
        }
        Object response = values.get("ag2.human_input.response");
        if (!Normalizer.placeholder(response)) {
            JSONArray messages = new JSONArray();
            JSONObject message = CanonicalMessages.outputMessage("user", null);
            CanonicalMessages.addPart(message,
                    CanonicalMessages.textPart(response));
            CanonicalMessages.addMessage(messages, message);
            Normalizer.fill(values, Conventions.OUTPUT_MESSAGES,
                    messages, "ag2.human_input.response");
        }
    }

    /**
     * Converts an OpenAI-compatible message list to GenAI messages with typed
     * parts. The generated flag selects output-message fields and the default
     * role when a message omits one.
     *
     * <p>Updates the semantic interpretation only when conversion produces a
     * nonempty list. If any message already has a parts field, the entire list
     * is left unchanged. The original reported value is retained separately
     * by the semantic view.
     */
    private void convertMessages(SemanticView.Builder values, String key,
            boolean generated) {
        Object value = Content.structured(values.get(key));
        if (!(value instanceof JSONArray)) {
            return;
        }
        JSONArray source = (JSONArray) value;
        JSONArray messages = new JSONArray();
        boolean converted = false;
        for (int i = 0; i < source.length(); i++) {
            JSONObject message = source.optJSONObject(i);
            if (message == null) {
                continue;
            }
            if (message.has("parts")) {
                // Keep the existing list rather than partially converting it.
                return;
            }
            converted = true;
            String role = message.optString("role", generated ? "assistant" : "user");
            JSONObject target = generated
                    ? CanonicalMessages.outputMessage(role,
                            Content.optString(message, "finish_reason"))
                    : CanonicalMessages.message(role);
            Object content = message.opt("content");
            if (!Content.absent(content)) {
                // Tool-role content is a tool response, associated with its
                // call ID when supplied. Other roles carry text content.
                if ("tool".equals(role)) {
                    CanonicalMessages.addPart(target,
                            CanonicalMessages.toolCallResponsePart(
                                    Content.optString(message, "tool_call_id"),
                                    content));
                } else {
                    CanonicalMessages.addPart(target,
                            CanonicalMessages.textPart(content));
                }
            }
            JSONArray calls = message.optJSONArray("tool_calls");
            if (calls != null) {
                // Each function call becomes a part with its ID, name, and
                // arguments; entries without a function object are skipped.
                for (int j = 0; j < calls.length(); j++) {
                    JSONObject call = calls.optJSONObject(j);
                    JSONObject function = call == null ? null
                            : call.optJSONObject("function");
                    if (function != null) {
                        CanonicalMessages.addPart(target,
                                CanonicalMessages.toolCallPart(
                                        Content.optString(call, "id"),
                                        Content.optString(function, "name"),
                                        function.opt("arguments")));
                    }
                }
            }
            // Omit messages that yielded neither content nor tool-call parts.
            CanonicalMessages.addMessage(messages, target);
        }
        if (converted && messages.length() > 0) {
            values.interpret(key, messages, key);
        }
    }
}
