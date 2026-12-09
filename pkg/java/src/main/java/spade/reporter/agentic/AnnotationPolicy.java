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

import spade.reporter.agentic.semconv.SemanticView;

/**
 * Controls which graph annotations are included and which names they use.
 *
 * <p>{@code reportInternals} enables diagnostic and occurrence metadata.
 * {@code nativeVocabulary} preserves directly reported telemetry names when
 * possible; other values use the reporter's normalized graph names.
 */
final class AnnotationPolicy {

    private final boolean reportInternals;
    private final boolean nativeVocabulary;

    AnnotationPolicy(boolean reportInternals, boolean nativeVocabulary) {
        this.reportInternals = reportInternals;
        this.nativeVocabulary = nativeVocabulary;
    }

    boolean reportsInternals() {
        return reportInternals;
    }

    /** Adds a core annotation regardless of the diagnostic reporting setting. */
    void core(Map<String, String> target, String key, String value) {
        put(target, key, value);
    }

    /** Adds a diagnostic annotation only when {@code reportInternals=true}. */
    void internal(Map<String, String> target, String key, String value) {
        if (reportInternals) {
            put(target, key, value);
        }
    }

    /**
     * Selects contextual annotations for a {@code WasDerivedFrom} edge.
     *
     * <p>With {@code reportInternals=true}, returns the original map. Otherwise,
     * returns a new map containing only a nonempty {@code role}, if present.
     * The supplied map is not modified, and a null input returns null. The edge
     * class adds the {@code type=WasDerivedFrom} annotation separately.
     */
    Map<String, String> derivationContext(Map<String, String> context) {
        if (context == null || reportInternals) {
            return context;
        }
        Map<String, String> visible = new LinkedHashMap<>();
        put(visible, GraphAttributes.ROLE,
                context.get(GraphAttributes.ROLE));
        return visible;
    }

    /**
     * Looks up a semantic value and its source, then adds the appropriate graph
     * annotation.
     *
     * <p>With {@code nativeVocabulary=false}, uses {@code derivedKey} and the
     * interpreted value. If that value is absent, falls back to the value
     * originally reported under {@code canonicalKey}.
     *
     * <p>With {@code nativeVocabulary=true}, keeps the name and value reported
     * under {@code canonicalKey}, if available. Otherwise, uses the original
     * framework attribute if it directly supplied the same value. Values without
     * a matching reported attribute use {@code derivedKey}.
     *
     * @param target annotation map to update
     * @param view semantic values and their original telemetry sources
     * @param canonicalKey GenAI key used to look up the value in the semantic view
     * @param derivedKey normalized graph name, such as {@code tool.name}
     */
    void semantic(Map<String, String> target, SemanticView view,
            String canonicalKey, String derivedKey) {
        if (!nativeVocabulary) {
            String value = view.string(canonicalKey);
            // Preserve the reported value in graph annotations if normalization
            // cleared its semantic interpretation. Activity classification still
            // uses the interpreted value.
            if (value == null && view.nativeString(canonicalKey) != null) {
                value = view.nativeString(canonicalKey);
            }
            put(target, derivedKey, value);
            if (!canonicalKey.equals(derivedKey)) {
                target.remove(canonicalKey);
            }
            return;
        }
        String nativeValue = view.nativeString(canonicalKey);
        if (nativeValue != null) {
            target.remove(derivedKey);
            put(target, canonicalKey, nativeValue);
            return;
        }
        String evidenceKey = view.directNativeEvidenceKey(canonicalKey);
        if (evidenceKey != null) {
            target.remove(derivedKey);
            put(target, evidenceKey,
                    view.directNativeEvidenceValue(canonicalKey));
        } else {
            // Use the normalized graph name when no matching reported attribute
            // supplies an original name to preserve.
            put(target, derivedKey, view.string(canonicalKey));
        }
    }

    /**
     * Adds a value whose source metadata is supplied by the caller, as with
     * message parts, tool-call connections, and GenAI events.
     *
     * <p>Uses {@code derivedKey} by default. With {@code nativeVocabulary=true},
     * uses {@code canonicalKey} for directly reported attributes and events, and
     * {@code derivedKey} for derived values or values with no source metadata.
     *
     * <p>In native vocabulary mode, an existing annotation under
     * {@code canonicalKey} takes precedence over a derived value. Null and
     * empty values are ignored.
     */
    void semantic(Map<String, String> target, String value,
            SemanticView.SemanticSource source, String canonicalKey,
            String derivedKey) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (!nativeVocabulary) {
            if (!canonicalKey.equals(derivedKey)) {
                target.remove(canonicalKey);
            }
            target.put(derivedKey, value);
        } else if (source != null && source.isNative()) {
            target.remove(derivedKey);
            target.put(canonicalKey, value);
        } else if (target.containsKey(canonicalKey)) {
            // Keep the existing native annotation when a derived value is added
            // for the same field.
            return;
        } else {
            target.put(derivedKey, value);
        }
    }

    /** Adds a value reported by a GenAI event, applying the selected naming policy. */
    void nativeEvent(Map<String, String> target, String canonicalKey, String value) {
        semantic(target, value, new SemanticView.SemanticSource(
                        SemanticView.SemanticSourceKind.NATIVE_EVENT,
                        canonicalKey, null),
                canonicalKey, GraphAttributes.normalized(canonicalKey));
    }

    /** Adds an annotation only when its value is non-null and nonempty. */
    static void put(Map<String, String> target, String key, String value) {
        if (value != null && !value.isEmpty()) {
            target.put(key, value);
        }
    }
}
