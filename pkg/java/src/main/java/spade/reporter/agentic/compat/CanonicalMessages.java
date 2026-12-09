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
import spade.reporter.otlp.Values;

/**
 * Builds messages and content parts for framework compatibility normalizers.
 *
 * <p>These messages form part of the internal {@link
 * spade.reporter.agentic.semconv.SemanticView SemanticView}. They use the
 * GenAI message structure, including roles and typed content parts, so the
 * mapper can read both normalized and directly reported messages in the same
 * format. The original span remains unchanged.
 */
final class CanonicalMessages {

    private CanonicalMessages() {
    }

    /** Creates a message with the given role and an empty parts array. */
    static JSONObject message(String role) {
        JSONObject message = new JSONObject();
        Values.putJson(message, "role", role);
        Values.putJson(message, "parts", new JSONArray());
        return message;
    }

    /** Creates an output message, including a finish reason when supplied. */
    static JSONObject outputMessage(String role, String finishReason) {
        JSONObject message = message(role);
        if (finishReason != null && !finishReason.isEmpty()) {
            Values.putJson(message, "finish_reason", finishReason);
        }
        return message;
    }

    /** Appends a non-null part to a message created by {@link #message}. */
    static void addPart(JSONObject message, JSONObject part) {
        if (part != null) {
            message.optJSONArray("parts").put(part);
        }
    }

    /** Returns whether the message contains at least one part. */
    static boolean hasParts(JSONObject message) {
        JSONArray parts = message.optJSONArray("parts");
        return parts != null && parts.length() > 0;
    }

    /** Converts present content to a text part; absent content returns null. */
    static JSONObject textPart(Object content) {
        if (Content.absent(content)) {
            return null;
        }
        JSONObject part = new JSONObject();
        Values.putJson(part, "type", Conventions.PART_TEXT);
        Values.putJson(part, "content", Values.valueToString(content));
        return part;
    }

    /** Converts present content to a reasoning part; absent content returns null. */
    static JSONObject reasoningPart(Object content) {
        if (Content.absent(content)) {
            return null;
        }
        JSONObject part = new JSONObject();
        Values.putJson(part, "type", Conventions.PART_REASONING);
        Values.putJson(part, "content", Values.valueToString(content));
        return part;
    }

    /**
     * Creates a tool-call part with an optional ID and arguments.
     * JSON-encoded arguments are decoded when possible, and a missing tool
     * name is represented by an empty string.
     */
    static JSONObject toolCallPart(String id, String name, Object arguments) {
        JSONObject part = new JSONObject();
        Values.putJson(part, "type", Conventions.PART_TOOL_CALL);
        if (id != null && !id.isEmpty()) {
            Values.putJson(part, "id", id);
        }
        Values.putJson(part, "name", name == null ? "" : name);
        if (!Content.absent(arguments)) {
            Values.putJson(part, "arguments", Content.structured(arguments));
        }
        return part;
    }

    /**
     * Creates a tool-response part, decoding JSON-encoded content when possible.
     * Returns null for Java null, but preserves empty strings and JSON null
     * as reported responses.
     */
    static JSONObject toolCallResponsePart(String id, Object response) {
        if (response == null) {
            return null;
        }
        JSONObject part = new JSONObject();
        Values.putJson(part, "type", Conventions.PART_TOOL_CALL_RESPONSE);
        if (id != null && !id.isEmpty()) {
            Values.putJson(part, "id", id);
        }
        Values.putJson(part, "response", Content.structured(response));
        return part;
    }

    /**
     * Creates a URI part with its modality and optional MIME type.
     * Returns null when the URI is missing or empty.
     */
    static JSONObject uriPart(String modality, String mimeType, String uri) {
        if (uri == null || uri.isEmpty()) {
            return null;
        }
        JSONObject part = new JSONObject();
        Values.putJson(part, "type", Conventions.PART_URI);
        Values.putJson(part, "modality", modality);
        if (mimeType != null && !mimeType.isEmpty()) {
            Values.putJson(part, "mime_type", mimeType);
        }
        Values.putJson(part, "uri", uri);
        return part;
    }

    /** Appends a non-null message only if it contains at least one part. */
    static void addMessage(JSONArray messages, JSONObject message) {
        if (message != null && hasParts(message)) {
            messages.put(message);
        }
    }

    /** Returns the first JSON object found in key order, or null if none exists. */
    static JSONObject firstObject(JSONObject source, String... keys) {
        for (String key : keys) {
            JSONObject value = source.optJSONObject(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /**
     * Returns an existing JSON object or array unchanged, or parses a string
     * using {@link Values#parseJson}. Returns null for unsupported input types
     * or strings that the parser cannot decode.
     */
    static Object parsed(Object value) {
        if (value instanceof JSONObject || value instanceof JSONArray) {
            return value;
        }
        if (value instanceof String) {
            return Values.parseJson((String) value);
        }
        return null;
    }
}
