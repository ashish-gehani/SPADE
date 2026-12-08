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
package spade.reporter.agentic.semconv;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.json.JSONObject;

import spade.reporter.otlp.OtlpSpan;
import spade.reporter.otlp.Values;

/**
 * An immutable semantic view of a raw OTLP span.
 *
 * <p>Provides the values needed by the framework-independent mapper without
 * modifying the original {@link OtlpSpan}. For each value, the view records
 * whether it came from a span attribute, a GenAI event attribute, or a
 * compatibility-layer interpretation.
 *
 * <p>Directly reported values are also stored in a separate map so graph
 * annotations can distinguish reported telemetry from derived interpretations.
 */
public final class SemanticView {

    public enum SemanticSourceKind {
        NATIVE_ATTRIBUTE,
        NATIVE_EVENT,
        NORMALIZED
    }

    /** Records where a semantic value came from and whether it was reported or derived. */
    public static final class SemanticSource {
        final SemanticSourceKind kind;
        final String evidence;
        final String normalizer;

        public SemanticSource(SemanticSourceKind kind, String evidence, String normalizer) {
            this.kind = kind;
            this.evidence = evidence;
            this.normalizer = normalizer;
        }

        public boolean isNative() {
            return kind == SemanticSourceKind.NATIVE_ATTRIBUTE
                    || kind == SemanticSourceKind.NATIVE_EVENT;
        }
    }

    public final Map<String, Object> values;
    final Map<String, SemanticSource> sources;
    private final Map<String, Object> nativeValues;
    private final Map<String, SemanticSource> nativeSources;
    /** Names of original framework attributes retained for diagnostic annotations. */
    private final Set<String> internalActivityEvidence;
    final String normalizer;
    /** Framework-reported parent in another trace, stored as {@code [traceId, spanId]}. */
    public final String[] externalParent;

    private SemanticView(Builder builder) {
        values = Collections.unmodifiableMap(new LinkedHashMap<>(builder.values));
        sources = Collections.unmodifiableMap(new LinkedHashMap<>(builder.sources));
        nativeValues = Collections.unmodifiableMap(
                new LinkedHashMap<>(builder.nativeValues));
        nativeSources = Collections.unmodifiableMap(
                new LinkedHashMap<>(builder.nativeSources));
        internalActivityEvidence = Collections.unmodifiableSet(
                new LinkedHashSet<>(builder.internalActivityEvidence));
        normalizer = builder.normalized ? builder.normalizer : null;
        externalParent = builder.externalParent == null ? null
                : builder.externalParent.clone();
    }

    public static SemanticView nativeOnly(OtlpSpan span) {
        return new Builder(span).build();
    }

    public static Builder builder(OtlpSpan span) {
        return new Builder(span);
    }

    /** Marks a value extracted from a structured field as derived rather than directly reported. */
    public static SemanticSource nestedValueSource(SemanticSource containerSource) {
        return new SemanticSource(SemanticSourceKind.NORMALIZED,
                containerSource == null ? null : containerSource.evidence,
                containerSource == null ? null : containerSource.normalizer);
    }

    public Object get(String key) {
        return values.get(key);
    }

    public boolean has(String key) {
        return !Content.absent(values.get(key));
    }

    /** True even for a deliberately reported empty value. */
    public boolean reported(String key) {
        Object value = values.get(key);
        return value != null && value != JSONObject.NULL;
    }

    public String string(String key) {
        return stringOf(values.get(key));
    }

    public boolean isNative(String key) {
        SemanticSource source = sources.get(key);
        return source != null && source.isNative();
    }

    /** Returns the directly reported span or GenAI event value as a string. */
    public String nativeString(String key) {
        return stringOf(nativeValues.get(key));
    }

    /**
     * Returns the original attribute or event source for a semantic value,
     * falling back to the supplied key if no source is recorded.
     */
    public String source(String key) {
        SemanticSource source = sources.get(key);
        return source == null || source.evidence == null ? key : source.evidence;
    }

    /** Returns metadata describing where the semantic value came from. */
    public SemanticSource semanticSource(String key) {
        return sources.get(key);
    }

    SemanticSource nativeSource(String key) {
        return nativeSources.get(key);
    }

    /**
     * Returns the original framework attribute name if its reported value matches
     * the normalized semantic value. Returns {@code null} otherwise, including
     * when the value was inferred from a span name or extracted from structured
     * content.
     */
    public String directNativeEvidenceKey(String semanticKey) {
        SemanticSource source = sources.get(semanticKey);
        if (source == null || source.isNative() || source.evidence == null
                || !nativeValues.containsKey(source.evidence)) {
            return null;
        }
        String effective = string(semanticKey);
        String observed = stringOf(nativeValues.get(source.evidence));
        return effective != null && effective.equals(observed)
                ? source.evidence : null;
    }

    public String directNativeEvidenceValue(String semanticKey) {
        String key = directNativeEvidenceKey(semanticKey);
        return key == null ? null : stringOf(nativeValues.get(key));
    }

