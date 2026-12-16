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

import java.util.Map;

import spade.reporter.otlp.OtlpSpan;
import spade.vertex.prov.Activity;
import spade.vertex.prov.Entity;

/**
 * Links content Entities using usage, generation, or derivation edges.
 *
 * <p>Inputs are linked to the Activity with {@code Used}; generated outputs
 * use {@code WasGeneratedBy}. For forwarded or fetched responses, the Entity
 * representing the returned response is derived from the content it carries
 * using {@code WasDerivedFrom}, preserving attribution to the original producer.
 */
final class Attachment {

    private final ProvWriter writer;
    final Activity activity;
    final OtlpSpan span;
    final boolean generated;
    final Entity container;
    final String containerRole;

    Attachment(ProvWriter writer, Activity activity, OtlpSpan span,
            boolean generated, Entity container, String containerRole) {
        this.writer = writer;
        this.activity = activity;
        this.span = span;
        this.generated = generated;
        this.container = container;
        this.containerRole = containerRole;
    }

    void attach(Entity entity, String role, Map<String, String> context) {
        if (container != null) {
            context.put(GraphAttributes.ROLE, containerRole);
            context.put("content.role", role);
            writer.emitWasDerivedFrom(container, entity, context);
        } else if (generated) {
            writer.emitWasGeneratedBy(entity, activity, span, role, context);
        } else {
            writer.emitUsed(activity, entity, span, role, context);
        }
    }

    String defaultRole(Occurrence occurrence) {
        return generated ? "output" : occurrence.defaultRole;
    }
}
