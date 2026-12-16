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

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import spade.core.AbstractReporter;
import spade.reporter.agentic.compat.CompatibilityLayer;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpLogRecord;
import spade.reporter.otlp.OtlpSpan;
import spade.vertex.prov.Activity;

/**
 * Processes each decoded span and calls the mappers that build its provenance.
 * First prepares a semantic view of the telemetry, then creates the Activity
 * vertex and identifies what it represents, such as a model call or tool
 * execution. The other mappers add agents, input and output Entities, and
 * relationships supported by the span's data.
 *
 * <p>The constructor reads the reporter settings and creates the mappers.
 * They share an {@link AnnotationPolicy}, which controls annotation names
 * and whether internal details are shown, and a {@link ProvWriter}, which
 * emits vertices and edges and controls how payloads are stored.
 */
public final class SpanMapper {

    /**
     * Converts supported framework telemetry into the shared semantic vocabulary.
     * When {@code compatibilityNormalization=false}, this field is null and
     * spans are processed without framework-specific normalization.
     */
    private final CompatibilityLayer compatibility;

    /** Emits vertices and edges, assigns vertex identities, and stores payloads. */
    private final ProvWriter writer;

    /** Creates the span's Activity vertex, including its kind and annotations. */
    private final ActivityMapper activities;

    /** Links the Activity to an Agent when the span identifies one by ID or name. */
    private final AgentMapper agents;

    /** Uses response IDs to connect continuations and fetches to earlier model calls. */
    private final ResponseIndex responses;

    /** Maps tool definitions, arguments, and results, and connects calls to executions. */
    private final ToolMapper tools;

    /** Maps prompt variables, retrieval queries and results, and memory operations. */
    private final DataMapper data;

    /** Maps system instructions and input/output message content to Entities and edges. */
    private final MessageMapper messages;

    /** Represents reported evaluation-result events as Activities and assessment Entities. */
    private final EvaluationMapper evaluations;

    /**
     * Reads the reporter settings and creates the mappers, annotation policy,
     * and graph writer. The writer sends vertices and edges to {@code sink}.
     *
     * @throws NumberFormatException if {@code maxPayloadLength} is missing or
     *         cannot be parsed as an integer; the reporter cannot start with
     *         this configuration
     */
    public SpanMapper(Map<String, String> config, AbstractReporter sink) {
        int maxPayloadLength = Integer.parseInt(config.get("maxPayloadLength"));
        boolean reportInternals = Boolean.parseBoolean(
                config.getOrDefault("reportInternals", "false"));
        ProvWriter.PayloadStorage payloadStorage =
                ProvWriter.PayloadStorage.parse(config.get("payloadStorage"));
        // correlationAttributes: extra user-specified span attributes to
        // record on each Activity in the graph.
        Set<String> correlationAttributes =
                parseCsvSet(config.getOrDefault("correlationAttributes", ""));
        boolean nativeVocabulary = Boolean.parseBoolean(
                config.getOrDefault("nativeVocabulary", "false"));
        boolean normalize = Boolean.parseBoolean(
                config.getOrDefault("compatibilityNormalization", "true"));

        AnnotationPolicy annotations =
                new AnnotationPolicy(reportInternals, nativeVocabulary);
        writer = new ProvWriter(sink, maxPayloadLength, payloadStorage, annotations);
        activities = new ActivityMapper(writer, annotations, correlationAttributes);
        agents = new AgentMapper(writer, annotations);
        responses = new ResponseIndex(writer, annotations);
        tools = new ToolMapper(writer, annotations);
        data = new DataMapper(writer, annotations);
        messages = new MessageMapper(writer, annotations, tools);
        evaluations = new EvaluationMapper(writer, responses, annotations);
        compatibility = normalize ? new CompatibilityLayer() : null;
        if (compatibility != null) {
            compatibility.setApplicationAttributes(correlationAttributes);
        }
    }

    /**
     * Offers a log record to the compatibility layer, which may use it to
     * complete spans whose content their framework reports only in log
     * records. Each span it completes is mapped again: its Activity keeps its
     * identity, and the content it gained adds Entities and edges. Without
     * compatibility normalization, log records are ignored.
     */
    public void mapLog(OtlpLogRecord record) {
        if (compatibility == null) {
            return;
        }
        for (OtlpSpan span : compatibility.acceptLog(record)) {
            map(span);
        }
    }

