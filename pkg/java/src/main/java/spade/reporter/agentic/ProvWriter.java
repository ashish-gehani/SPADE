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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import spade.core.AbstractReporter;
import spade.edge.prov.Used;
import spade.edge.prov.WasAssociatedWith;
import spade.edge.prov.WasDerivedFrom;
import spade.edge.prov.WasGeneratedBy;
import spade.edge.prov.WasInformedBy;
import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;
import spade.vertex.prov.Activity;
import spade.vertex.prov.Agent;
import spade.vertex.prov.Entity;

/**
 * Writes provenance vertices and edges to the reporter's output.
 *
 * <p>Assigns vertex identities, applies payload-storage settings, and filters
 * diagnostic edge annotations. Mappers select the relationships to record;
 * this class creates and emits the corresponding PROV vertices and edges.
 */
final class ProvWriter {

    private static final Logger logger = Logger.getLogger(ProvWriter.class.getName());

    /**
     * Controls how much payload text is stored in an Entity's {@code value}
     * annotation.
     *
     * <p>Every mode uses the full payload to compute its identity and
     * {@code value.hash}, and records its byte length in {@code value.size}.
     * Truncating or omitting the stored text does not change the Entity's
     * identity.
     */
    enum PayloadStorage {
        /** Stores the complete payload text. */
        FULL,
        /** Stores up to {@code maxPayloadLength} characters; the default mode. */
        TRUNCATED,
        /** Omits payload text while retaining its content hash and byte length. */
        HASH_ONLY;

        /** Parses the configured mode, defaulting to {@link #TRUNCATED}. */
        static PayloadStorage parse(String value) {
            if (value == null) {
                return TRUNCATED;
            }
            switch (value.trim().toLowerCase(Locale.US)) {
                case "full":
                    return FULL;
                case "hash_only":
                case "hash-only":
                case "hash":
                case "omit":
                    return HASH_ONLY;
                case "truncated":
                case "":
                    return TRUNCATED;
                default:
                    logger.log(Level.WARNING, "Unknown payloadStorage '" + value
                            + "'; using truncated");
                    return TRUNCATED;
            }
        }
    }

    private final AbstractReporter sink;
    private final int maxPayloadLength;
    private final PayloadStorage payloadStorage;
    private final boolean reportInternals;
    private final AnnotationPolicy annotations;

    ProvWriter(AbstractReporter sink, int maxPayloadLength,
            PayloadStorage payloadStorage, AnnotationPolicy annotations) {
        this.sink = sink;
        this.maxPayloadLength = maxPayloadLength;
        this.payloadStorage = payloadStorage;
        this.reportInternals = annotations.reportsInternals();
        this.annotations = annotations;
    }

    /** Computes an Activity's identity from its trace and span IDs. */
    static String activityHash(String traceId, String spanId) {
        return md5Hex(traceId + ":" + spanId);
    }

    static String activityHash(OtlpSpan span) {
        return md5Hex(span.key());
    }

    /**
     * Emits an Activity identified by the span's trace and span IDs, with its
     * name, timing, status, and supplied annotations.
     *
     * <p>If the span has a parent, emits a {@code WasInformedBy} edge to the
     * parent's computed identity. The parent span need not have arrived yet.
     */
    Activity emitActivity(OtlpSpan span, Map<String, String> extraAnnotations) {
        Activity activity = new Activity(activityHash(span));
        activity.addAnnotation("name", span.name);
        if (span.startTimeUnixNano > 0) {
            activity.addAnnotation("startTime", nanosToUnixSeconds(span.startTimeUnixNano));
        }
        if (span.endTimeUnixNano > 0) {
            activity.addAnnotation("endTime", nanosToUnixSeconds(span.endTimeUnixNano));
        }
        if (span.statusCode == 1) {
            activity.addAnnotation("status", "ok");
        } else if (span.statusCode == 2) {
            activity.addAnnotation("status", "error");
        }
        if (extraAnnotations != null) {
            activity.addAnnotations(extraAnnotations);
        }
        sink.putVertex(activity);

        // Compute the parent's identity from its IDs so the edge can be emitted
        // before the parent span arrives.
        if (!span.parentSpanId.isEmpty()) {
            Activity parent = new Activity(activityHash(span.traceId, span.parentSpanId));
            sink.putEdge(new WasInformedBy(activity, parent));
        }
        return activity;
    }

