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

/** Holds a message part's source, position, and context for provenance edge annotations. */
final class Occurrence {

    private final AnnotationPolicy annotations;
    final String source;
    final SemanticView.SemanticSource semanticSource;
    final String defaultRole;
    int messageIndex = -1;
    int partIndex = -1;
    String messageRole;
    String messageName;
    String finishReason;
    boolean generatedIsCandidate;
    boolean unmapped;
    String toolCallId;
    SemanticView.SemanticSource toolCallIdSource;
    String toolName;
    SemanticView.SemanticSource toolNameSource;

    Occurrence(AnnotationPolicy annotations, String source,
            SemanticView.SemanticSource semanticSource, String defaultRole) {
        this.annotations = annotations;
        this.source = source;
        this.semanticSource = semanticSource;
        this.defaultRole = defaultRole;
    }

    Map<String, String> annotations(String partType) {
        Map<String, String> context = new LinkedHashMap<>();
        context.put(GraphAttributes.SOURCE, source);
        if (messageIndex >= 0) {
            context.put(generatedIsCandidate ? "candidate.index" : "message.index",
                    String.valueOf(messageIndex));
        }
        AnnotationPolicy.put(context, "message.role", messageRole);
        AnnotationPolicy.put(context, "message.name", messageName);
        AnnotationPolicy.put(context, "finish_reason", finishReason);
        if (partIndex >= 0) {
            context.put("part.index", String.valueOf(partIndex));
        }
        AnnotationPolicy.put(context, "part.type", partType);
        annotations.semantic(context, toolCallId, toolCallIdSource,
                Conventions.TOOL_CALL_ID, GraphAttributes.TOOL_CALL_ID);
        annotations.semantic(context, toolName, toolNameSource,
                Conventions.TOOL_NAME, GraphAttributes.TOOL_NAME);
        if (unmapped) {
            context.put("part.unmapped", "true");
        }
        return context;
    }
}
