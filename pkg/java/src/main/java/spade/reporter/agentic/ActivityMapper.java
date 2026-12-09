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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;
import spade.vertex.prov.Activity;

/**
 * Creates and annotates an Activity from a span and its semantic view.
 *
 * <p>Determines the operation kind, applies annotation naming and visibility
 * rules, and adds configured correlation attributes and error details.
 */
final class ActivityMapper {

    private final ProvWriter writer;
    private final AnnotationPolicy annotations;
    /** Configured attribute names retained for correlating Activities. */
    private final Set<String> correlationAttributes;

    ActivityMapper(ProvWriter writer, AnnotationPolicy annotations,
            Set<String> correlationAttributes) {
        this.writer = writer;
        this.annotations = annotations;
        this.correlationAttributes = correlationAttributes;
    }

    /** Classifies the operation, emits its Activity, and returns the mapping context. */
    MappingContext begin(OtlpSpan span, SemanticView semantic) {
        String operation = semantic.string(Conventions.OPERATION_NAME);
        ActivityKind kind = ActivityKind.forOperation(operation);
        Activity activity = writer.emitActivity(span,
                activityAnnotations(span, semantic, kind));
        return new MappingContext(span, semantic, operation, kind, activity);
    }

    /**
     * Builds Activity annotations from semantic values and selected span metadata.
     * Diagnostic fields are included only when {@code reportInternals=true}.
     */
    private Map<String, String> activityAnnotations(OtlpSpan span,
            SemanticView observation, ActivityKind kind) {
        Map<String, String> result = new LinkedHashMap<>();
        annotations.internal(result, "otel.span.kind", span.spanKind);
        annotations.core(result, GraphAttributes.ACTIVITY_KIND, kind.name());

        for (String key : Conventions.PUBLIC_ACTIVITY_ATTRIBUTES) {
            semantic(result, observation, key);
        }
        for (String key : Conventions.INTERNAL_ACTIVITY_ATTRIBUTES) {
            if (annotations.reportsInternals()) {
                semantic(result, observation, key);
            }
        }

        annotations.internal(result, "otel.scope.name", span.scopeName);
        annotations.internal(result, "otel.scope.version", span.scopeVersion);
        annotations.internal(result, "otel.scope.schema_url", span.scopeSchemaUrl);
        annotations.internal(result, "otel.resource.schema_url", span.resourceSchemaUrl);
        for (Map.Entry<String, String> evidence
                : observation.internalActivityEvidence().entrySet()) {
            annotations.internal(result, evidence.getKey(), evidence.getValue());
        }

        // Prefer directly reported values for the configured correlation keys.
        for (String key : correlationAttributes) {
            String reported = span.attributes.get(key);
            if (reported != null && !reported.isEmpty()) {
                result.put(key, reported);
            }
        }
        // Fill missing correlation annotations from the semantic view.
        for (String key : correlationAttributes) {
            if (!result.containsKey(key)) {
                annotations.core(result, key, observation.string(key));
            }
        }
        addExceptionAnnotations(span, result);
        // Use the interpreted error type when no native error type was reported.
        if (observation.nativeString("error.type") == null
                && observation.string("error.type") != null) {
            annotations.core(result, "error.type", observation.string("error.type"));
            annotations.internal(result, "error.type.evidence",
                    observation.source("error.type"));
        }
        if (!result.containsKey("error.message")) {
            annotations.internal(result, "error.message",
                    observation.string("error.message"));
        }
        return result;
    }

    private void semantic(Map<String, String> target, SemanticView observation,
            String key) {
        annotations.semantic(target, observation, key,
                GraphAttributes.normalized(key));
    }

    /**
     * Adds error types and diagnostic messages from exception events without
     * replacing existing annotations. GenAI exception events are checked before
     * standard {@code exception} events.
     */
    private void addExceptionAnnotations(OtlpSpan span, Map<String, String> result) {
        for (String eventName : new String[]{Conventions.OPERATION_EXCEPTION_EVENT,
                "exception"}) {
            for (Map<String, Object> values : span.eventAttributes(eventName)) {
                if (!result.containsKey("error.type")) {
                    annotations.core(result, "error.type",
                            stringOf(values.get("exception.type")));
                }
                if (!result.containsKey("error.message")) {
                    annotations.internal(result, "error.message",
                            stringOf(values.get("exception.message")));
                }
            }
        }
    }

    private static String stringOf(Object value) {
        return Content.absent(value) ? null : Values.valueToString(value);
    }
}
