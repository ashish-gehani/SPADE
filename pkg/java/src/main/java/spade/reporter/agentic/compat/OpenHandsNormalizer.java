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

import java.util.Iterator;

import org.json.JSONArray;
import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;

/**
 * Interprets OpenHands Laminar spans and LiteLLM messages for the shared
 * semantic view.
 *
 * <p>Uses Laminar span types and known OpenHands span names to identify
 * operations. Converts message content and tool calls into typed message
 * parts, extracts tool arguments and results from action and observation
 * objects, and reads delegation metadata for parent links across traces.
 *
 * <p>Message conversions update the semantic interpretation. The original
 * span and its reported attribute values remain unchanged.
 */
final class OpenHandsNormalizer implements Normalizer {

    private static final String META = "lmnr.association.properties.metadata.";

    @Override
    public String name() {
        return "openhands";
    }

    @Override
    public boolean supports(OtlpSpan span) {
        // Require a Laminar span type and an OpenHands scope or conversation path.
        if (!span.typedAttributes.containsKey("lmnr.span.type")) {
            return false;
        }
        if (span.scopeName != null
                && span.scopeName.toLowerCase().contains("openhands")) {
            return true;
        }
        String path = span.attributes.get("lmnr.span.path");
        return path != null && path.contains("conversation");
    }

    @Override
    public String applicationMetadataPrefix() {
        // Application metadata is stored under this Laminar attribute prefix.
        return META;
    }

    @Override
    public String[] internalActivityEvidenceAttributes() {
        // Retain the reported type and path for diagnostic Activity annotations.
        return new String[]{"lmnr.span.type", "lmnr.span.path"};
    }

    /**
     * Reads the delegating parent's trace and span IDs for a root conversation
     * span. Returns the pair only when both IDs have supported lengths after
     * normalization; otherwise returns null.
     */
    @Override
    public String[] externalParent(OtlpSpan span) {
        if (!"conversation".equals(span.name) || !span.parentSpanId.isEmpty()) {
            return null;
        }
        String trace = normalizeTraceId(
                span.attributes.get(META + "delegate.parent_trace_id"));
        String parent = normalizeSpanId(
                span.attributes.get(META + "delegate.parent_span_id"));
        return trace == null || parent == null ? null : new String[]{trace, parent};
    }

    /** Removes hyphens and lowercase 0x markers, accepting a 32-character trace ID. */
    private String normalizeTraceId(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.replace("-", "").replace("0x", "");
        return normalized.length() == 32 ? normalized : null;
    }

    /**
     * Removes hyphens and lowercase 0x markers, accepting a 16-character span ID.
     * For a 32-character value, keeps the final 16 characters.
     */
    private String normalizeSpanId(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.replace("-", "").replace("0x", "");
        if (normalized.length() == 32) {
            normalized = normalized.substring(16);
        }
        return normalized.length() == 16 ? normalized : null;
    }

    @Override
    public void normalize(OtlpSpan span, SemanticView.Builder values) {
        // Known span types and names supply an operation only when one is missing.
        String type = span.attributes.get("lmnr.span.type");
        String operation = operationFor(type, span.name);
        if (!operation.isEmpty()) {
            Normalizer.fill(values, Conventions.OPERATION_NAME,
                    operation, "lmnr.span.type/span.name");
        }
        if ("conversation".equals(span.name)) {
            // Prefer the subagent type as the agent name, falling back to the
            // GenAI agent name stored in Laminar metadata.
            String agent = span.attributes.get(META + "subagent_type");
            String agentEvidence = META + "subagent_type";
            if (Normalizer.placeholder(agent)) {
                agent = span.attributes.get(META + "gen_ai.agent.name");
                agentEvidence = META + "gen_ai.agent.name";
            }
            if (!Normalizer.placeholder(agent)) {
                Normalizer.fill(values, Conventions.AGENT_NAME,
                        agent, agentEvidence);
            }
        }

        if ("LLM".equals(type)) {
            convertMessages(values, Conventions.INPUT_MESSAGES, false,
                    Conventions.INPUT_MESSAGES);
            convertMessages(values, Conventions.OUTPUT_MESSAGES, true,
                    Conventions.OUTPUT_MESSAGES);
        } else if ("TOOL".equals(type)) {
            normalizeTool(span, values);
        } else if ("conversation.send_message".equals(span.name)) {
            // Extract the sent message without inferring an operation name for
            // conversation.send_message.
            normalizeSentMessage(values);
        }
    }

