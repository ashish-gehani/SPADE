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
 * Interprets Google ADK's {@code gcp.vertex.agent.*} attributes for the shared
 * semantic view.
 *
 * <p>Extracts instructions, tool definitions, and messages from ADK request
 * and response documents. Converts their text, function-call, function-response,
 * and file-reference fields to GenAI content parts. Separate tool attributes
 * supply arguments and results.
 *
 * <p>Derived values fill gaps in the semantic view. The original span and
 * its reported attribute values remain unchanged.
 */
final class GoogleAdkNormalizer implements Normalizer {

    private static final String PREFIX = "gcp.vertex.agent.";

    @Override
    public String name() {
        return "google_adk";
    }

    @Override
    public boolean supports(OtlpSpan span) {
        // Recognize ADK by its attribute prefix, legacy provider value, or
        // instrumentation scope.
        for (String key : span.typedAttributes.keySet()) {
            if (key.startsWith(PREFIX)) {
                return true;
            }
        }
        if ("gcp.vertex.agent".equals(span.attributes.get("gen_ai.system"))) {
            return true;
        }
        String scope = span.scopeName == null ? "" : span.scopeName.toLowerCase();
        return scope.contains("google.adk") || scope.startsWith("gcp.vertex.agent");
    }

    @Override
    public void normalize(OtlpSpan span, SemanticView.Builder values) {
        Normalizer.fill(values, Conventions.PROVIDER_NAME,
                values.get("gen_ai.system"), "gen_ai.system");
        // Use known ADK span names to supply a missing operation. An operation
        // already present in the semantic view takes precedence.
        if (Content.absent(values.get(Conventions.OPERATION_NAME))) {
            if ("call_llm".equals(span.name)) {
                values.fill(Conventions.OPERATION_NAME, "generate_content",
                        "span.name");
            } else if ("invocation".equals(span.name)) {
                values.fill(Conventions.OPERATION_NAME, "invoke_workflow",
                        "span.name");
            }
        }

        // Decode request and response documents; other value types are ignored.
        Object request = CanonicalMessages.parsed(values.get(PREFIX + "llm_request"));
        if (request instanceof JSONObject) {
            normalizeRequest((JSONObject) request, values);
        }
        Object response = CanonicalMessages.parsed(
                values.get(PREFIX + "llm_response"));
        if (response instanceof JSONObject) {
            normalizeResponse((JSONObject) response, values);
        }

        // Decode separately reported tool payloads, skipping placeholder values.
        Object arguments = values.get(PREFIX + "tool_call_args");
        if (!Normalizer.placeholder(arguments)) {
            Normalizer.fill(values,
                    Conventions.TOOL_CALL_ARGUMENTS, Content.structured(arguments),
                    PREFIX + "tool_call_args");
        }
        Object result = values.get(PREFIX + "tool_response");
        if (!Normalizer.placeholder(result)) {
            Normalizer.fill(values, Conventions.TOOL_CALL_RESULT,
                    unwrapResult(Content.structured(result)), PREFIX + "tool_response");
        }
    }

