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

import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.vertex.prov.Agent;

/**
 * Creates a PROV Agent from the semantic view and links it to an Activity.
 *
 * <p>Identity uses the agent ID when available, otherwise the agent name and
 * service name. The provider is included when available. Descriptive metadata
 * is attached to the association when {@code reportInternals=true}.
 */
final class AgentMapper {

    private final ProvWriter writer;
    private final AnnotationPolicy annotations;

    AgentMapper(ProvWriter writer, AnnotationPolicy annotations) {
        this.writer = writer;
        this.annotations = annotations;
    }

    /** Emits an Agent and its association when an agent ID or name is available. */
    void map(MappingContext mapping) {
        SemanticView observation = mapping.semantic;
        String agentId = observation.string(Conventions.AGENT_ID);
        String agentName = observation.string(Conventions.AGENT_NAME);
        if (agentId == null && agentName == null) {
            return;
        }

        Map<String, String> identity = new LinkedHashMap<>();
        annotations.semantic(identity, observation,
                Conventions.PROVIDER_NAME, GraphAttributes.PROVIDER);
        // Prefer the agent ID; otherwise combine the agent name and service name.
        if (agentId != null) {
            annotations.semantic(identity, observation,
                    Conventions.AGENT_ID, GraphAttributes.AGENT_ID);
        } else {
            annotations.semantic(identity, observation,
                    Conventions.AGENT_NAME, GraphAttributes.AGENT_NAME);
            identity.put("service.name",
                    mapping.span.resourceAttributes.getOrDefault("service.name", ""));
        }
        Agent agent = writer.emitAgent(identity);

        // Keep descriptive metadata on the association so it does not change
        // the Agent's identity.
        Map<String, String> context = null;
        if (annotations.reportsInternals()) {
            context = new LinkedHashMap<>();
            // Record which fields were used to identify the Agent.
            String identityKey = agentId != null ? Conventions.AGENT_ID
                    : Conventions.AGENT_NAME;
            context.put("agent.identity", observation.isNative(identityKey)
                    ? identityKey + (agentId == null ? "+service.name" : "")
                    : (agentId != null ? GraphAttributes.AGENT_ID
                            : GraphAttributes.AGENT_NAME + "+service.name"));
            annotations.semantic(context, observation,
                    Conventions.AGENT_NAME, GraphAttributes.AGENT_NAME);
            annotations.semantic(context, observation,
                    Conventions.AGENT_VERSION, GraphAttributes.AGENT_VERSION);
            annotations.semantic(context, observation,
                    Conventions.AGENT_DESCRIPTION,
                    GraphAttributes.AGENT_DESCRIPTION);
        }
        writer.emitWasAssociatedWith(mapping.activity, agent, context);
    }
}