    /**
     * Emits a {@code WasInformedBy} edge from the informed Activity to its
     * informant, with the supplied context annotations.
     *
     * <p>The informant may be identified by its hash before its span is received.
     */
    void emitWasInformedBy(Activity informed, Activity informant,
            Map<String, String> context) {
        WasInformedBy edge = new WasInformedBy(informed, informant);
        if (context != null) {
            edge.addAnnotations(context);
        }
        sink.putEdge(edge);
    }

    /**
     * Emits an Agent whose identity is determined by its annotations.
     *
     * <p>Supply only fields needed to identify the agent. Store execution-specific
     * or descriptive metadata on the Activity or association so it does not
     * change the agent's identity between executions.
     */
    Agent emitAgent(Map<String, String> identity) {
        Agent agent = new Agent();
        agent.addAnnotations(identity);
        sink.putVertex(agent);
        return agent;
    }

    /** Links an Activity to its Agent with a {@code WasAssociatedWith} edge. */
    void emitWasAssociatedWith(Activity activity, Agent agent, Map<String, String> context) {
        WasAssociatedWith edge = new WasAssociatedWith(activity, agent);
        if (context != null) {
            edge.addAnnotations(context);
        }
        sink.putEdge(edge);
    }

    /**
     * Emits a payload Entity identified by its full content and trace.
     *
     * <p>Identical content within a trace shares an Entity. Role, position, and
     * time are recorded on edges so they do not affect content identity.
     */
    Entity emitEntity(OtlpSpan span, String value) {
        return emitEntity(span, value, null, null);
    }

