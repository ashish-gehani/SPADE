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

import spade.reporter.agentic.semconv.Conventions;

/**
 * Defines annotation names for the provenance graph.
 *
 * <p>{@link Conventions} holds OpenTelemetry semantic-convention names.
 * Defines graph-specific annotations and translates {@code gen_ai.*} attribute
 * names into the reporter's graph vocabulary.
 */
final class GraphAttributes {

    static final String ACTIVITY_KIND = "activity.kind";
    static final String ROLE = "role";
    static final String TIME = "time";
    static final String SOURCE = "source";
    static final String RELATION = "relation";

    static final String PROVIDER = "provider";
    static final String AGENT_ID = "agent.id";
    static final String AGENT_NAME = "agent.name";
    static final String AGENT_VERSION = "agent.version";
    static final String AGENT_DESCRIPTION = "agent.description";
    static final String TOOL_CALL_ID = "tool.call.id";
    static final String TOOL_NAME = "tool.name";
    static final String RESPONSE_ID = "response.id";
    static final String PREVIOUS_RESPONSE_ID = "request.previous_response.id";
    static final String DATA_SOURCE_ID = "data_source.id";
    static final String RETRIEVAL_TOP_K = "retrieval.top_k";
    static final String MEMORY_STORE_ID = "memory.store.id";

    /**
     * Returns the graph annotation name for a semantic attribute key.
     *
     * <p>Removes the {@code gen_ai.} prefix and maps {@code gen_ai.provider.name}
     * to {@code provider}. Other keys and {@code null} are returned unchanged.
     */
    static String normalized(String canonicalKey) {
        if (Conventions.PROVIDER_NAME.equals(canonicalKey)) {
            return PROVIDER;
        }
        return canonicalKey != null && canonicalKey.startsWith("gen_ai.")
                ? canonicalKey.substring("gen_ai.".length()) : canonicalKey;
    }

    private GraphAttributes() {
    }
}