    public void map(OtlpSpan span) {
        // Build the semantic view from native telemetry, adding framework-specific
        // interpretations only when compatibility normalization is enabled.
        SemanticView semantic = compatibility == null
                ? SemanticView.nativeOnly(span) : compatibility.interpret(span);

        // begin() reads the operation from the semantic view, determines its
        // activity kind (such as INFERENCE or TOOL), and emits the Activity vertex.
        // It returns a MappingContext containing the original span, semantic view,
        // operation, activity kind, and Activity vertex. The calls below use this
        // object to add provenance for the same span and Activity.
        MappingContext mapping = activities.begin(span, semantic);

        // Add an Agent association if the span supplies an agent ID or name.
        agents.map(mapping);

        // Response IDs identify the model-call Activity that produced a response.
        // If the current operation continues an earlier response or fetches it,
        // add WasInformedBy(current Activity, producing model-call Activity).
        // This connects two Activities, not an Activity to a response Entity.
        // If the producer span has not arrived yet, remember the connection
        // until it arrives.
        responses.map(mapping);

        // Record any reported prompt-variable values as Entities used by the Activity.
        data.promptVariables(mapping);

        // Use the activity kind to decide which content the Activity consumes
        // and whether it generates, forwards, or fetches its outputs. Create
        // the corresponding Entities and edges, using the rules for messages,
        // tool arguments and results, retrieval results, or memory records.
        mapContent(mapping);

        // Represent any reported evaluation-result events as separate Activities
        // with assessment Entities. Does nothing if no such events are present.
        evaluations.map(span);

        // A framework may start a new trace for delegated work and report the
        // trace ID and span ID of the operation that delegated it. The normalizer
        // stores those IDs in externalParent. When present, link this span's
        // Activity to that parent Activity with a WasInformedBy edge.
        if (semantic.externalParent != null) {
            linkExternalParent(span, semantic.externalParent);
        }
    }

    /**
     * Maps content from the semantic view to Entities linked to the Activity.
     *
     * <p>The activity kind selects the mappings for inputs, output messages,
     * and operation-specific content such as tool arguments and retrieval
     * results. Output mapping distinguishes newly generated content from
     * content forwarded or fetched from another operation. Each mapper skips
     * content that is absent from the semantic view.
     */
    private void mapContent(MappingContext mapping) {
        // Decide which general inputs to record as Entities used by the Activity.
        switch (mapping.kind.inputs()) {
            case INTERFACE:
                // Record instructions, conversation messages, and the descriptions
                // and parameter schemas of available tools as inputs to the Activity.
                messages.systemInstructions(mapping);
                messages.inputMessages(mapping);
                tools.definitions(mapping);
                break;
            case CONFIGURATION:
                // Record the instructions used to configure the new agent.
                messages.systemInstructions(mapping);
                break;
            case OPERATION_SPECIFIC:
            case NONE:
            default:
                // Operation-specific inputs are handled below.
                // NONE skips general input mapping.
                break;
        }

        // Decide what the Activity can claim about its reported output messages.
        switch (mapping.kind.outputs()) {
            case ORIGINATES:
                // A model call generates its output content. Passing null selects
                // direct output mapping, without a forwarded/fetched response Entity.
                messages.outputMessages(mapping, null);
                break;
            case FORWARDS:
                // An agent or workflow may return content produced by a child.
                // Generate an Entity for the returned response and link it to
                // the carried content with WasDerivedFrom edges.
                messages.outputMessages(mapping, "forwarded_output");
                break;
            case RETRIEVES_EXISTING:
                // Represent the fetched response separately from its existing
                // content, using the fetched_response role rather than claiming
                // that this Activity originally generated the content.
                messages.outputMessages(mapping, "fetched_response");
                break;
            case OPERATION_SPECIFIC:
            case NONE:
            default:
                // Operation-specific outputs are handled below.
                // NONE skips general output mapping.
                break;
        }

        // Handle content that has a different structure or meaning from messages.
        switch (mapping.kind) {
            case TOOL:
                // Record arguments as used and the result as generated. Also
                // connect the execution to a model-authored tool call when possible.
                tools.execution(mapping);
                break;
            case RETRIEVAL:
                // Record the query and generated result set. The selected
                // documents are referenced as existing content, not newly created.
                data.retrieval(mapping);
                break;
            case MEMORY:
                // Apply the rules for the specific memory operation, such as
                // reading records in a search or supplying records for an update.
                data.memory(mapping);
                break;
            case FETCH_RESPONSE:
                // Record any tool definitions carried with the fetched response.
                // These describe tools available to the original model call;
                // they do not mean that fetching the response executed those tools.
                tools.definitions(mapping);
                break;
            default:
                break;
        }
    }

    /**
     * Links the span's Activity to a framework-reported parent in another trace.
     *
     * <p>Identifies the parent by its trace and span IDs and records delegation
     * with a {@code WasInformedBy} edge annotated {@code relation=delegated_from}.
     */
    private void linkExternalParent(OtlpSpan span, String[] parent) {
        if (parent.length != 2 || parent[0] == null || parent[1] == null) {
            return;
        }
        Map<String, String> context = new LinkedHashMap<>();
        context.put(GraphAttributes.RELATION, "delegated_from");
        writer.emitWasInformedBy(new Activity(ProvWriter.activityHash(span)),
                new Activity(ProvWriter.activityHash(parent[0], parent[1])), context);
    }

    private static Set<String> parseCsvSet(String value) {
        Set<String> result = new HashSet<>();
        if (value == null) {
            return result;
        }
        for (String item : value.split(",")) {
            String key = item.trim();
            if (!key.isEmpty()) {
                result.add(key);
            }
        }
        return result;
    }
}
