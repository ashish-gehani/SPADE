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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.json.JSONArray;
import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.otlp.OtlpLogRecord;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;

/**
 * Matches Claude Code log content to model-request and tool spans.
 *
 * <p>Accepts records from {@code com.anthropic.claude_code.events}:
 *
 * <ul>
 *   <li>{@code api_request_body} and {@code api_response_body}: matches a body
 *       to a model request under the same interaction using the record's
 *       timestamp. Matching includes the request interval and
 *       {@value #RESPONSE_TOLERANCE_NANOS} ns after its end. Rejects matches
 *       that are ambiguous among the currently retained spans or bodies.</li>
 *   <li>{@code tool_result}: records tool input by call ID. Tool output is
 *       extracted separately from {@code tool_result} blocks in API request
 *       bodies, using the same call ID.</li>
 * </ul>
 *
 * <p>Retains spans and logs so either can arrive first. When a log changes
 * the content available for a registered span, {@link #accept} returns the
 * span for mapping again. Each index retains at most {@value #CAPACITY} keys;
 * eviction can prevent later matches. Lists grouped under an interaction key
 * are not separately capped.
 */
final class ClaudeLogCorrelator {

    static final String EVENT_SCOPE = "com.anthropic.claude_code.events";
    /** Extra time allowed after a model request ends when matching body records. */
    static final long RESPONSE_TOLERANCE_NANOS = 1_000_000L;
    /** Maximum number of keys in each access-ordered index. */
    private static final int CAPACITY = 10_000;

    /** A parsed request or response body and its log timestamp in nanoseconds. */
    private static final class Body {
        final long time;
        final boolean request;
        final JSONObject json;

        Body(long time, boolean request, JSONObject json) {
            this.time = time;
            this.request = request;
            this.json = json;
        }
    }

    /** Tool input and output collected from logs with the same call ID. */
    static final class ToolOutcome {
        Object input;
        Object output;
        /** Distinguishes an explicitly reported output from one not yet observed. */
        boolean outputReported;
    }

    /** Model spans grouped by their parent interaction's trace and span IDs. */
    private final Map<String, List<OtlpSpan>> calls = bounded();
    /** Body records grouped by the interaction IDs reported on the logs. */
    private final Map<String, List<Body>> bodies = bounded();
    /** Tool spans and collected payloads, indexed by tool-call ID. */
    private final Map<String, OtlpSpan> toolSpans = bounded();
    private final Map<String, ToolOutcome> tools = bounded();
    /** Content-availability flags recorded when each span was last registered. */
    private final Map<String, String> mapped = bounded();

