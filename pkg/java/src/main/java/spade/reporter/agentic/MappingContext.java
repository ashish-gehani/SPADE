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

import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;
import spade.vertex.prov.Activity;

/** Holds a raw span, its semantic interpretation, and the Activity created for it. */
final class MappingContext {

    final OtlpSpan span;
    final SemanticView semantic;
    final String operation;
    final ActivityKind kind;
    final Activity activity;

    MappingContext(OtlpSpan span, SemanticView semantic, String operation,
            ActivityKind kind, Activity activity) {
        this.span = span;
        this.semantic = semantic;
        this.operation = operation;
        this.kind = kind;
        this.activity = activity;
    }
}