    /**
     * Removes one enclosing object whose only field is result.
     *
     * <p>Applied to both tool outputs and function responses in messages so
     * the same returned content can share an Entity. Other structures are
     * left unchanged.
     */
    private Object unwrapResult(Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            if (object.length() == 1 && object.has("result")) {
                return object.opt("result");
            }
        }
        return value;
    }

    /** Fills missing instructions, tool definitions, and input messages from a request. */
    private void normalizeRequest(JSONObject request, SemanticView.Builder values) {
        JSONObject config = request.optJSONObject("config");
        if (config != null) {
            // Configuration supplies system instructions and available tools.
            String instruction = Content.optString(config, "system_instruction");
            if (instruction != null) {
                JSONArray instructions = new JSONArray();
                instructions.put(CanonicalMessages.textPart(instruction));
                Normalizer.fill(values,
                        Conventions.SYSTEM_INSTRUCTIONS, instructions,
                        PREFIX + "llm_request");
            }
            JSONArray declarations = toolDefinitions(config);
            if (declarations.length() > 0) {
                Normalizer.fill(values,
                        Conventions.TOOL_DEFINITIONS, declarations,
                        PREFIX + "llm_request");
            }
        }
        // Preserve the order of request contents, omitting entries that yield
        // no supported message parts.
        JSONArray contents = request.optJSONArray("contents");
        if (contents == null) {
            return;
        }
        JSONArray messages = new JSONArray();
        for (int i = 0; i < contents.length(); i++) {
            JSONObject content = contents.optJSONObject(i);
            if (content == null) {
                continue;
            }
            JSONObject message = CanonicalMessages.message(
                    role(content.optString("role", "user")));
            addParts(message, content.optJSONArray("parts"));
            CanonicalMessages.addMessage(messages, message);
        }
        if (messages.length() > 0) {
            Normalizer.fill(values, Conventions.INPUT_MESSAGES,
                    messages, PREFIX + "llm_request");
        }
    }

    /** Converts response content and its finish reason into an output message. */
    private void normalizeResponse(JSONObject response, SemanticView.Builder values) {
        JSONObject content = response.optJSONObject("content");
        if (content == null) {
            return;
        }
        JSONObject message = CanonicalMessages.outputMessage(
                role(content.optString("role", "model")),
                Content.optString(response, "finish_reason"));
        addParts(message, content.optJSONArray("parts"));
        JSONArray messages = new JSONArray();
        CanonicalMessages.addMessage(messages, message);
        if (messages.length() > 0) {
            Normalizer.fill(values, Conventions.OUTPUT_MESSAGES,
                    messages, PREFIX + "llm_response");
        }
    }

    /**
     * Collects function declarations from the request's tool configurations
     * for the semantic view. Copies names and any reported descriptions or
     * parameter schemas; returns an empty list if no declarations are found.
     */
    private JSONArray toolDefinitions(JSONObject config) {
        JSONArray definitions = new JSONArray();
        JSONArray tools = config.optJSONArray("tools");
        if (tools == null) {
            return definitions;
        }
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.optJSONObject(i);
            JSONArray declarations = tool == null ? null
                    : tool.optJSONArray("function_declarations");
            if (declarations == null) {
                continue;
            }
            for (int j = 0; j < declarations.length(); j++) {
                JSONObject declaration = declarations.optJSONObject(j);
                if (declaration == null) {
                    continue;
                }
                JSONObject definition = new JSONObject();
                Values.putJson(definition, "type", "function");
                Values.putJson(definition, "name",
                        declaration.opt("name"));
                if (declaration.has("description")) {
                    Values.putJson(definition, "description",
                            declaration.opt("description"));
                }
                if (declaration.has("parameters")) {
                    Values.putJson(definition, "parameters",
                            declaration.opt("parameters"));
                }
                definitions.put(definition);
            }
        }
        return definitions;
    }

    /**
     * Appends supported ADK content parts in their reported order. Uses the
     * first recognized field in each part: text, function call, function
     * response, or file data. Non-object and unsupported entries are skipped.
     */
    private void addParts(JSONObject message, JSONArray parts) {
        if (parts == null) {
            return;
        }
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null) {
                continue;
            }
            if (part.has("text")) {
                CanonicalMessages.addPart(message,
                        CanonicalMessages.textPart(part.opt("text")));
                continue;
            }
            JSONObject call = part.optJSONObject("function_call");
            if (call != null) {
                // Retain the call ID, name, and arguments for tool-call mapping.
                CanonicalMessages.addPart(message,
                        CanonicalMessages.toolCallPart(
                                Content.optString(call, "id"),
                                Content.optString(call, "name"),
                                call.opt("args")));
                continue;
            }
            JSONObject result = part.optJSONObject("function_response");
            if (result != null) {
                // Normalize the response wrapper in the same way as the
                // separately reported tool output.
                CanonicalMessages.addPart(message,
                        CanonicalMessages.toolCallResponsePart(
                                Content.optString(result, "id"),
                                unwrapResult(result.opt("response"))));
                continue;
            }
            JSONObject data = CanonicalMessages.firstObject(part,
                    "file_data", "inline_data");
            if (data != null) {
                // Map a file URI when present. Inline bytes are not mapped;
                // uriPart omits entries without a URI.
                CanonicalMessages.addPart(message,
                        CanonicalMessages.uriPart(
                                "document", Content.optString(data, "mime_type"),
                                Content.optString(data, "file_uri")));
            }
        }
    }

    /** Maps ADK's model role to assistant, leaving other roles unchanged. */
    private String role(String role) {
        return "model".equals(role) ? "assistant" : role;
    }
}
