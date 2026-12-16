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

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpLogRecord;
import spade.reporter.otlp.OtlpSpan;

/**
 * Selects a compatibility normalizer and builds the semantic view used by the
 * provenance mapper.
 *
 * <p>Starts with directly reported span and event values, then applies the
 * first normalizer that supports the span. Normalizers interpret legacy or
 * framework-specific fields using the shared semantic keys and content
 * structures that the mapper reads.
 *
 * <p>The resulting {@link SemanticView} records the source of each interpreted
 * value and retains directly reported values separately. The original span
 * remains unchanged. This layer prepares data for mapping; it does not emit
 * graph vertices or edges.
 *
 * <p>A normalizer may also identify a framework-reported parent in another
 * trace. Its trace and span IDs are stored in the view for the mapper to link.
 */
public final class CompatibilityLayer {

    /** Retains Claude Code log content for matching to model and tool spans. */
    private final ClaudeLogCorrelator claudeLogs = new ClaudeLogCorrelator();

    /** Selection order: apply one matching normalizer, with the legacy fallback last. */
    private final List<Normalizer> normalizers = Arrays.asList(
            new OpenHandsNormalizer(),
            new OpenClawNormalizer(),
            new ClaudeAgentSdkNormalizer(claudeLogs),
            new GoogleAdkNormalizer(),
            new LangSmithNormalizer(),
            new Ag2Normalizer(),
            new LegacyEventNormalizer());

    /**
     * Passes a log record to the Claude Code correlator. Returns registered
     * spans whose content availability changed so the caller can interpret
     * and map them again. Unsupported records return an empty list.
     */
    public List<OtlpSpan> acceptLog(OtlpLogRecord record) {
        return claudeLogs.accept(record);
    }

    /**
     * Builds a view from reported values and the first supporting normalizer.
     * If none matches, the view contains only directly reported values.
     * The original span is not modified.
     */
    public SemanticView interpret(OtlpSpan span) {
        SemanticView.Builder view = SemanticView.builder(span);
        for (Normalizer normalizer : normalizers) {
            if (!normalizer.supports(span)) {
                continue;
            }
            // Recover configured application fields before normalization so
            // the selected normalizer can use them as semantic inputs.
            view.normalizer(normalizer.name());
            String prefix = normalizer.applicationMetadataPrefix();
            if (prefix != null) {
                liftApplicationMetadata(span, view, prefix);
            }
            // Retain only the diagnostic fields selected by this normalizer.
            for (String key : normalizer.internalActivityEvidenceAttributes()) {
                view.retainInternalActivityEvidence(key);
            }
            // Interpret the span and record any declared parent in another trace.
            normalizer.normalize(span, view);
            view.externalParent(normalizer.externalParent(span));
            // Do not combine interpretations from multiple normalizers.
            break;
        }
        return view.build();
    }

    /** Configured application keys to look up under a normalizer's metadata prefix. */
    private Set<String> applicationAttributes = Collections.emptySet();

    /**
     * Selects application attributes to recover from framework metadata for
     * correlation. Each key is looked up under the selected normalizer's
     * metadata prefix and made available under its application name in the
     * semantic view. Passing null clears the selection.
     */
    public void setApplicationAttributes(Set<String> attributes) {
        applicationAttributes = attributes == null
                ? Collections.<String>emptySet() : attributes;
    }

    /** Fills missing application values from prefixed attributes, recording their source keys. */
    private void liftApplicationMetadata(OtlpSpan span, SemanticView.Builder view,
            String prefix) {
        for (String key : applicationAttributes) {
            String nested = prefix + key;
            Normalizer.fill(view, key,
                    span.typedAttributes.get(nested), nested);
        }
    }
}