    /** Creates an index that evicts its least recently accessed key past capacity. */
    private static <V> Map<String, V> bounded() {
        return new LinkedHashMap<String, V>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > CAPACITY;
            }
        };
    }

    /** Registers a model or tool span and records its current content availability. */
    synchronized void register(OtlpSpan span, String type) {
        if ("llm_request".equals(type)) {
            List<OtlpSpan> list = calls.computeIfAbsent(interaction(span.traceId, span.parentSpanId),
                    k -> new ArrayList<>());
            // Re-registering a span refreshes its entry without duplicating it.
            list.removeIf(s -> s.key().equals(span.key()));
            list.add(span);
        } else if ("tool".equals(type)) {
            String id = toolCallId(span);
            if (id != null) {
                toolSpans.put(id, span);
            }
        } else {
            return;
        }
        mapped.put(span.key(), signature(span, type));
    }

    /**
     * Stores a supported log record and returns registered spans whose
     * content-availability flags changed. The caller maps those spans again
     * and re-registers them to refresh the flags.
     */
    synchronized List<OtlpSpan> accept(OtlpLogRecord record) {
        if (!EVENT_SCOPE.equals(record.scopeName)) {
            return Collections.emptyList();
        }
        String event = string(record.typedAttributes.get("event.name"));
        List<OtlpSpan> touched = new ArrayList<>();
        if ("api_request_body".equals(event) || "api_response_body".equals(event)) {
            Object parsed = Content.structured(record.typedAttributes.get("body"));
            if (!(parsed instanceof JSONObject)) {
                return Collections.emptyList();
            }
            boolean request = "api_request_body".equals(event);
            String key = interaction(record.traceId, record.spanId);
            bodies.computeIfAbsent(key, k -> new ArrayList<>())
                    .add(new Body(record.timeUnixNano, request, (JSONObject) parsed));
            touched.addAll(calls.getOrDefault(key, Collections.emptyList()));
            if (request) {
                // A later model request can also reveal earlier tool outputs.
                for (String id : toolResults((JSONObject) parsed)) {
                    if (toolSpans.containsKey(id)) {
                        touched.add(toolSpans.get(id));
                    }
                }
            }
        } else if ("tool_result".equals(event)) {
            String id = string(record.typedAttributes.get("tool_use_id"));
            if (id == null) {
                return Collections.emptyList();
            }
            ToolOutcome outcome = tools.computeIfAbsent(id, k -> new ToolOutcome());
            Object input = record.typedAttributes.get("tool_input");
            if (!Normalizer.placeholder(input)) {
                outcome.input = input;
            }
            if (toolSpans.containsKey(id)) {
                touched.add(toolSpans.get(id));
            }
        }
        List<OtlpSpan> changed = new ArrayList<>();
        // Return each affected span once, only if its availability changed
        // since registration. Signatures track presence, not payload equality.
        for (OtlpSpan span : touched) {
            String type = string(span.typedAttributes.get("span.type"));
            String now = signature(span, type);
            if (!changed.contains(span) && !Objects.equals(now, mapped.get(span.key()))) {
                changed.add(span);
            }
        }
        return changed;
    }

    /** Returns [request, response] for a model span; either entry may be null. */
    synchronized JSONObject[] bodiesFor(OtlpSpan call) {
        return new JSONObject[]{body(call, true), body(call, false)};
    }

    /** Returns collected tool content by call ID, or null if none is available. */
    synchronized ToolOutcome toolFor(OtlpSpan tool) {
        String id = toolCallId(tool);
        return id == null ? null : tools.get(id);
    }

    /** Finds one body of the requested kind that matches only this known model span. */
    private JSONObject body(OtlpSpan call, boolean request) {
        List<Body> candidates = bodies.get(interaction(call.traceId, call.parentSpanId));
        if (candidates == null) {
            return null;
        }
        List<OtlpSpan> siblings = calls.getOrDefault(interaction(call.traceId, call.parentSpanId),
                Collections.singletonList(call));
        JSONObject found = null;
        for (Body body : candidates) {
            if (body.request != request || !inside(body.time, call)) {
                continue;
            }
            for (OtlpSpan other : siblings) {
                if (!other.key().equals(call.key()) && inside(body.time, other)) {
                    return null; // The timestamp also matches another retained span.
                }
            }
            if (found != null) {
                return null; // Multiple bodies of this kind match the span.
            }
            found = body.json;
        }
        return found;
    }

    /** Tests the inclusive span interval extended by the body-log tolerance. */
    private static boolean inside(long time, OtlpSpan span) {
        return time >= span.startTimeUnixNano && time <= span.endTimeUnixNano + RESPONSE_TOLERANCE_NANOS;
    }

    /** Summarizes which request/response or tool input/output payloads are available. */
    private String signature(OtlpSpan span, String type) {
        if ("llm_request".equals(type)) {
            JSONObject[] b = bodiesFor(span);
            return (b[0] != null) + "/" + (b[1] != null);
        }
        ToolOutcome outcome = toolFor(span);
        if (outcome == null) {
            return "none";
        }
        return (outcome.input != null) + "/" + outcome.outputReported;
    }

    /**
     * Collects tool outputs from request-message blocks and returns their call IDs.
     * The first observed result for each ID is retained, including empty output.
     */
    private List<String> toolResults(JSONObject request) {
        List<String> ids = new ArrayList<>();
        JSONArray messages = request.optJSONArray("messages");
        for (int m = 0; messages != null && m < messages.length(); m++) {
            JSONObject message = messages.optJSONObject(m);
            JSONArray content = message == null ? null : message.optJSONArray("content");
            for (int c = 0; content != null && c < content.length(); c++) {
                JSONObject block = content.optJSONObject(c);
                if (block == null || !"tool_result".equals(block.optString("type"))) {
                    continue;
                }
                String id = block.optString("tool_use_id", null);
                if (id == null) {
                    continue;
                }
                ToolOutcome outcome = tools.computeIfAbsent(id, k -> new ToolOutcome());
                if (!outcome.outputReported) {
                    outcome.output = text(block.opt("content"));
                    outcome.outputReported = true;
                }
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * Concatenates text blocks without separators, ignoring other block types.
     * Non-array values are converted to strings; Java or JSON null becomes empty text.
     */
    static Object text(Object content) {
        if (content instanceof JSONArray) {
            StringBuilder text = new StringBuilder();
            JSONArray blocks = (JSONArray) content;
            for (int i = 0; i < blocks.length(); i++) {
                JSONObject block = blocks.optJSONObject(i);
                if (block != null && "text".equals(block.optString("type"))) {
                    text.append(block.optString("text", ""));
                }
            }
            return text.toString();
        }
        return content == null || content == JSONObject.NULL ? "" : Values.valueToString(content);
    }

    /** Reads tool_use_id, falling back to the GenAI tool-call ID. */
    private static String toolCallId(OtlpSpan span) {
        String id = string(span.typedAttributes.get("tool_use_id"));
        return id != null ? id : string(span.typedAttributes.get("gen_ai.tool.call.id"));
    }

    /** Combines trace and span IDs into the key for an interaction. */
    private static String interaction(String traceId, String spanId) {
        return traceId + ":" + spanId;
    }

    /** Converts a present value to a string, returning null for absent content. */
    private static String string(Object value) {
        return Content.absent(value) ? null : Values.valueToString(value);
    }
}
