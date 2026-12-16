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
import java.util.logging.Level;
import java.util.logging.Logger;

import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;
import spade.vertex.prov.Activity;

/**
 * Maps {@code gen_ai.evaluation.result} events to evaluation Activities and
 * result Entities.
 *
 * <p>Each named event is linked to the span that carries it. A response ID can
 * also link the evaluation to an inference Activity already in the response index.
 */
final class EvaluationMapper {

    private static final Logger logger =
            Logger.getLogger(EvaluationMapper.class.getName());

    private final ProvWriter writer;
    private final ResponseIndex responses;
    private final AnnotationPolicy annotations;

    EvaluationMapper(ProvWriter writer, ResponseIndex responses,
            AnnotationPolicy annotations) {
        this.writer = writer;
        this.responses = responses;
        this.annotations = annotations;
    }

    /** Records the named evaluation events attached to a span. */
    void map(OtlpSpan carrier) {
        if (carrier.events == null) {
            return;
        }
        int index = -1;
        for (int i = 0; i < carrier.events.length(); i++) {
            JSONObject event = carrier.events.optJSONObject(i);
            if (event == null || !Conventions.EVALUATION_RESULT_EVENT.equals(
                    event.optString("name", ""))) {
                continue;
            }
            // Number matching evaluation events to distinguish their Activities.
            index++;
            Map<String, Object> values = OtlpSpan.attributesOf(event);
            String name = stringOf(values.get("gen_ai.evaluation.name"));
            // The evaluation name is required to identify the assessment.
            if (name == null) {
                logger.log(Level.FINE,
                        "Ignoring GenAI evaluation event without a name");
                continue;
            }
            // Represent the event as an Activity that generates an assessment Entity.
            OtlpSpan evaluation = evaluationSpan(carrier, event, values, name, index);
            Activity activity = writer.emitActivity(evaluation,
                    eventAnnotations(carrier, values, name));
            emitAssessment(evaluation, activity, values, name);
            linkResponse(carrier, activity, values);
        }
    }

    /**
     * Builds an internal span representation for an evaluation event, using
     * the carrier as its parent. Uses the event timestamp, or the carrier's end
     * time if the timestamp is missing or cannot be parsed.
     */
    private static OtlpSpan evaluationSpan(OtlpSpan carrier, JSONObject event,
            Map<String, Object> values, String name, int index) {
        long time = Values.parseLong(event.optString("timeUnixNano", null),
                carrier.endTimeUnixNano);
        OtlpSpan evaluation = new OtlpSpan();
        evaluation.traceId = carrier.traceId;
        // Distinguish evaluations on the same carrier while preserving their parent link.
        evaluation.spanId = carrier.spanId + ":evaluation:" + index;
        evaluation.parentSpanId = carrier.spanId;
        evaluation.name = Conventions.EVALUATION_RESULT_EVENT + " " + name;
        // Represent the event as instantaneous.
        evaluation.startTimeUnixNano = time;
        evaluation.endTimeUnixNano = time;
        evaluation.spanKind = "";
        evaluation.statusCode = values.containsKey("error.type") ? 2 : 0;
        // Use the event's attributes and inherit the carrier's resource and scope.
        evaluation.typedAttributes = values;
        evaluation.attributes = Values.stringView(values);
        evaluation.resourceAttributes = carrier.resourceAttributes;
        evaluation.resourceTypedAttributes = carrier.resourceTypedAttributes;
        evaluation.scopeName = carrier.scopeName;
        evaluation.scopeVersion = carrier.scopeVersion;
        evaluation.scopeSchemaUrl = carrier.scopeSchemaUrl;
        evaluation.resourceSchemaUrl = carrier.resourceSchemaUrl;
        evaluation.events = null;
        return evaluation;
    }

    /** Builds evaluation Activity annotations using the configured naming policy. */
    private Map<String, String> eventAnnotations(OtlpSpan carrier,
            Map<String, Object> values, String name) {
        Map<String, String> annotations = new LinkedHashMap<>();
        annotations.put("provenance.source", Conventions.EVALUATION_RESULT_EVENT);
        this.annotations.nativeEvent(
                annotations, "gen_ai.evaluation.name", name);
        for (String key : new String[]{"gen_ai.evaluation.score.value",
                "gen_ai.evaluation.score.label", "gen_ai.evaluation.explanation",
                Conventions.RESPONSE_ID, "error.type"}) {
            this.annotations.nativeEvent(annotations, key,
                    stringOf(values.get(key)));
        }
        this.annotations.internal(annotations, "otel.scope.name", carrier.scopeName);
        return annotations;
    }

    /**
     * Emits an assessment containing the evaluation name and available score,
     * label, and explanation.
     */
    private void emitAssessment(OtlpSpan evaluation, Activity activity,
            Map<String, Object> values, String name) {
        JSONObject assessment = new JSONObject();
        Values.putJson(assessment, "name", name);
        for (String key : new String[]{"gen_ai.evaluation.score.value",
                "gen_ai.evaluation.score.label", "gen_ai.evaluation.explanation"}) {
            Object value = values.get(key);
            if (!Content.absent(value)) {
                // Remove the shared field prefix while retaining the reported value type.
                Values.putJson(assessment,
                        key.substring("gen_ai.evaluation.".length()), value);
            }
        }
        Map<String, String> context = new LinkedHashMap<>();
        context.put(GraphAttributes.SOURCE,
                Conventions.EVALUATION_RESULT_EVENT);
        // Record the assessment as output of the evaluation Activity.
        writer.emitWasGeneratedBy(
                writer.emitEntity(evaluation, Values.canonical(assessment),
                        "evaluation_result", null),
                activity, evaluation, "evaluation_result", context);
    }

    /**
     * Links the evaluation to a cached response-producing Activity. If the
     * producer is the carrier, the evaluation's parent relationship already
     * provides the link.
     */
    private void linkResponse(OtlpSpan carrier, Activity activity,
            Map<String, Object> values) {
        String responseId = stringOf(values.get(Conventions.RESPONSE_ID));
        if (responseId == null) {
            return;
        }
        // Match the response under the provider reported on the carrier.
        String provider = stringOf(
                carrier.typedAttributes.get(Conventions.PROVIDER_NAME));
        String producer = responses.producer(provider, responseId);
        if (producer == null || producer.equals(ProvWriter.activityHash(carrier))) {
            return;
        }
        Map<String, String> link = new LinkedHashMap<>();
        link.put(GraphAttributes.RELATION, "evaluated_response");
        link.put(GraphAttributes.SOURCE, Conventions.RESPONSE_ID);
        writer.emitWasInformedBy(activity, new Activity(producer), link);
    }

    private static String stringOf(Object value) {
        return Content.absent(value) ? null : Values.valueToString(value);
    }
}