    /** Uses the input object's message field as the input-message interpretation. */
    private void normalizeSentMessage(SemanticView.Builder values) {
        Object envelope = CanonicalMessages.parsed(values.get("lmnr.span.input"));
        if (!(envelope instanceof JSONObject)) {
            return;
        }
        Object sent = ((JSONObject) envelope).opt("message");
        if (!(sent instanceof JSONObject)) {
            return;
        }
        JSONArray source = new JSONArray();
        source.put(sent);
        values.interpret(Conventions.INPUT_MESSAGES, source, "lmnr.span.input");
        convertMessages(values, Conventions.INPUT_MESSAGES, false,
                "lmnr.span.input");
    }

    /** Maps known Laminar types and DEFAULT span names to operations. */
    private String operationFor(String type, String name) {
        if ("LLM".equals(type)) {
            return "chat";
        }
        if ("TOOL".equals(type)) {
            return "execute_tool";
        }
        if (!"DEFAULT".equals(type)) {
            return "";
        }
        if ("conversation".equals(name)) {
            return "invoke_agent";
        }
        if ("conversation.run".equals(name) || "agent.step".equals(name)) {
            return "invoke_workflow";
        }
        return "";
    }

    /** Fills missing tool-call fields from metadata, action input, and observation output. */
    private void normalizeTool(OtlpSpan span, SemanticView.Builder values) {
        String callId = span.attributes.get(META + "tool_call_id");
        if (!Normalizer.placeholder(callId)) {
            Normalizer.fill(values, Conventions.TOOL_CALL_ID,
                    callId, META + "tool_call_id");
        }
        Object action = CanonicalMessages.parsed(values.get("lmnr.span.input"));
        if (action instanceof JSONObject) {
            Object arguments = ((JSONObject) action).opt("action");
            if (arguments instanceof JSONObject) {
                Normalizer.fill(values,
                        Conventions.TOOL_CALL_ARGUMENTS,
                        withoutKind((JSONObject) arguments), "lmnr.span.input");
            }
        }
        Object observation = CanonicalMessages.parsed(
                values.get("lmnr.span.output"));
        if (observation instanceof JSONObject) {
            JSONArray content = ((JSONObject) observation).optJSONArray("content");
            // Use the first text part and normalize it as for tool responses
            // in model inputs. Preserve an explicitly reported empty result.
            String result = firstText(content);
            if (result != null) {
                Normalizer.fillReported(values,
                        Conventions.TOOL_CALL_RESULT,
                        truncatedResult(terminalResult(result)), "lmnr.span.output");
            }
        }
    }

    /**
     * Copies action fields except kind and null-valued fields.
     * Removing the action discriminator lets these arguments match the
     * arguments reported in the model's tool call.
     */
    private JSONObject withoutKind(JSONObject action) {
        JSONObject arguments = new JSONObject();
        for (Iterator<?> keys = action.keys(); keys.hasNext();) {
            String key = String.valueOf(keys.next());
            Object value = action.opt(key);
            if (!"kind".equals(key) && value != null && value != JSONObject.NULL) {
                Values.putJson(arguments, key, value);
            }
        }
        return arguments;
    }

    /**
     * Returns text from the first part whose type is text or omitted and that
     * has a text field. Returns null if no such part exists.
     */
    private String firstText(JSONArray content) {
        if (content == null) {
            return null;
        }
        for (int i = 0; i < content.length(); i++) {
            JSONObject part = content.optJSONObject(i);
            if (part != null && "text".equals(part.optString("type", "text"))
                    && part.has("text")) {
                return Values.valueToString(part.opt("text"));
            }
        }
        return null;
    }

    /**
     * Removes a terminal-output suffix containing the expected exit-code,
     * working-directory, and interpreter markers and ending in a closing bracket.
     *
     * <p>Applied to tool outputs and message responses so execution metadata
     * does not prevent matching their content. Strings that fail these checks
     * are left unchanged.
     */
    private String terminalResult(String value) {
        String marker = "\n[The command completed with exit code ";
        int start = value.lastIndexOf(marker);
        if (start < 0) {
            return value;
        }
        String trailer = value.substring(start);
        if (!trailer.contains("\n[Current working directory: ")
                || !trailer.contains("\n[Python interpreter: ")
                || !trailer.contains("\n[Command finished with exit code ")
                || !trailer.endsWith("]")) {
            return value;
        }
        return value.substring(0, start);
    }

    /**
     * Normalizes explicitly marked truncated output for content matching.
     *
     * <p>Keeps the prefix through OpenHands' truncation marker and up to the
     * final 8,192 characters after it. Applying this rule to both tool output
     * and message content allows matching when their retained suffix lengths
     * differ. Unmarked output is left unchanged.
     */
    private String truncatedResult(String value) {
        String marker = "<NOTE>Due to the max output limit, only part of the full "
                + "response has been shown to you.</NOTE>";
        int start = value.indexOf(marker);
        if (start < 0) {
            return value;
        }
        int end = start + marker.length();
        int suffix = Math.max(end, value.length() - 8192);
        return value.substring(0, end) + value.substring(suffix);
    }

