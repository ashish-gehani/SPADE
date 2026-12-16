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
package spade.reporter.agentic.compat;

import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;

/**
 * Interprets framework-specific and legacy telemetry using the shared GenAI
 * vocabulary in a {@link SemanticView}.
 *
 * <p>Implementations add semantic values and source metadata describing how
 * they were derived. Provenance mappers use the resulting view to build the
 * graph.
 *
 * <p>Normalization changes only the semantic view. The raw span and original
 * reported values are preserved, and graph emission is handled by the mappers.
 */
interface Normalizer {

    /** Returns the name recorded in source metadata for this normalizer's derived values. */
    String name();

    /**
     * Returns whether the span uses a telemetry format handled by this normalizer.
     * Recognition should use identifying framework metadata or supported legacy
     * attributes and event formats.
     */
    boolean supports(OtlpSpan span);

    /**
     * Adds semantic interpretations and their sources to the supplied view.
     *
     * <p>The view already includes reported span and GenAI inference-details
     * event attributes. Use {@link #fill} for absent values and
     * {@code view.interpret(...)} to convert legacy or framework-specific
     * representations. Reserve {@code view.overrideInterpretation(...)} for
     * documented corrections to reported GenAI values. Original values remain
     * available for graph annotations.
     */
    void normalize(OtlpSpan span, SemanticView.Builder view);

    /**
     * Returns attribute names outside {@code gen_ai.*} to retain as diagnostic
     * Activity annotations.
     *
     * <p>The compatibility layer retains only listed attributes that were
     * directly reported. The Activity mapper emits them when
     * {@code reportInternals=true}.
     */
    default String[] internalActivityEvidenceAttributes() {
        return new String[0];
    }

    /**
     * Returns the framework prefix used for application metadata, or
     * {@code null} if none applies.
     *
     * <p>The compatibility layer looks up configured correlation attributes
     * under this prefix and adds them to the semantic view under their
     * application attribute names.
     */
    default String applicationMetadataPrefix() {
        return null;
    }

    /**
     * Returns a framework-reported parent in another trace as
     * {@code [traceId, spanId]}, or {@code null} if none is available.
     *
     * <p>The reporter uses these IDs to create the parent relationship in the
     * graph. The normalizer leaves the original span unchanged.
     */
    default String[] externalParent(OtlpSpan span) {
        return null;
    }

    /**
     * Adds a derived value when the current value is absent. Java or JSON null
     * and empty strings count as absent; proposed absent values are ignored.
     */
    static void fill(SemanticView.Builder view, String key, Object value,
            String evidence) {
        view.fill(key, value, evidence);
    }

    /**
     * Adds a derived value only when the key is missing, preserving existing
     * entries, including empty results.
     *
     * <p>Accepts empty strings to represent reported empty results. Java
     * {@code null} values are ignored.
     */
    static void fillReported(SemanticView.Builder view, String key, Object value,
            String evidence) {
        view.fillReported(key, value, evidence);
    }

    /** Returns true for Java null, an empty string, or a recognized placeholder string. */
    static boolean placeholder(Object value) {
        if (!(value instanceof String)) {
            return value == null;
        }
        String text = (String) value;
        return text.isEmpty() || "N/A".equals(text) || "<not serializable>".equals(text)
                || "<not specified>".equals(text);
    }
}