    /**
     * Emits a text payload Entity with an optional identity scope.
     *
     * <p>A scope separates identical payloads representing different entities,
     * such as a forwarded response and its original model output. Use an
     * unscoped identity when producers and consumers should reference the same
     * content Entity.
     */
    Entity emitEntity(OtlpSpan span, String value, String identityScope,
            Map<String, String> extraAnnotations) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return emitEntityWithContent(span, sha256Hex(bytes), bytes.length, value,
                identityScope, extraAnnotations);
    }

    /**
     * Emits an Entity identified by the binary payload's raw bytes.
     *
     * <p>Stores the content hash and byte length without storing the bytes.
     * Equal bytes share an identity within the same trace and scope, regardless
     * of their original encoding.
     */
    Entity emitBinaryEntity(OtlpSpan span, byte[] content, String identityScope,
            Map<String, String> extraAnnotations) {
        return emitEntityWithContent(span, sha256Hex(content), content.length, null,
                identityScope, extraAnnotations);
    }

    private Entity emitEntityWithContent(OtlpSpan span, String hash, int size, String value,
            String identityScope, Map<String, String> extraAnnotations) {
        String identity = span.traceId + ":"
                + (identityScope == null || identityScope.isEmpty()
                        ? "" : identityScope + ":")
                + hash;
        Entity entity = new Entity(md5Hex(identity));
        if (value != null && payloadStorage != PayloadStorage.HASH_ONLY) {
            entity.addAnnotation("value",
                    payloadStorage == PayloadStorage.FULL || value.length() <= maxPayloadLength
                            ? value : value.substring(0, maxPayloadLength));
        }
        // Use value.hash because hash is reserved for SPADE's vertex identity.
        entity.addAnnotation("value.hash", hash);
        entity.addAnnotation("value.size", String.valueOf(size));
        if (identityScope != null && !identityScope.isEmpty()) {
            entity.addAnnotation("scope", identityScope);
        }
        if (extraAnnotations != null) {
            entity.addAnnotations(extraAnnotations);
        }
        sink.putVertex(entity);
        return entity;
    }

    /**
     * Emits a {@code Used} edge from an Activity to an Entity, recording the
     * role and the span's start time.
     *
     * <p>Additional context, such as message position or tool-call details, is
     * included only when {@code reportInternals=true}.
     */
    void emitUsed(Activity activity, Entity entity, OtlpSpan span, String role,
            Map<String, String> context) {
        Used used = new Used(activity, entity);
        used.addAnnotation("role", role);
        used.addAnnotation("time", nanosToUnixSeconds(span.startTimeUnixNano));
        if (reportInternals && context != null) {
            used.addAnnotations(context);
        }
        sink.putEdge(used);
    }

    /**
     * Emits a {@code WasGeneratedBy} edge from an Entity to an Activity,
     * recording the role and the span's end time.
     *
     * <p>Additional context is included only when {@code reportInternals=true}.
     */
    void emitWasGeneratedBy(Entity entity, Activity activity, OtlpSpan span,
            String role, Map<String, String> context) {
        WasGeneratedBy wasGeneratedBy = new WasGeneratedBy(entity, activity);
        wasGeneratedBy.addAnnotation("role", role);
        wasGeneratedBy.addAnnotation("time", nanosToUnixSeconds(span.endTimeUnixNano));
        if (reportInternals && context != null) {
            wasGeneratedBy.addAnnotations(context);
        }
        sink.putEdge(wasGeneratedBy);
    }

    /**
     * Emits a {@code WasDerivedFrom} edge from the derived Entity to its source.
     *
     * <p>Used for representations, selections, and forwarded content. The role
     * annotation is retained by default; additional context is included only
     * when {@code reportInternals=true}.
     */
    void emitWasDerivedFrom(Entity derived, Entity source, Map<String, String> context) {
        WasDerivedFrom edge = new WasDerivedFrom(derived, source);
        Map<String, String> visible = annotations.derivationContext(context);
        if (visible != null) {
            edge.addAnnotations(visible);
        }
        sink.putEdge(edge);
    }

    /**
     * Records undecodable content as an Entity linked to the Activity.
     *
     * <p>Uses {@code WasGeneratedBy} for outputs and {@code Used} for inputs.
     * Diagnostic edge annotations identify the source and mark the content as
     * unparsed when {@code reportInternals=true}. Payload storage follows the
     * selected storage mode.
     */
    void emitUnparsed(Activity activity, OtlpSpan span, Object raw, String role,
            String source, boolean generated) {
        String value = Values.valueToString(raw);
        if (value.isEmpty()) {
            return;
        }
        logger.log(Level.FINE, "Unparsed GenAI content for " + source + " on span "
                + span.name + " (" + value.length() + " chars)");
        Entity entity = emitEntity(span, value);
        Map<String, String> context = new LinkedHashMap<>();
        context.put(GraphAttributes.SOURCE, source);
        context.put("content.status", "unparsed");
        if (generated) {
            emitWasGeneratedBy(entity, activity, span, role, context);
        } else {
            emitUsed(activity, entity, span, role, context);
        }
    }

    private static String nanosToUnixSeconds(long unixNanos) {
        return String.format(Locale.US, "%.6f", unixNanos / 1e9);
    }

    private static String sha256Hex(byte[] content) {
        return hashHex("SHA-256", content);
    }

    // SPADE uses a 32-character hexadecimal ID directly as the vertex hash.
    // Hashing internal identity strings avoids storing them as id annotations.
    private static String md5Hex(String content) {
        return hashHex("MD5", content.getBytes(StandardCharsets.UTF_8));
    }

    private static String hashHex(String algorithm, byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            byte[] hash = digest.digest(content);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