    /**
     * Returns original framework attributes selected by the normalizer for
     * diagnostic Activity annotations.
     *
     * <p>Only explicitly selected attributes are included, using their original
     * names and reported values. Request and response envelopes are not included
     * simply because the normalizer inspected them.
     */
    public Map<String, String> internalActivityEvidence() {
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : internalActivityEvidence) {
            String value = nativeString(key);
            if (value != null) {
                result.put(key, value);
            }
        }
        return result;
    }

    private static String stringOf(Object value) {
        if (Content.absent(value)) {
            return null;
        }
        String text = Values.valueToString(value);
        return text.isEmpty() ? null : text;
    }

    /** Builder used by the compatibility layer to construct a semantic view. */
    public static final class Builder {
        private final Map<String, Object> values = new LinkedHashMap<>();
        private final Map<String, SemanticSource> sources = new LinkedHashMap<>();
        private final Map<String, Object> nativeValues = new LinkedHashMap<>();
        private final Map<String, SemanticSource> nativeSources = new LinkedHashMap<>();
        private final Set<String> internalActivityEvidence = new LinkedHashSet<>();
        private String normalizer;
        private String[] externalParent;
        private boolean normalized;

        Builder(OtlpSpan span) {
            for (Map.Entry<String, Object> entry : span.typedAttributes.entrySet()) {
                SemanticSource source = new SemanticSource(
                        SemanticSourceKind.NATIVE_ATTRIBUTE, entry.getKey(), null);
                values.put(entry.getKey(), entry.getValue());
                sources.put(entry.getKey(), source);
                nativeValues.put(entry.getKey(), entry.getValue());
                nativeSources.put(entry.getKey(), source);
            }
            // Span attributes take precedence. Use the native operation-details
            // event only to fill fields missing from the span.
            for (Map<String, Object> detail
                    : span.eventAttributes(Conventions.INFERENCE_DETAILS_EVENT)) {
                for (Map.Entry<String, Object> entry : detail.entrySet()) {
                    if (nativeValues.containsKey(entry.getKey())) {
                        continue;
                    }
                    String evidence = Conventions.INFERENCE_DETAILS_EVENT + ":"
                            + entry.getKey();
                    SemanticSource source = new SemanticSource(
                            SemanticSourceKind.NATIVE_EVENT, evidence, null);
                    values.put(entry.getKey(), entry.getValue());
                    sources.put(entry.getKey(), source);
                    nativeValues.put(entry.getKey(), entry.getValue());
                    nativeSources.put(entry.getKey(), source);
                }
            }
        }

        public void normalizer(String name) {
            normalizer = name;
        }

        public Object get(String key) {
            return values.get(key);
        }

        boolean containsKey(String key) {
            return values.containsKey(key);
        }

        String nativeString(String key) {
            return SemanticView.stringOf(nativeValues.get(key));
        }

        /**
         * Selects a directly reported attribute outside {@code gen_ai.*} for
         * diagnostic Activity annotations.
         */
        public void retainInternalActivityEvidence(String key) {
            if (key != null && !key.startsWith("gen_ai.")
                    && nativeSources.containsKey(key)) {
                internalActivityEvidence.add(key);
            }
        }

        /**
         * Sets a derived value when the current value is absent: Java or JSON
         * null, or an empty string. Ignores proposed values that are also absent.
         */
        public void fill(String key, Object value, String evidence) {
            if (Content.absent(value) || !Content.absent(values.get(key))) {
                return;
            }
            putDerived(key, value, evidence);
        }

        /**
         * Adds a derived value only if the key is missing and {@code value} is
         * non-null. Preserves existing entries, including empty or null values.
         */
        public void fillReported(String key, Object value, String evidence) {
            if (value != null && !values.containsKey(key)) {
                putDerived(key, value, evidence);
            }
        }

        /**
         * Sets the semantic value used by the mapper when {@code value} is
         * non-null. The original telemetry is retained separately for graph
         * annotations.
         */
        public void interpret(String key, Object value, String evidence) {
            if (value != null) {
                putDerived(key, value, evidence);
            }
        }

        /**
         * Replaces the semantic value used by the mapper, allowing {@code null}
         * to clear it.
         *
         * <p>Use only for documented framework-specific corrections, which may
         * override values reported under standard GenAI keys. The original
         * telemetry remains in {@code nativeValues} for graph annotations.
         */
        public void overrideInterpretation(String key, Object value, String evidence) {
            putDerived(key, value, evidence);
        }

        private void putDerived(String key, Object value, String evidence) {
            values.put(key, value);
            sources.put(key, new SemanticSource(SemanticSourceKind.NORMALIZED,
                    evidence, normalizer));
            normalized = true;
        }

        public void externalParent(String[] parent) {
            if (parent != null) {
                externalParent = parent.clone();
                normalized = true;
            }
        }

        public SemanticView build() {
            return new SemanticView(this);
        }
    }
}
