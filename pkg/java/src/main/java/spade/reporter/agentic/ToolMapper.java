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
package spade.reporter.agentic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;
import spade.vertex.prov.Activity;
import spade.vertex.prov.Entity;

/**
 * Maps tool definitions, arguments, and results to the graph and links tool
 * executions to model-generated calls.
 */
final class ToolMapper {

    /** Maximum number of cached entries in each lookup map. */
    private static final int JOIN_CAPACITY = 4096;

    private final ProvWriter writer;
    private final AnnotationPolicy annotations;
    // Model-generated calls already observed, indexed by trace and call ID.
    private final Map<String, ToolCall> calls = new BoundedMap<>(JOIN_CAPACITY);
    // Executions whose matching model-generated call has not arrived yet.
    private final Map<String, List<PendingToolUse>> pending =
            new BoundedMap<>(JOIN_CAPACITY);

    ToolMapper(ProvWriter writer, AnnotationPolicy annotations) {
        this.writer = writer;
        this.annotations = annotations;
    }

    /** Records the tool definitions available to the Activity as inputs. */
    void definitions(MappingContext mapping) {
        definitions(mapping.activity, mapping.span, mapping.semantic);
    }

    private void definitions(Activity activity, OtlpSpan span,
            SemanticView observation) {
        String key = Conventions.TOOL_DEFINITIONS;
        if (!observation.has(key)) {
            return;
        }
        // Decode the definition list, retaining malformed content as unparsed input.
        Content.ObjectList list = Content.ObjectList.of(observation.get(key));
        if (list.malformed) {
            writer.emitUnparsed(activity, span, list.raw, "tool_definition",
                    observation.source(key), false);
            return;
        }
        // Represent each advertised tool as an Entity scoped as a tool definition.
        for (int i = 0; i < list.items.size(); i++) {
            Object definition = list.items.get(i);
            Entity entity = writer.emitEntity(span,
                    Values.valueToString(definition), "tool_definition", null);
            // Collect the source and list position for diagnostic edge annotations.
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.SOURCE, observation.source(key));
            context.put("definition.index", String.valueOf(i));
            if (definition instanceof JSONObject) {
                JSONObject object = (JSONObject) definition;
                // The name is nested in the definition, so its source metadata
                // is derived from the containing attribute.
                annotations.semantic(context,
                        Content.optString(object, "name"),
                        SemanticView.nestedValueSource(
                                observation.semanticSource(key)),
                        Conventions.TOOL_NAME,
                        GraphAttributes.TOOL_NAME);
                AnnotationPolicy.put(context, "tool.definition.type",
                        Content.optString(object, "type"));
            }
            writer.emitUsed(activity, entity, span, "tool_definition", context);
        }
    }

    /** Records arguments and results, then links the execution to its model-generated call. */
    void execution(MappingContext mapping) {
        Activity activity = mapping.activity;
        OtlpSpan span = mapping.span;
        SemanticView observation = mapping.semantic;

        // Record arguments as input to this execution.
        String argumentsKey = Conventions.TOOL_CALL_ARGUMENTS;
        if (observation.has(argumentsKey)) {
            Object arguments = Content.structured(observation.get(argumentsKey));
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.SOURCE, observation.source(argumentsKey));
            writer.emitUsed(activity,
                    writer.emitEntity(span, Values.valueToString(arguments)),
                    span, "tool_arguments", context);
        }
        // Record the result as output, including an explicitly reported empty result.
        String resultKey = Conventions.TOOL_CALL_RESULT;
        if (observation.reported(resultKey)) {
            Object result = Content.structured(observation.get(resultKey));
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.SOURCE, observation.source(resultKey));
            writer.emitWasGeneratedBy(
                    writer.emitEntity(span, Values.valueToString(result)),
                    activity, span, "tool_result", context);
        }

        // A call ID is needed to connect this execution to a model-generated call.
        String callId = observation.string(Conventions.TOOL_CALL_ID);
        if (callId == null) {
            return;
        }
        // Collect the call ID, tool name, and source for the linking edge.
        Map<String, String> context = new LinkedHashMap<>();
        context.put(GraphAttributes.SOURCE,
                observation.source(Conventions.TOOL_CALL_ID));
        annotations.semantic(context, observation,
                Conventions.TOOL_CALL_ID, GraphAttributes.TOOL_CALL_ID);
        annotations.semantic(context, observation,
                Conventions.TOOL_NAME, GraphAttributes.TOOL_NAME);
        String key = key(span.traceId, callId);
        ToolCall call = calls.get(key);
        if (call != null) {
            // The call is already known; link this execution to its Entity.
            annotations.semantic(context, call.toolName, call.toolNameSource,
                    Conventions.TOOL_NAME, GraphAttributes.TOOL_NAME);
            writer.emitUsed(activity, new Entity(call.entityHash), span, "tool_call",
                    context);
            return;
        }
        // Retain the execution so it can be linked if the matching call arrives later.
        List<PendingToolUse> waiting = pending.get(key);
        if (waiting == null) {
            waiting = new ArrayList<>();
            pending.put(key, waiting);
        }
        waiting.add(new PendingToolUse(activity, span, context));
    }

    /** Caches a model-generated call and links any executions that arrived before it. */
    void remember(String traceId, String callId, Entity callEntity, String toolName,
            SemanticView.SemanticSource toolNameSource) {
        String key = key(traceId, callId);
        // Retain the call identity and tool-name source for later executions.
        calls.put(key, new ToolCall(callEntity.bigHashCode(), toolName, toolNameSource));
        // Resolve all executions waiting for this trace and call ID.
        List<PendingToolUse> waiting = pending.remove(key);
        if (waiting == null) {
            return;
        }
        for (PendingToolUse use : waiting) {
            annotations.semantic(use.context, toolName, toolNameSource,
                    Conventions.TOOL_NAME, GraphAttributes.TOOL_NAME);
            writer.emitUsed(use.activity, callEntity, use.span, "tool_call",
                    use.context);
        }
    }

    /** Combines the trace and call IDs to keep calls in different traces separate. */
    private static String key(String traceId, String callId) {
        return traceId + "|" + callId;
    }

    /** Call Entity identity and tool-name metadata needed to link an execution. */
    private static final class ToolCall {
        final String entityHash;
        final String toolName;
        final SemanticView.SemanticSource toolNameSource;

        ToolCall(String entityHash, String toolName,
                SemanticView.SemanticSource toolNameSource) {
            this.entityHash = entityHash;
            this.toolName = toolName;
            this.toolNameSource = toolNameSource;
        }
    }

    /** Execution and edge metadata retained until the matching call is recorded. */
    private static final class PendingToolUse {
        final Activity activity;
        final OtlpSpan span;
        final Map<String, String> context;

        PendingToolUse(Activity activity, OtlpSpan span,
                Map<String, String> context) {
            this.activity = activity;
            this.span = span;
            this.context = context;
        }
    }
}
