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
import spade.reporter.otlp.Values;

/**
 * Interprets LangSmith spans and serialized LangChain messages for the shared
 * semantic view.
 *
 * <p>Uses {@code langsmith.span.kind} to supply a missing operation or translate
 * the operation name {@code chain}. For model spans, converts messages in
 * {@code gen_ai.prompt} and {@code gen_ai.completion} into input and output
 * messages. For tool spans, extracts arguments, results, and tool identifiers.
 *
 * <p>Chains are treated as workflows; a chain's name or structure is not used
 * to infer that it is an agent. An explicitly reported operation such as
 * {@code invoke_agent} is preserved. Conversions update the semantic view
 * without changing the original span or its reported attribute values.
 */
final class LangSmithNormalizer implements Normalizer {

    @Override
    public String name() {
        return "langsmith";
    }

    @Override
    public boolean supports(OtlpSpan span) {
        // A nonempty LangSmith span kind identifies spans handled here.
        String kind = span.attributes.get("langsmith.span.kind");
        return kind != null && !kind.isEmpty();
    }

    @Override
    public String[] internalActivityEvidenceAttributes() {
        // Retain the reported run kind for diagnostic Activity annotations.
        return new String[]{"langsmith.span.kind"};
    }

    @Override
    public void normalize(OtlpSpan span, SemanticView.Builder values) {
        Normalizer.fill(values, Conventions.PROVIDER_NAME,
                values.get("gen_ai.system"), "gen_ai.system");
        String kind = span.attributes.get("langsmith.span.kind");
        String operation = span.attributes.get(Conventions.OPERATION_NAME);
        // Use the run kind when the operation is missing or reported as chain.
        // Preserve all other reported operation names.
        if (operation == null || operation.isEmpty() || "chain".equals(operation)) {
            values.interpret(Conventions.OPERATION_NAME,
                    operationFor(kind, operation), "langsmith.span.kind");
        }

        if ("llm".equals(kind)) {
            normalizePrompt(values);
            normalizeCompletion(values);
        } else if ("tool".equals(kind)) {
            normalizeTool(span, values);
        }
    }

    /** Maps known run kinds to operations, otherwise retaining the supplied name. */
    private String operationFor(String kind, String operation) {
        if ("llm".equals(kind)) {
            return "chat";
        }
        if ("tool".equals(kind)) {
            return "execute_tool";
        }
        if ("chain".equals(kind) || "chain".equals(operation)) {
            return "invoke_workflow";
        }
        return operation == null ? "" : operation;
    }

    /** Fills missing input messages from the prompt document's messages field. */
    private void normalizePrompt(SemanticView.Builder values) {
        Object prompt = CanonicalMessages.parsed(values.get("gen_ai.prompt"));
        if (!(prompt instanceof JSONObject)) {
            return;
        }
        JSONArray messages = new JSONArray();
        collect(((JSONObject) prompt).opt("messages"), messages, false);
        if (messages.length() > 0) {
            Normalizer.fill(values, Conventions.INPUT_MESSAGES,
                    messages, "gen_ai.prompt");
        }
    }

    /**
     * Collects output messages from the completion document's generations.
     * Accepts both individual generation objects and arrays of generations,
     * preserving their traversal order. Existing output messages take precedence.
     */
    private void normalizeCompletion(SemanticView.Builder values) {
        Object completion = CanonicalMessages.parsed(
                values.get("gen_ai.completion"));
        if (!(completion instanceof JSONObject)) {
            return;
        }
        JSONArray groups = ((JSONObject) completion).optJSONArray("generations");
        if (groups == null) {
            return;
        }
        JSONArray messages = new JSONArray();
        for (int i = 0; i < groups.length(); i++) {
            Object group = groups.opt(i);
            if (group instanceof JSONArray) {
                JSONArray generations = (JSONArray) group;
                for (int j = 0; j < generations.length(); j++) {
                    JSONObject generation = generations.optJSONObject(j);
                    if (generation != null) {
                        collect(generation.opt("message"), messages, true);
                    }
                }
            } else if (group instanceof JSONObject) {
                collect(((JSONObject) group).opt("message"), messages, true);
            }
        }
        if (messages.length() > 0) {
            Normalizer.fill(values, Conventions.OUTPUT_MESSAGES,
                    messages, "gen_ai.completion");
        }
    }

    /**
     * Fills missing tool fields from the prompt and completion documents.
     * The parsed prompt supplies arguments; the completion's output supplies
     * result content, name, and call ID. The span name is a fallback tool name.
     */
    private void normalizeTool(OtlpSpan span, SemanticView.Builder values) {
        Object prompt = CanonicalMessages.parsed(values.get("gen_ai.prompt"));
        if (prompt != null) {
            Normalizer.fill(values,
                    Conventions.TOOL_CALL_ARGUMENTS, prompt, "gen_ai.prompt");
        }
        Object completion = CanonicalMessages.parsed(
                values.get("gen_ai.completion"));
        JSONObject output = completion instanceof JSONObject
                ? ((JSONObject) completion).optJSONObject("output") : null;
        if (output == null) {
            Normalizer.fill(values, Conventions.TOOL_NAME,
                    span.name, "span.name");
            return;
        }
        JSONObject kwargs = output.optJSONObject("kwargs");
        // Serialized constructors keep their fields in kwargs; plain output
        // objects carry the same fields directly.
        JSONObject fields = kwargs == null ? output : kwargs;
        Normalizer.fill(values, Conventions.TOOL_CALL_RESULT,
                Content.structured(fields.opt("content")), "gen_ai.completion");
        Normalizer.fill(values, Conventions.TOOL_NAME,
                Content.optString(fields, "name"), "gen_ai.completion");
        Normalizer.fill(values, Conventions.TOOL_NAME, span.name,
                "span.name");
        Normalizer.fill(values, Conventions.TOOL_CALL_ID,
                Content.optString(fields, "tool_call_id"), "gen_ai.completion");
    }