    /**
     * Converts LiteLLM messages to typed parts in the semantic view. The
     * generated flag selects output fields and the default message role.
     *
     * <p>If any message already has a parts field, leaves the entire list
     * unchanged. Otherwise replaces the interpretation only when conversion
     * produces at least one message with parts.
     */
    private void convertMessages(SemanticView.Builder values, String key,
            boolean generated, String evidence) {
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
            JSONObject converted_message = generated
                    ? CanonicalMessages.outputMessage(role,
                            Content.optString(message, "finish_reason"))
                    : CanonicalMessages.message(role);
            addContent(converted_message, message, role);
            addToolCalls(converted_message, message);
            CanonicalMessages.addMessage(messages, converted_message);
        }
        if (converted && messages.length() > 0) {
            values.interpret(key, messages, evidence);
        }
    }

    /**
     * Converts text and image entries from a content array, or a single content
     * value. Non-object array entries and unsupported part types are skipped.
     */
    private void addContent(JSONObject target, JSONObject message, String role) {
        Object content = message.opt("content");
        String callId = Content.optString(message, "tool_call_id");
        if (content instanceof JSONArray) {
            JSONArray parts = (JSONArray) content;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null) {
                    continue;
                }
                String type = part.optString("type", "text");
                if ("text".equals(type)) {
                    Object text = part.has("text") ? part.opt("text") : part.opt("content");
                    addTextOrResponse(target, role, callId, text);
                } else if ("image".equals(type) || "image_url".equals(type)) {
                    addImages(target, part);
                }
            }
        } else if (!Content.absent(content)) {
            addTextOrResponse(target, role, callId, content);
        }
    }

    /** Normalizes tool-role text as a call response; other roles produce text parts. */
    private void addTextOrResponse(JSONObject target, String role, String callId,
            Object text) {
        if ("tool".equals(role)) {
            CanonicalMessages.addPart(target,
                    CanonicalMessages.toolCallResponsePart(callId,
                            truncatedResult(terminalResult(
                                    Values.valueToString(text)))));
        } else {
            CanonicalMessages.addPart(target,
                    CanonicalMessages.textPart(text));
        }
    }

    /** Reads image_urls or, if that list is absent, a single url or content value. */
    private void addImages(JSONObject target, JSONObject part) {
        JSONArray urls = part.optJSONArray("image_urls");
        if (urls != null) {
            for (int i = 0; i < urls.length(); i++) {
                addImage(target, urls.opt(i));
            }
            return;
        }
        addImage(target, part.has("url") ? part.opt("url") : part.opt("content"));
    }

    /**
     * Converts a base64 data URL to an image blob part, separating its MIME
     * type from its encoded content. Other nonempty references become URI parts.
     * This method does not decode the base64 content.
     */
    private void addImage(JSONObject target, Object value) {
        if (Content.absent(value)) {
            return;
        }
        String reference = Values.valueToString(value);
        if (reference.startsWith("data:")) {
            int comma = reference.indexOf(',');
            int base64 = reference.indexOf(";base64");
            if (comma > 0 && base64 > 0 && base64 < comma) {
                JSONObject blob = new JSONObject();
                Values.putJson(blob, "type", Conventions.PART_BLOB);
                Values.putJson(blob, "modality", "image");
                Values.putJson(blob, "mime_type",
                        reference.substring("data:".length(), base64));
                Values.putJson(blob, "content", reference.substring(comma + 1));
                CanonicalMessages.addPart(target, blob);
                return;
            }
        }
        CanonicalMessages.addPart(target,
                CanonicalMessages.uriPart("image", null, reference));
    }

    /** Appends function-call parts with their reported IDs, names, and arguments. */
    private void addToolCalls(JSONObject target, JSONObject message) {
        JSONArray calls = message.optJSONArray("tool_calls");
        if (calls == null) {
            return;
        }
        for (int i = 0; i < calls.length(); i++) {
            JSONObject call = calls.optJSONObject(i);
            JSONObject function = call == null ? null : call.optJSONObject("function");
            if (function == null) {
                continue;
            }
            CanonicalMessages.addPart(target,
                    CanonicalMessages.toolCallPart(
                            Content.optString(call, "id"),
                            Content.optString(function, "name"),
                            function.opt("arguments")));
        }
    }
}
