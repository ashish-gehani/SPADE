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

import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.vertex.prov.Activity;

/**
 * Links response continuations and fetches to the inference Activities that
 * produced the referenced responses.
 *
 * <p>Matches responses by provider and response ID, retaining unresolved links
 * when the producer span has not arrived yet. Bounded caches limit retained
 * state; eviction may leave a link unresolved. Activity and payload mapping
 * proceeds independently of these caches.
 */
final class ResponseIndex {

    /** Maximum number of entries retained in each lookup map. */
    private static final int CAPACITY = 4096;

    private final ProvWriter writer;
    private final AnnotationPolicy annotations;
    // Inference Activity hashes, indexed by provider and response ID.
    private final Map<String, String> producers = new BoundedMap<>(CAPACITY);
    // Links waiting for the inference Activity that produced a response.
    private final Map<String, List<PendingLink>> pending =
            new BoundedMap<>(CAPACITY);

    ResponseIndex(ProvWriter writer, AnnotationPolicy annotations) {
        this.writer = writer;
        this.annotations = annotations;
    }

    /** Registers inference responses and links continuation or fetch Activities to their producers. */
    void map(MappingContext mapping) {
        SemanticView observation = mapping.semantic;
        String provider = observation.string(Conventions.PROVIDER_NAME);
        String responseId = observation.string(Conventions.RESPONSE_ID);
        String self = ProvWriter.activityHash(mapping.span);

        // Register only inference Activities as response producers.
        if (responseId != null && mapping.kind == ActivityKind.INFERENCE) {
            String key = key(provider, responseId);
            producers.put(key, self);
            // Complete links recorded before this producer span arrived.
            List<PendingLink> waiting = pending.remove(key);
            if (waiting != null) {
                for (PendingLink link : waiting) {
                    writer.emitWasInformedBy(new Activity(link.activityHash),
                            mapping.activity, link.context);
                }
            }
        }

        // A previous-response ID links this Activity to the earlier inference.
        String previous = observation.string(Conventions.PREVIOUS_RESPONSE_ID);
        if (previous != null) {
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.RELATION, "response_continuation");
            context.put(GraphAttributes.SOURCE,
                    observation.source(Conventions.PREVIOUS_RESPONSE_ID));
            annotations.semantic(context, observation,
                    Conventions.PREVIOUS_RESPONSE_ID,
                    GraphAttributes.PREVIOUS_RESPONSE_ID);
            resolve(mapping.activity, self, key(provider, previous), context);
        }

        // Link the fetch Activity to the inference that created the requested response.
        if (mapping.kind == ActivityKind.FETCH_RESPONSE && responseId != null) {
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.RELATION, "fetched_response");
            context.put(GraphAttributes.SOURCE,
                    observation.source(Conventions.RESPONSE_ID));
            annotations.semantic(context, observation,
                    Conventions.RESPONSE_ID, GraphAttributes.RESPONSE_ID);
            resolve(mapping.activity, self, key(provider, responseId), context);
        }
    }

    /** Returns the producer Activity's hash, or {@code null} if no producer is cached. */
    String producer(String provider, String responseId) {
        return responseId == null ? null : producers.get(key(provider, responseId));
    }

    /** Links to a cached producer, or retains the link for resolution when the producer arrives. */
    private void resolve(Activity activity, String self, String key,
            Map<String, String> context) {
        String producer = producers.get(key);
        if (producer != null) {
            // Avoid linking an Activity to itself.
            if (!producer.equals(self)) {
                writer.emitWasInformedBy(activity, new Activity(producer), context);
            }
            return;
        }
        // Retain the Activity hash and edge context in case the producer arrives later.
        List<PendingLink> waiting = pending.get(key);
        if (waiting == null) {
            waiting = new ArrayList<>();
            pending.put(key, waiting);
        }
        waiting.add(new PendingLink(self, context));
    }

    /** Matches response IDs within a provider, including across traces. */
    private static String key(String provider, String responseId) {
        return (provider == null ? "" : provider) + "|" + responseId;
    }

    /** Activity hash and edge annotations awaiting a response producer. */
    private static final class PendingLink {
        final String activityHash;
        final Map<String, String> context;

        PendingLink(String activityHash, Map<String, String> context) {
            this.activityHash = activityHash;
            this.context = context;
        }
    }
}