    /**
     * Appends messages from LangChain constructor objects or plain message
     * maps, recursively visiting nested arrays in order. Constructor fields
     * are read from kwargs when present.
     *
     * <p>Generated messages include a finish reason when reported. Values that
     * are not message objects and messages with no content parts are omitted.
     */
    private void collect(Object value, JSONArray messages, boolean generated) {
        if (value == null || value == JSONObject.NULL) {
            return;
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                collect(array.opt(i), messages, generated);
            }
            return;
        }
        if (!(value instanceof JSONObject)) {
            return;
        }
        JSONObject constructor = (JSONObject) value;
        JSONObject fields = constructor.optJSONObject("kwargs");
        JSONObject source = fields == null ? constructor : fields;
        String role = role(source, constructorClass(constructor));
        JSONObject message = generated
                ? CanonicalMessages.outputMessage(role, finishReason(source))
                : CanonicalMessages.message(role);

        // Message content may be a single value or a list of content parts.
        Object content = source.opt("content");
        if (content instanceof JSONArray) {
            JSONArray parts = (JSONArray) content;
            for (int i = 0; i < parts.length(); i++) {
                addContentPart(message, parts.opt(i), role, source);
            }
        } else if (!Content.absent(content)) {
            addContentPart(message, content, role, source);
        }

        // Tool calls are reported separately from content; append each call
        // with its ID, name, and arguments.
        JSONArray calls = source.optJSONArray("tool_calls");
        if (calls != null) {
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = calls.optJSONObject(i);
                if (call != null) {
                    CanonicalMessages.addPart(message,
                            CanonicalMessages.toolCallPart(
                                    Content.optString(call, "id"),
                                    Content.optString(call, "name"),
                                    call.opt("args")));
                }
            }
        }
        CanonicalMessages.addMessage(messages, message);
    }

    /**
     * Converts tool-role content to a response part with the message's call ID.
     * For other roles, handles text and image-URL parts; remaining values are
     * represented as text.
     */
    private void addContentPart(JSONObject message, Object item, String role,
            JSONObject source) {
        if ("tool".equals(role)) {
            CanonicalMessages.addPart(message,
                    CanonicalMessages.toolCallResponsePart(
                            Content.optString(source, "tool_call_id"), item));
            return;
        }
        if (item instanceof JSONObject) {
            JSONObject part = (JSONObject) item;
            String type = part.optString("type", "");
            if ("text".equals(type)) {
                CanonicalMessages.addPart(message,
                        CanonicalMessages.textPart(
                                part.has("text") ? part.opt("text") : part.opt("content")));
                return;
            }
            if ("image_url".equals(type)) {
                // Accept either a URL value or an object containing a url field.
                Object image = part.opt("image_url");
                if (image instanceof JSONObject) {
                    image = ((JSONObject) image).opt("url");
                }
                CanonicalMessages.addPart(message,
                        CanonicalMessages.uriPart("image", null,
                                Content.absent(image) ? null
                                        : Values.valueToString(image)));
                return;
            }
        }
        CanonicalMessages.addPart(message,
                CanonicalMessages.textPart(item));
    }

    /** Reads the finish reason from a message's response metadata, if present. */
    private String finishReason(JSONObject source) {
        JSONObject metadata = source.optJSONObject("response_metadata");
        return metadata == null ? null : Content.optString(metadata, "finish_reason");
    }

    /** Returns the last component of a constructor's ID path, or an empty string. */
    private String constructorClass(JSONObject constructor) {
        JSONArray identifier = constructor.optJSONArray("id");
        if (identifier == null || identifier.length() == 0) {
            return "";
        }
        return identifier.optString(identifier.length() - 1, "");
    }

    /**
     * Reads the role from type or role, falling back to a recognized constructor
     * class name. Maps human to user and ai to assistant, preserves other
     * nonempty roles, and defaults to user when no role can be determined.
     */
    private String role(JSONObject source, String constructorClass) {
        String role = source.optString("type", source.optString("role", ""));
        if (role.isEmpty()) {
            if (constructorClass.contains("SystemMessage")) {
                role = "system";
            } else if (constructorClass.contains("HumanMessage")) {
                role = "human";
            } else if (constructorClass.contains("AIMessage")) {
                role = "ai";
            } else if (constructorClass.contains("ToolMessage")) {
                role = "tool";
            }
        }
        if ("human".equals(role)) {
            return "user";
        }
        if ("ai".equals(role)) {
            return "assistant";
        }
        return role.isEmpty() ? "user" : role;
    }
}
